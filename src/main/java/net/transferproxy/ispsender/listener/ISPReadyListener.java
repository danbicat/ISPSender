package net.transferproxy.ispsender.listener;

import io.netty.util.AttributeKey;

import net.transferproxy.api.event.listener.ReadyListener;
import net.transferproxy.api.network.connection.PlayerConnection;
import net.transferproxy.ispsender.config.ConfigurationStore;
import net.transferproxy.ispsender.data.Server;
import net.transferproxy.ispsender.database.IPInfoDatabase;
import net.transferproxy.ispsender.database.IPInfoRecord;
import net.transferproxy.ispsender.health.HealthMonitor;
import net.transferproxy.ispsender.logging.ConnectionLogs;
import net.transferproxy.ispsender.routing.Route;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.function.LongSupplier;

/** Looks up the address of every ready connection and transfers it to the matching server. */
public final class ISPReadyListener implements ReadyListener {

    private static final Logger LOGGER = LoggerFactory.getLogger(ISPReadyListener.class);

    private static final long WARNING_INTERVAL_MILLIS = 60_000L;
    private static final AttributeKey<Boolean> HANDLED =
            AttributeKey.valueOf(ISPReadyListener.class, "handled");

    private final IPInfoDatabase database;
    private final ConfigurationStore settings;
    private final HealthMonitor health;
    private final ConnectionLogs logs;
    private final Runnable onNoRoute;
    private final Logger console;
    private final LongSupplier nowMillis;
    private long lastWarning;
    private int unreported;

    public ISPReadyListener(
            IPInfoDatabase database,
            ConfigurationStore settings,
            HealthMonitor health,
            ConnectionLogs logs,
            Runnable onNoRoute) {
        this(database, settings, health, logs, onNoRoute, LOGGER, System::currentTimeMillis);
    }

    ISPReadyListener(
            IPInfoDatabase database,
            ConfigurationStore settings,
            HealthMonitor health,
            ConnectionLogs logs,
            Runnable onNoRoute,
            Logger console,
            LongSupplier nowMillis) {
        this.database = database;
        this.settings = settings;
        this.health = health;
        this.logs = logs;
        this.onNoRoute = onNoRoute;
        this.console = console;
        this.nowMillis = nowMillis;
    }

    @Override
    public void handle(final @NotNull PlayerConnection connection) {
        // A client can send its information packet many times, and each one fires this event.
        if (connection.getChannel().attr(HANDLED).setIfAbsent(true) != null) {
            return;
        }
        final InetAddress address = getAddress(connection);
        final IPInfoRecord record = this.database.lookup(address);
        final ConfigurationStore.Snapshot snapshot = settings.current();
        final Route route =
                snapshot.routing()
                        .resolve(record, health::isAlive, snapshot.config().isFallbackEnabled());
        logs.record(connection.getName(), address, record, route);

        if (route == null) {
            if (snapshot.config().isLogLookups()) {
                console.warn(
                        "No server found for {} ({}), the player has been kicked",
                        printable(connection.getName()),
                        describe(address, record));
            } else {
                warnWithoutDetails();
            }
            notifyNoRoute();
            connection.disconnect(snapshot.noServerMessage());
            return;
        }

        // Reads the cached SRV target only: the player thread never does DNS.
        final Server target = health.target(route.server());
        if (snapshot.config().isLogLookups()) {
            console.info(
                    "{} ({}) -> {} [{}]",
                    printable(connection.getName()),
                    describe(address, record),
                    describeTarget(route.server(), target),
                    route.rule());
        }
        connection.transfer(target.host(), target.port());
    }

    /** With log-lookups off: how many players were refused, but not who, at most once a minute. */
    private void warnWithoutDetails() {
        final int count;
        synchronized (this) {
            unreported++;
            final long now = nowMillis.getAsLong();
            if (lastWarning != 0 && now - lastWarning < WARNING_INTERVAL_MILLIS) {
                return;
            }
            lastWarning = now;
            count = unreported;
            unreported = 0;
        }
        console.warn("No server found, {} player(s) kicked since the last message", count);
    }

    /** The proxy does not check names, so a client can send line breaks or terminal codes. */
    private static @NotNull String printable(final @Nullable String name) {
        return String.valueOf(name).replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]", "?");
    }

    private void notifyNoRoute() {
        try {
            onNoRoute.run();
        } catch (final RuntimeException e) {
            LOGGER.warn("No-route alert failed ({})", e.getClass().getSimpleName());
        }
    }

    private static String describeTarget(final Server configured, final Server target) {
        return configured.equals(target) ? configured.toString() : configured + " (" + target + ")";
    }

    private static final Method GET_REMOTE_ADDRESS_METHOD;

    static {
        Method method = null;
        try {
            method = PlayerConnection.class.getMethod("getRemoteAddress");
        } catch (final Throwable ignored) {
            try {
                final Class<?> implClass =
                        Class.forName("net.transferproxy.network.connection.PlayerConnectionImpl");
                method = implClass.getMethod("getRemoteAddress");
            } catch (final Throwable alsoIgnored) {
            }
        }
        if (method != null) {
            method.setAccessible(true);
        }
        GET_REMOTE_ADDRESS_METHOD = method;
    }

    private static @Nullable SocketAddress getRemoteSocketAddress(
            final @NotNull PlayerConnection connection) {
        if (GET_REMOTE_ADDRESS_METHOD != null) {
            try {
                final Object result = GET_REMOTE_ADDRESS_METHOD.invoke(connection);
                if (result instanceof SocketAddress socketAddress) {
                    return socketAddress;
                }
            } catch (final Throwable ignored) {
            }
        }
        try {
            final Method method = connection.getClass().getMethod("getRemoteAddress");
            final Object result = method.invoke(connection);
            if (result instanceof SocketAddress socketAddress) {
                return socketAddress;
            }
        } catch (final Throwable ignored) {
        }
        return connection.getChannel().remoteAddress();
    }

    private static @Nullable InetAddress getAddress(final @NotNull PlayerConnection connection) {
        final SocketAddress remoteAddress = getRemoteSocketAddress(connection);
        if (remoteAddress instanceof final InetSocketAddress socketAddress) {
            final InetAddress address = socketAddress.getAddress();
            if (address != null) {
                return address;
            }
            try {
                return InetAddress.getByName(socketAddress.getHostString());
            } catch (final Exception ignored) {
                return null;
            }
        }
        return null;
    }

    private static @NotNull String describe(
            final @Nullable InetAddress address, final @Nullable IPInfoRecord record) {
        final String host = address != null ? address.getHostAddress() : "unknown address";
        return record != null
                ? host + ", " + record.describe()
                : host + ", not found in the database";
    }
}
