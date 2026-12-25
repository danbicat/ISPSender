package net.transferproxy.ispsender.listener;

import static org.junit.jupiter.api.Assertions.*;

import io.netty.channel.embedded.EmbeddedChannel;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.transferproxy.api.network.connection.PlayerConnection;
import net.transferproxy.ispsender.config.*;
import net.transferproxy.ispsender.database.IPInfoDatabase;
import net.transferproxy.ispsender.health.HealthMonitor;
import net.transferproxy.ispsender.logging.ConnectionLogs;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
    private ConnectionLogs logs;

    private ISPReadyListener listener(ISPSenderConfiguration config) {
        logs = new ConnectionLogs(dir.resolve("logs"), () -> ZoneOffset.UTC, () -> 30);
        var store = new ConfigurationStore(dir.resolve("config.yml"), config);
        return new ISPReadyListener(database, store, health, logs, () -> {});
    }

    @AfterEach
    void close() {
        logs.close();
        health.close();
        database.close();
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
}
