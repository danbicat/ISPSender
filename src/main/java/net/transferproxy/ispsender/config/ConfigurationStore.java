package net.transferproxy.ispsender.config;

import net.kyori.adventure.text.Component;
import net.transferproxy.api.util.ResourceUtil;
import net.transferproxy.ispsender.data.ServerPool;
import net.transferproxy.ispsender.database.IPInfoRecord;
import net.transferproxy.ispsender.routing.RoutingTable;

import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import tools.jackson.core.JacksonException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** Validates before atomically persisting and publishing a complete settings snapshot. */
public final class ConfigurationStore {
    private static final Logger LOGGER = LoggerFactory.getLogger(ConfigurationStore.class);
    private static final int MANUAL_BACKUPS = 5;
    private static final DateTimeFormatter BACKUP_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");

    /** The revision grows by one with every save and reload. */
    public record Snapshot(
            ISPSenderConfiguration config,
            RoutingTable routing,
            Component noServerMessage,
            long revision) {}

    /** The settings changed after the revision a save was based on. */
    public static final class ConflictException extends RuntimeException {
        private ConflictException() {
            super("The settings were changed in the meantime");
        }
    }

    private final Path path;
    private volatile Snapshot current;
    // The file as last read or written here. Anything else on disk is an edit not reloaded yet.
    private byte[] lastSeen;

    public ConfigurationStore(Path path, ISPSenderConfiguration config) {
        this.path = path;
        // The panel validates its own settings when it starts.
        config.validateCore();
        current = new Snapshot(config, RoutingTable.build(config), startupMessage(config), 1);
        try {
            lastSeen = contents();
        } catch (IOException e) {
            LOGGER.warn("Cannot read config.yml ({})", e.getClass().getSimpleName());
        }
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

    public Snapshot save(Map<String, Object> changes) throws IOException {
        return save(changes, null);
    }

    /**
     * Saves the changes. With a revision, a {@link ConflictException} is thrown when the settings
     * are no longer the ones of that revision.
     */
    public synchronized Snapshot save(Map<String, Object> changes, @Nullable Long revision)
            throws IOException {
        if (revision != null && revision != current.revision()) throw new ConflictException();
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
        return commit(values, false, lastSeen);
    }

    /**
     * Applies config.yml exactly as written. Unlike {@link #save}, a blank secret in the file stays
     * blank, and nothing from the active configuration is merged in.
     */
    @SuppressWarnings("unchecked")
    public synchronized Snapshot reload() throws IOException {
        byte[] read = contents();
        ISPSenderConfiguration fromFile = ResourceUtil.readYaml(path, ISPSenderConfiguration.class);
        return commit(
                ResourceUtil.getDefaultYamlMapper().convertValue(fromFile, Map.class), true, read);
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

    /** Replaces the file. When it isn't {@code expected}, a copy of it is kept first. */
    private Snapshot commit(Map<String, Object> values, boolean checkAllRoutes, byte[] expected)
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
        // The same for the message: an old bad one keeps the default text it got at startup.
        Component message = current.noServerMessage();
        if (!next.getNoServerMessage().equals(previous.getNoServerMessage())) {
            message = ISPSenderConfiguration.parseMessage(next.getNoServerMessage());
            if (message == null)
                throw new IllegalArgumentException(
                        "no-server-message must be MiniMessage, for example <red> instead of a"
                                + " section sign color code");
        }
        // An old bad route is ignored and logged as at startup, so 'fallback on' still works.
        boolean checkRoutes = checkAllRoutes || routesChanged(previous, next);
        if (checkRoutes) validateRoutes(next);
        RoutingTable routing = RoutingTable.build(next);
        if (checkRoutes && routing.allServers().size() > 4096)
            throw new IllegalArgumentException("Maximum 4096 distinct servers");
        Snapshot snapshot = new Snapshot(next, routing, message, current.revision() + 1);
        Files.createDirectories(path.toAbsolutePath().getParent());
        Path temp = Files.createTempFile(path.toAbsolutePath().getParent(), "config-", ".tmp");
        try {
            byte[] written =
                    ResourceUtil.getDefaultYamlMapper()
                            .writeValueAsString(next)
                            .getBytes(StandardCharsets.UTF_8);
            Files.write(temp, written);
            keepManualEdit(expected);
            try {
                Files.move(
                        temp,
                        path,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING);
            }
            lastSeen = written;
        } finally {
            Files.deleteIfExists(temp);
        }
        current = snapshot;
        return snapshot;
    }

    private static Component startupMessage(ISPSenderConfiguration config) {
        Component message = ISPSenderConfiguration.parseMessage(config.getNoServerMessage());
        if (message != null) return message;
        LOGGER.warn(
                "no-server-message is not valid MiniMessage (section sign color codes are not"
                        + " supported), so refused players see the default message");
        return ISPSenderConfiguration.parseMessage(
                ISPSenderConfiguration.DEFAULT_NO_SERVER_MESSAGE);
    }

    private byte[] contents() throws IOException {
        return Files.isRegularFile(path) ? Files.readAllBytes(path) : null;
    }

    /** Never stops the save: 'fallback on' is an emergency command. */
    private void keepManualEdit(byte[] expected) {
        try {
            byte[] onDisk = contents();
            if (onDisk == null || Arrays.equals(onDisk, expected)) return;
            Path backup = backUp(onDisk);
            LOGGER.warn(
                    "config.yml had manual edits that were not reloaded, and this save replaced"
                            + " them. The edited file was kept as {}",
                    backup.getFileName());
            deleteOldBackups(backup);
        } catch (IOException e) {
            LOGGER.warn(
                    "Cannot keep a copy of the manual edits in config.yml ({})",
                    e.getClass().getSimpleName());
        }
    }

    /** The copy holds the token and passwords, so like config.yml it starts as an owner-only file. */
    private Path backUp(byte[] content) throws IOException {
        Path temp = Files.createTempFile(path.toAbsolutePath().getParent(), "config-", ".tmp");
        try {
            Files.write(temp, content);
            for (LocalDateTime time = LocalDateTime.now(); ; time = time.plusNanos(1_000_000)) {
                String name = path.getFileName() + ".manual-" + BACKUP_TIME.format(time) + ".bak";
                try {
                    return Files.move(temp, temp.resolveSibling(name));
                } catch (FileAlreadyExistsException ignored) {
                    /* Two copies in one millisecond: take the next name. */
                }
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private void deleteOldBackups(Path newest) throws IOException {
        String prefix = path.getFileName() + ".manual-";
        try (var files = Files.list(newest.getParent())) {
            List<Path> old =
                    files.filter(file -> !file.equals(newest))
                            .filter(
                                    file -> {
                                        String name = file.getFileName().toString();
                                        return name.startsWith(prefix)
                                                && name.substring(prefix.length())
                                                        .matches("\\d{8}-\\d{6}-\\d{3}\\.bak");
                                    })
                            .sorted(Comparator.comparing(Path::toString).reversed())
                            .skip(MANUAL_BACKUPS - 1)
                            .toList();
            for (Path file : old) Files.deleteIfExists(file);
        }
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
