package net.transferproxy.ispsender.listener;

import static org.junit.jupiter.api.Assertions.*;

import io.netty.channel.embedded.EmbeddedChannel;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.transferproxy.api.network.connection.PlayerConnection;
import net.transferproxy.ispsender.config.*;
import net.transferproxy.ispsender.data.Server;
import net.transferproxy.ispsender.database.IPInfoDatabase;
import net.transferproxy.ispsender.health.HealthMonitor;
import net.transferproxy.ispsender.logging.ConnectionLogs;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.helpers.MessageFormatter;

import java.lang.reflect.Proxy;
import java.net.*;
import java.nio.file.Path;
import java.time.ZoneOffset;
import java.util.*;

class ISPReadyListenerTest {
    private static final String ADDRESS = "203.0.113.7";
    private static final Component DEFAULT_MESSAGE =
            MiniMessage.miniMessage()
                    .deserialize(new ISPSenderConfiguration().getNoServerMessage());

    @TempDir Path dir;
    private final IPInfoDatabase database = new IPInfoDatabase();
    private final HealthMonitor health = new HealthMonitor(Set::of, () -> 200);
    private final List<Component> disconnects = new ArrayList<>();
    private final List<String> console = new ArrayList<>();
    private long now = 1_000_000L;
    private ConnectionLogs logs;

    private ISPReadyListener listener(ISPSenderConfiguration config) {
        logs = new ConnectionLogs(dir.resolve("logs"), () -> ZoneOffset.UTC, () -> 30);
        var store = new ConfigurationStore(dir.resolve("config.yml"), config);
        return new ISPReadyListener(
                database, store, health, logs, () -> {}, consoleLogger(), () -> now);
    }

    @AfterEach
    void close() {
        logs.close();
        health.close();
        database.close();
    }

    /** A logger that keeps the finished lines. */
    private Logger consoleLogger() {
        return (Logger)
                Proxy.newProxyInstance(
                        getClass().getClassLoader(),
                        new Class<?>[] {Logger.class},
                        (proxy, method, args) -> {
                            Object[] values =
                                    args.length == 2 && args[1] instanceof Object[] many
                                            ? many
                                            : Arrays.copyOfRange(args, 1, args.length);
                            console.add(
                                    MessageFormatter.arrayFormat((String) args[0], values)
                                            .getMessage());
                            return null;
                        });
    }

    /** A player connection on its own channel that remembers how it was disconnected. */
    private PlayerConnection player(String name) {
        var channel =
                new EmbeddedChannel() {
                    @Override
                    protected SocketAddress remoteAddress0() {
                        return new InetSocketAddress(ADDRESS, 50000);
                    }
                };
        return (PlayerConnection)
                Proxy.newProxyInstance(
                        getClass().getClassLoader(),
                        new Class<?>[] {PlayerConnection.class},
                        (proxy, method, args) -> {
                            switch (method.getName()) {
                                case "getName":
                                    return name;
                                case "getChannel":
                                    return channel;
                                case "disconnect":
                                    disconnects.add((Component) args[0]);
                                    return null;
                                case "transfer":
                                    return null;
                                default:
                                    throw new UnsupportedOperationException(method.getName());
                            }
                        });
    }

    @Test
    void aMessageThatIsNotMiniMessageStillGivesThePlayerAReason() {
        var config = new ISPSenderConfiguration();
        config.setNoServerMessage("§c접속 가능한 서버가 없습니다");
        listener(config).handle(player("Alice"));
        assertEquals(List.of(DEFAULT_MESSAGE), disconnects);
    }

    @Test
    void theConfiguredMessageIsShown() {
        var config = new ISPSenderConfiguration();
        config.setNoServerMessage("<yellow>잠시 후 다시 접속하세요");
        listener(config).handle(player("Alice"));
        assertEquals(
                List.of(MiniMessage.miniMessage().deserialize("<yellow>잠시 후 다시 접속하세요")),
                disconnects);
    }

    @Test
    void aConnectionThatReportsReadyAgainIsRefusedAndRecordedOnce() {
        var listener = listener(new ISPSenderConfiguration());
        var alice = player("Alice");
        for (int i = 0; i < 50; i++) listener.handle(alice);
        assertEquals(1, disconnects.size());
        assertEquals(1, logs.recent().size());
        // Every new connection still counts, also from the same player.
        listener.handle(player("Alice"));
        assertEquals(2, disconnects.size());
        assertEquals(2, logs.recent().size());
    }

    @Test
    void namesCannotForgeOrRecolorConsoleLines() throws Exception {
        String forged = "A\n[INFO]\u001b[31m\u009b\u2028\u202eB";
        listener(new ISPSenderConfiguration()).handle(player(forged));
        // The same line when a server is available.
        try (var open = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            var config = new ISPSenderConfiguration();
            config.setDefaultServer("127.0.0.1:" + open.getLocalPort());
            var target = new Server("127.0.0.1", open.getLocalPort());
            try (var alive = new HealthMonitor(() -> Set.of(target), () -> 1000)) {
                alive.refresh();
                long end = System.nanoTime() + 3_000_000_000L;
                while (!alive.isAlive(target) && System.nanoTime() < end) Thread.sleep(10);
                var store = new ConfigurationStore(dir.resolve("other.yml"), config);
                new ISPReadyListener(
                                database,
                                store,
                                alive,
                                logs,
                                () -> {},
                                consoleLogger(),
                                () -> now)
                        .handle(player(forged));
            }
        }
        assertEquals(2, console.size());
        for (String line : console) {
            assertTrue(line.contains("A?[INFO]?[31m???B"), line);
            assertEquals(1, line.lines().count(), line);
        }
        // The connection log keeps the name as it was sent.
        assertEquals(forged, logs.recent().get(0).player());
    }

    @Test
    void refusedPlayersAreNamedInTheConsoleOnlyWithLogLookups() {
        listener(new ISPSenderConfiguration()).handle(player("Alice"));
        assertEquals(1, console.size());
        assertTrue(console.get(0).contains("Alice"));
        assertTrue(console.get(0).contains(ADDRESS));
        console.clear();
        logs.close();

        var config = new ISPSenderConfiguration();
        config.setLogLookups(false);
        var listener = listener(config);
        listener.handle(player("Alice"));
        for (int i = 0; i < 20; i++) {
            now += 2_000;
            listener.handle(player("Bob"));
        }
        assertEquals(List.of("No server found, 1 player(s) kicked since the last message"), console);
        now += 20_000;
        listener.handle(player("Bob"));
        assertEquals(
                "No server found, 21 player(s) kicked since the last message", console.get(1));
        assertEquals(2, console.size());
        assertEquals(22, disconnects.size() - 1);
        assertEquals(22, logs.recent().size());
    }
}
