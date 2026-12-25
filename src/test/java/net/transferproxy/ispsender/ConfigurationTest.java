package net.transferproxy.ispsender;

import static org.junit.jupiter.api.Assertions.*;

import net.transferproxy.api.util.ResourceUtil;
import net.transferproxy.ispsender.config.*;
import net.transferproxy.ispsender.data.ServerPool;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.util.*;

class ConfigurationTest {
    @TempDir Path dir;

    @Test
    void proxyYamlMapperReadsMultipleDefaultsAndFallbacks() {
        var config =
                ResourceUtil.getDefaultYamlMapper()
                        .readValue(
                                """
                                default-server:
                                  - first.example:25565
                                  - second.example:25566
                                  - first.example:25565
                                fallback-servers:
                                  - backup1.example:25565
                                  - backup2.example:25565
                                fallback-enabled: false
                                asn-servers:
                                  AS4766: [one.example, two.example]
                                """,
                                ISPSenderConfiguration.class);
        assertEquals(3, ServerPool.parse(config.getDefaultServer(), s -> fail(s)).size());
        assertEquals(2, ServerPool.parse(config.getFallbackServers(), s -> fail(s)).size());
        assertFalse(config.isFallbackEnabled());
        assertEquals(
                2, ServerPool.parse(config.getAsnServers().get("AS4766"), s -> fail(s)).size());
    }

    @Test
    void savesAreAtomicValidatedAndSecretsAreRedacted() throws Exception {
        var config = new ISPSenderConfiguration();
        config.setToken("private-token");
        config.setWebPassword("secret-password");
        Path path = dir.resolve("config.yml");
        var store = new ConfigurationStore(path, config);
        store.save(
                Map.of(
                        "default-server",
                        List.of("one.example", "two.example"),
                        "fallback-enabled",
                        false));
        var loaded = ResourceUtil.readYaml(path, ISPSenderConfiguration.class);
        assertEquals(2, ((List<?>) loaded.getDefaultServer()).size());
        assertFalse(loaded.isFallbackEnabled());
        assertEquals("", store.values(true).get("token"));
        assertEquals("", store.values(true).get("web-password"));
        store.save(Map.of("token", "", "web-password", ""));
        assertEquals("private-token", store.current().config().getToken());
        assertEquals("secret-password", store.current().config().getWebPassword());
        String before = Files.readString(path);
        assertThrows(
                IllegalArgumentException.class,
                () -> store.save(Map.of("health-check-timeout-millis", 0)));
        assertThrows(
                IllegalArgumentException.class,
                () -> store.save(Map.of("default-server", List.of("host:70000"))));
        assertThrows(
                IllegalArgumentException.class,
                () -> store.save(Map.of("database-file", "../outside")));
        assertThrows(IllegalArgumentException.class, () -> store.save(Map.of("unknown", true)));
        assertEquals(before, Files.readString(path));
        assertEquals(2000, store.current().config().getHealthCheckTimeoutMillis());
    }

    @Test
    void shippedConfigurationCanBeLoadedWithTheActualProxyMapper() throws Exception {
        try (var input = getClass().getResourceAsStream("/config.yml")) {
            var c =
                    ResourceUtil.getDefaultYamlMapper()
                            .readValue(input, ISPSenderConfiguration.class);
            c.validate();
        }
    }

    @Test
    void panelProblemsDoNotStopRoutingOrConsoleCommands() throws Exception {
        var config = new ISPSenderConfiguration();
        config.setWebEnabled(true);
        config.setWebPassword("short");
        // A Tailscale address that isn't assigned here, like right after a reboot.
        config.setWebBind("100.100.100.100");
        var store = new ConfigurationStore(dir.resolve("config.yml"), config);
        assertNotNull(store.current().routing());
        store.save(Map.of("fallback-enabled", false));
        assertFalse(store.current().config().isFallbackEnabled());
        // Still refused: changing panel settings to something unsafe.
        assertThrows(
                IllegalArgumentException.class,
                () -> store.save(Map.of("web-bind", "0.0.0.0", "web-password", "long-enough-pw-1")));
        assertThrows(
                IllegalArgumentException.class,
                () -> store.save(Map.of("web-bind", "127.0.0.1", "web-password", "short2")));
        assertThrows(
                IllegalArgumentException.class,
                () -> new net.transferproxy.ispsender.web.WebPanel(store, null, null, null, null, null));
    }

    @Test
    void webhookIsRedactedValidatedOnlyWhenChangedAndNeverStopsRouting() throws Exception {
        var config = new ISPSenderConfiguration();
        config.setDiscordAlertsEnabled(true);
        // A bad alert URL already on disk must not stop startup or routing.
        config.setDiscordWebhookUrl("not a webhook");
        config.validate();
        var store = new ConfigurationStore(dir.resolve("config.yml"), config);
        assertNotNull(store.current().routing());
        store.save(Map.of("fallback-enabled", false));
        assertFalse(store.current().config().isFallbackEnabled());
        assertEquals("", store.values(true).get("discord-webhook-url"));
        var rejected =
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                store.save(
                                        Map.of(
                                                "discord-webhook-url",
                                                "https://evil.example/api/webhooks/1/secret-token")));
        assertFalse(rejected.getMessage().contains("evil.example"));
        assertFalse(rejected.getMessage().contains("secret-token"));
        store.save(Map.of("discord-webhook-url", ""));
        assertEquals("not a webhook", store.current().config().getDiscordWebhookUrl());
        String valid = "https://discordapp.com/api/v10/webhooks/123/abc_DEF-1";
        store.save(Map.of("discord-webhook-url", valid));
        assertEquals(valid, store.current().config().getDiscordWebhookUrl());
        assertEquals("", store.values(true).get("discord-webhook-url"));
        assertTrue(Files.readString(dir.resolve("config.yml")).contains("abc_DEF-1"));
    }

    @Test
    void reloadAppliesTheFileAsWrittenSoABlankSecretStaysBlank() throws Exception {
        var config = new ISPSenderConfiguration();
        config.setDiscordAlertsEnabled(true);
        config.setToken("private-token");
        Path path = dir.resolve("config.yml");
        var store = new ConfigurationStore(path, config);
        store.save(
                Map.of(
                        "discord-webhook-url",
                        "https://discordapp.com/api/v10/webhooks/123/abc_DEF-1"));
        assertTrue(Files.readString(path).contains("abc_DEF-1"));
        // The operator blanks the webhook and token in config.yml, then runs `ispsender reload`.
        var edited = ResourceUtil.readYaml(path, ISPSenderConfiguration.class);
        edited.setDiscordWebhookUrl("");
        edited.setToken("");
        edited.setFallbackEnabled(false);
        Files.writeString(path, ResourceUtil.getDefaultYamlMapper().writeValueAsString(edited));
        store.reload();
        assertEquals("", store.current().config().getDiscordWebhookUrl());
        assertEquals("", store.current().config().getToken());
        assertFalse(store.current().config().isFallbackEnabled());
        String onDisk = Files.readString(path);
        assertFalse(onDisk.contains("abc_DEF-1"));
        assertFalse(onDisk.contains("private-token"));
        var reread = ResourceUtil.readYaml(path, ISPSenderConfiguration.class);
        assertEquals("", reread.getDiscordWebhookUrl());
    }

    @Test
    void healthModeAndFailureThresholdAreValidatedBeforeTheyApply() throws Exception {
        var store = new ConfigurationStore(dir.resolve("config.yml"), new ISPSenderConfiguration());
        assertEquals(
                net.transferproxy.ispsender.health.HealthMonitor.Mode.MINECRAFT,
                store.current().config().healthMode());
        assertEquals(2, store.current().config().getHealthFailureThreshold());
        store.save(Map.of("health-check-mode", "TCP", "health-failure-threshold", 3));
        assertEquals(
                net.transferproxy.ispsender.health.HealthMonitor.Mode.TCP,
                store.current().config().healthMode());
        assertEquals(3, store.current().config().getHealthFailureThreshold());
        assertThrows(
                IllegalArgumentException.class, () -> store.save(Map.of("health-check-mode", "udp")));
        assertThrows(
                IllegalArgumentException.class,
                () -> store.save(Map.of("health-failure-threshold", 0)));
        assertThrows(
                IllegalArgumentException.class,
                () -> store.save(Map.of("health-failure-threshold", 11)));
        assertEquals(3, store.current().config().getHealthFailureThreshold());
    }

    @Test
    void databaseCannotReplaceTheConfig() throws Exception {
        var store = new ConfigurationStore(dir.resolve("config.yml"), new ISPSenderConfiguration());
        for (String name : new String[] {"config.yml", "CONFIG.YML"})
            assertThrows(
                    IllegalArgumentException.class, () -> store.save(Map.of("database-file", name)));
    }
    private static java.io.InputStream bundled() {
        return ConfigurationTest.class.getResourceAsStream("/config.yml");
    }

    @Test
    void missingKeysAreAppendedWithoutTouchingTheAdminsFile() throws Exception {
        Path path = dir.resolve("config.yml");
        String old =
                """
                # my own note
                token: "abc"
                database-timezone: "UTC"   # keep
                asn-servers:
                  "AS1": "mine.example:25565"
                web-port: 9000
                """;
        Files.writeString(path, old);
        var added = ConfigDefaults.fill(path, bundled());
        String after = Files.readString(path);
        assertTrue(after.startsWith(old));
        assertTrue(added.contains("web-bind"));
        assertTrue(added.contains("discord-webhook-url"));
        assertFalse(added.contains("token"));
        assertFalse(added.contains("web-port"));
        // Comment directly above a key comes along.
        assertTrue(after.contains("# A server leaves the pools after this many"));
        // Admin-defined routing is never invented.
        assertFalse(after.contains("global1.example.com"));
        assertFalse(after.contains("kr1.example.com"));
        var loaded = ResourceUtil.readYaml(path, ISPSenderConfiguration.class);
        assertEquals("abc", loaded.getToken());
        assertEquals("UTC", loaded.getDatabaseTimezone());
        assertEquals(9000, loaded.getWebPort());
        assertEquals(Map.of("AS1", "mine.example:25565"), loaded.getAsnServers());
        assertEquals(2, loaded.getHealthFailureThreshold());
        assertEquals("127.0.0.1", loaded.getWebBind());
        // A second run has nothing left to add.
        assertEquals(List.of(), ConfigDefaults.fill(path, bundled()));
        assertEquals(after, Files.readString(path));
    }

    @Test
    void removedRoutingEntriesAndBadFilesAreLeftAlone() throws Exception {
        Path path = dir.resolve("config.yml");
        String current = "";
        try (var in = bundled()) {
            current = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        // Complete file without the country rules: they stay removed.
        String trimmed = current.replaceAll("(?s)country-servers:.*?\\n\\n", "");
        assertFalse(trimmed.contains("country-servers"));
        Files.writeString(path, trimmed);
        assertEquals(List.of(), ConfigDefaults.fill(path, bundled()));
        assertEquals(trimmed, Files.readString(path));
        String broken = "token: [unclosed\n";
        Files.writeString(path, broken);
        assertEquals(List.of(), ConfigDefaults.fill(path, bundled()));
        assertEquals(broken, Files.readString(path));
        assertEquals(List.of(), ConfigDefaults.fill(dir.resolve("absent.yml"), bundled()));
    }

    @Test
    void reloadAlreadyWritesMissingKeysBackThroughTheMapper() throws Exception {
        Path path = dir.resolve("config.yml");
        var store = new ConfigurationStore(path, new ISPSenderConfiguration());
        Files.writeString(path, "web-port: 9000\n");
        store.reload();
        String after = Files.readString(path);
        assertTrue(after.contains("health-failure-threshold"));
        assertTrue(after.contains("discord-webhook-url"));
        assertEquals(9000, store.current().config().getWebPort());
    }

    @Test
    void anOldBadRouteDoesNotBlockUnrelatedSaves() throws Exception {
        List<Map<String, Object>> broken =
                List.of(
                        Map.of("default-server", "kt2.example.com:255650"),
                        Map.of("fallback-servers", List.of("[kr1.example.com]:25565")),
                        Map.of("country-servers", Map.of("KR", List.of("kr1.example.com:0"))),
                        Map.of("asn-servers", Map.of("KT", "kt1.example.com")));
        for (int i = 0; i < broken.size(); i++) {
            var values = new HashMap<String, Object>(broken.get(i));
            values.putIfAbsent("default-server", List.of("good.example"));
            values.put("fallback-enabled", false);
            var config =
                    ResourceUtil.getDefaultYamlMapper()
                            .convertValue(values, ISPSenderConfiguration.class);
            Path path = dir.resolve("config" + i + ".yml");
            var store = new ConfigurationStore(path, config);
            store.save(Map.of("fallback-enabled", true));
            assertTrue(store.current().config().isFallbackEnabled(), values.toString());
            assertTrue(
                    ResourceUtil.readYaml(path, ISPSenderConfiguration.class).isFallbackEnabled());
            // The same routes in the list form of the panel are still the same routes.
            var sameRoutes = new HashMap<String, Object>(broken.get(i));
            sameRoutes.computeIfPresent(
                    "default-server", (key, value) -> value instanceof List ? value : List.of(value));
            store.save(sameRoutes);
            // Changing the routes, or reloading the file, still checks all of them.
            assertThrows(
                    IllegalArgumentException.class,
                    () -> store.save(Map.of("country-servers", Map.of("JP", "jp.example:70000"))));
            assertThrows(IllegalArgumentException.class, store::reload);
        }
    }

    @Test
    void tooManyServersAlreadyInTheFileDoNotBlockUnrelatedSaves() throws Exception {
        var config = new ISPSenderConfiguration();
        List<String> many = new ArrayList<>();
        for (int i = 0; i < 4097; i++) many.add("s" + i + ".example");
        config.setDefaultServer(many);
        var store = new ConfigurationStore(dir.resolve("config.yml"), config);
        store.save(Map.of("fallback-enabled", false));
        assertFalse(store.current().config().isFallbackEnabled());
        many.add("one-more.example");
        assertThrows(
                IllegalArgumentException.class, () -> store.save(Map.of("default-server", many)));
    }

    @Test
    void failureReasonsNameTheBadEntryButNeverQuoteTheFile() throws Exception {
        Path path = dir.resolve("config.yml");
        var store = new ConfigurationStore(path, new ISPSenderConfiguration());
        Files.writeString(path, "default-server: 'kt2.example.com:255650'\n");
        var badRoute = assertThrows(IllegalArgumentException.class, store::reload);
        assertTrue(ConfigurationStore.reason(badRoute).contains("kt2.example.com:255650"));
        for (String text :
                List.of("token: [private-token\n", "web-port: private-token\n", "private-token\n")) {
            Files.writeString(path, text);
            var unreadable = assertThrows(Exception.class, store::reload);
            assertFalse(ConfigurationStore.reason(unreadable).contains("private-token"), text);
        }
    }

    private List<Path> backups() throws Exception {
        try (var files = Files.list(dir)) {
            return files.filter(f -> f.getFileName().toString().endsWith(".bak")).sorted().toList();
        }
    }

    @Test
    void aSaveKeepsACopyOfHandEditsThatWereNotReloaded() throws Exception {
        Path path = dir.resolve("config.yml");
        Files.writeString(path, "# note\ndefault-server: old.example.com\ntoken: private-token\n");
        var store =
                new ConfigurationStore(
                        path, ResourceUtil.readYaml(path, ISPSenderConfiguration.class));
        // Ordinary saves of a file nobody touched leave no copies.
        store.save(Map.of("fallback-enabled", false));
        store.save(Map.of("fallback-enabled", true));
        assertEquals(List.of(), backups());

        String edited = Files.readString(path).replace("old.example.com", "new.example.com");
        Files.writeString(path, edited);
        store.save(Map.of("fallback-enabled", false));
        // The active settings win, and the edit is in the copy.
        assertFalse(store.current().config().isFallbackEnabled());
        assertFalse(Files.readString(path).contains("new.example.com"));
        assertEquals(1, backups().size());
        Path backup = backups().get(0);
        assertTrue(backup.getFileName().toString().matches("config\\.yml\\.manual-[0-9-]+\\.bak"));
        assertEquals(edited, Files.readString(backup));
        if (Files.getFileStore(dir).supportsFileAttributeView("posix"))
            assertEquals(
                    "rw-------",
                    java.nio.file.attribute.PosixFilePermissions.toString(
                            Files.getPosixFilePermissions(backup)));
        store.save(Map.of("fallback-enabled", true));
        assertEquals(1, backups().size());
    }

    @Test
    void reloadedEditsNeedNoCopyButRejectedOnesDo() throws Exception {
        Path path = dir.resolve("config.yml");
        var store = new ConfigurationStore(path, new ISPSenderConfiguration());
        Files.writeString(path, "default-server: new.example.com\n");
        store.reload();
        store.save(Map.of("fallback-enabled", false));
        assertEquals(List.of(), backups());
        String rejected = "default-server: new.example.com:70000\n";
        Files.writeString(path, rejected);
        assertThrows(IllegalArgumentException.class, store::reload);
        store.save(Map.of("fallback-enabled", true));
        assertEquals(1, backups().size());
        assertEquals(rejected, Files.readString(backups().get(0)));
    }

    @Test
    void onlyTheFiveNewestCopiesAreKept() throws Exception {
        Path path = dir.resolve("config.yml");
        Path unrelated = dir.resolve("config.yml.my-own.bak");
        Files.writeString(unrelated, "mine");
        var store = new ConfigurationStore(path, new ISPSenderConfiguration());
        for (int i = 0; i < 8; i++) {
            Files.writeString(path, "default-server: edit" + i + ".example\n");
            store.save(Map.of("fallback-enabled", i % 2 == 0));
        }
        assertTrue(Files.exists(unrelated));
        var copies = new ArrayList<>(backups());
        copies.remove(unrelated);
        assertEquals(5, copies.size());
        for (int i = 0; i < 5; i++)
            assertTrue(Files.readString(copies.get(i)).contains("edit" + (i + 3) + "."));
    }

    @Test
    void aRefusalMessageThatCannotBeShownIsRejectedOnlyWhenItChanges() throws Exception {
        var config = new ISPSenderConfiguration();
        config.setNoServerMessage("§c닫힘");
        // Already in the file: startup and other saves go on.
        var store = new ConfigurationStore(dir.resolve("config.yml"), config);
        store.save(Map.of("fallback-enabled", false));
        assertFalse(store.current().config().isFallbackEnabled());
        store.save(Map.of("no-server-message", "<red>닫힘"));
        assertThrows(
                IllegalArgumentException.class,
                () -> store.save(Map.of("no-server-message", "§a닫힘")));
        assertEquals("<red>닫힘", store.current().config().getNoServerMessage());
    }
}
