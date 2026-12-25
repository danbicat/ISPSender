package net.transferproxy.ispsender.config;

import net.transferproxy.api.util.ResourceUtil;
import net.transferproxy.ispsender.data.ServerPool;
import net.transferproxy.ispsender.database.IPInfoRecord;
import net.transferproxy.ispsender.routing.RoutingTable;

import tools.jackson.core.JacksonException;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Validates before atomically persisting and publishing a complete settings snapshot. */
public final class ConfigurationStore {
    public record Snapshot(ISPSenderConfiguration config, RoutingTable routing) {}

    private final Path path;
    private volatile Snapshot current;

    public ConfigurationStore(Path path, ISPSenderConfiguration config) {
        this.path = path;
        // The panel validates its own settings when it starts.
        config.validateCore();
        current = new Snapshot(config, RoutingTable.build(config));
    }

    public Snapshot current() {
        return current;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> values(boolean redact) {
        Map<String, Object> values =
                new LinkedHashMap<>(
                        ResourceUtil.getDefaultYamlMapper()
                                .convertValue(current.config(), Map.class));
        if (redact) {
            values.put("token", "");
            values.put("web-password", "");
            values.put("discord-webhook-url", "");
        }
        return values;
    }

    public synchronized Snapshot save(Map<String, Object> changes) throws IOException {
        Map<String, Object> values = values(false);
        for (var entry : changes.entrySet()) {
            if (!values.containsKey(entry.getKey()))
                throw new IllegalArgumentException("Unknown setting: " + entry.getKey());
            if ((entry.getKey().equals("token") || entry.getKey().equals("web-password"))
                    && "".equals(entry.getValue())) continue;
            // A blank webhook keeps the saved one, like the token.
            if (entry.getKey().equals("discord-webhook-url")
                    && (entry.getValue() == null || "".equals(entry.getValue()))) continue;
            values.put(entry.getKey(), entry.getValue());
        }
        return commit(values, false);
    }

    /**
     * Applies config.yml exactly as written. Unlike {@link #save}, a blank secret in the file stays
     * blank, and nothing from the active configuration is merged in.
     */
    @SuppressWarnings("unchecked")
    public synchronized Snapshot reload() throws IOException {
        ISPSenderConfiguration fromFile = ResourceUtil.readYaml(path, ISPSenderConfiguration.class);
        return commit(ResourceUtil.getDefaultYamlMapper().convertValue(fromFile, Map.class), true);
    }

    /**
     * What to tell the admin about a failed save or reload. Only this plugin's own messages are
     * shown: a YAML mapper message can quote the file, including the token and passwords.
     */
    public static String reason(Exception e) {
        boolean own =
                e instanceof IllegalArgumentException
                        && !(e.getCause() instanceof JacksonException)
                        && e.getMessage() != null;
        return own ? e.getMessage() : e.getClass().getSimpleName();
    }

    private Snapshot commit(Map<String, Object> values, boolean checkAllRoutes)
            throws IOException {
        ISPSenderConfiguration next =
                ResourceUtil.getDefaultYamlMapper()
                        .convertValue(values, ISPSenderConfiguration.class);
        next.validateCore();
        ISPSenderConfiguration previous = current.config();
        // Only a changed webhook is checked, so an old bad value never blocks other saves.
        if (!Objects.equals(next.getDiscordWebhookUrl(), previous.getDiscordWebhookUrl()))
            next.validateAlerts();
        if (next.isWebEnabled() != previous.isWebEnabled()
                || !Objects.equals(next.getWebBind(), previous.getWebBind())
                || !Objects.equals(next.getWebPassword(), previous.getWebPassword()))
            next.validatePanel();
        // An old bad route is ignored and logged as at startup, so 'fallback on' still works.
        boolean checkRoutes = checkAllRoutes || routesChanged(previous, next);
        if (checkRoutes) validateRoutes(next);
        RoutingTable routing = RoutingTable.build(next);
        if (checkRoutes && routing.allServers().size() > 4096)
            throw new IllegalArgumentException("Maximum 4096 distinct servers");
        Snapshot snapshot = new Snapshot(next, routing);
        Files.createDirectories(path.toAbsolutePath().getParent());
        Path temp = Files.createTempFile(path.toAbsolutePath().getParent(), "config-", ".tmp");
        try {
            Files.writeString(temp, ResourceUtil.getDefaultYamlMapper().writeValueAsString(next));
            try {
                Files.move(
                        temp,
                        path,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
        current = snapshot;
        return snapshot;
    }

    private static boolean routesChanged(ISPSenderConfiguration a, ISPSenderConfiguration b) {
        return !rules(a.getAsnServers()).equals(rules(b.getAsnServers()))
                || !rules(a.getCountryServers()).equals(rules(b.getCountryServers()))
                || !pool(a.getDefaultServer()).equals(pool(b.getDefaultServer()))
                || !pool(a.getFallbackServers()).equals(pool(b.getFallbackServers()));
    }

    private static Map<String, List<?>> rules(Map<String, Object> rules) {
        Map<String, List<?>> result = new HashMap<>();
        rules.forEach((key, servers) -> result.put(key, pool(servers)));
        return result;
    }

    /** A pool may be written as one string or as a list; both mean the same. */
    private static List<?> pool(Object servers) {
        if (servers == null) return List.of();
        return servers instanceof Collection<?> many
                ? new ArrayList<>(many)
                : List.of(servers);
    }

    private static void validateRoutes(ISPSenderConfiguration config) {
        List<String> errors = new ArrayList<>();
        for (var entry : config.getAsnServers().entrySet()) {
            if (IPInfoRecord.parseAsn(entry.getKey()) == IPInfoRecord.UNKNOWN_ASN)
                errors.add("Invalid ASN: " + entry.getKey());
            ServerPool.parse(entry.getValue(), errors::add);
        }
        for (var entry : config.getCountryServers().entrySet()) {
            if (entry.getKey().isBlank()) errors.add("Empty country rule");
            ServerPool.parse(entry.getValue(), errors::add);
        }
        ServerPool.parse(config.getDefaultServer(), errors::add);
        ServerPool.parse(config.getFallbackServers(), errors::add);
        if (!errors.isEmpty())
            throw new IllegalArgumentException("Invalid routing entries: " + errors);
    }
}
