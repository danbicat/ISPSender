package net.transferproxy.ispsender;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;

import net.transferproxy.ispsender.config.ISPSenderConfiguration;
import net.transferproxy.ispsender.database.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

class DatabaseDownloaderTest {
    @TempDir Path dir;

    @Test
    void validatesAndInstallsDownloadsButPreservesWorkingCacheOnFailure() throws Exception {
        byte[] fixture;
        try (var input = getClass().getResourceAsStream("/mmdb/ipv4-24.mmdb")) {
            fixture = input.readAllBytes();
        }
        AtomicReference<byte[]> reply = new AtomicReference<>(fixture);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/db",
                exchange -> {
                    try (exchange) {
                        byte[] data = reply.get();
                        exchange.sendResponseHeaders(200, data.length);
                        exchange.getResponseBody().write(data);
                    }
                });
        server.start();
        try (var database = new IPInfoDatabase()) {
            var config = new ISPSenderConfiguration();
            config.setToken("test-token");
            config.setDatabaseUrl(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/db?token={token}");
            Path target = dir.resolve("db.mmdb");
            var downloader = new DatabaseDownloader(config, target);
            assertTrue(downloader.download(database));
            assertTrue(database.isLoaded());
            assertArrayEquals(fixture, Files.readAllBytes(target));
            reply.set("invalid database".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            assertFalse(downloader.download(database));
            assertTrue(database.isLoaded());
            assertArrayEquals(fixture, Files.readAllBytes(target));
            assertFalse(Files.exists(dir.resolve("db.mmdb.tmp")));
            reply.set(fixture);
            assertTrue(downloader.download(database));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void stalledBodyFailsInsteadOfBlockingTheUpdaterThread() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext(
                "/db",
                exchange -> {
                    try (exchange) {
                        exchange.sendResponseHeaders(200, 1000);
                        exchange.getResponseBody().write(new byte[10]);
                        exchange.getResponseBody().flush();
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
        server.start();
        try (var database = new IPInfoDatabase()) {
            var config = new ISPSenderConfiguration();
            config.setToken("test-token");
            config.setReadTimeoutSeconds(1);
            config.setDatabaseUrl(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/db?token={token}");
            var downloader = new DatabaseDownloader(config, dir.resolve("stalled.mmdb"));
            assertFalse(
                    assertTimeoutPreemptively(
                            Duration.ofSeconds(15), () -> downloader.download(database)));
            assertFalse(Files.exists(dir.resolve("stalled.mmdb")));
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    @Test
    void aFailedLookupDoesNotPrintThePlayersAddress() throws Exception {
        byte[] bytes;
        try (var input = getClass().getResourceAsStream("/mmdb/ipv4-24.mmdb")) {
            bytes = input.readAllBytes();
        }
        // Damage the records between the search tree (139 nodes) and the metadata.
        int metadata =
                new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1)
                        .lastIndexOf("\u00ab\u00cd\u00efMaxMind.com");
        java.util.Arrays.fill(bytes, 139 * 6 + 16, metadata, (byte) 0xFF);
        String printed = failedLookup(bytes);
        assertTrue(printed.contains("Failed to look up"), printed);
        assertFalse(printed.contains("1.1.1.1"), printed);
    }

    @Test
    void aRecordOfAnotherKindOfDatabaseDoesNotPrintThePlayersAddress() throws Exception {
        byte[] bytes;
        try (var input = getClass().getResourceAsStream("/mmdb/ipv4-24.mmdb")) {
            bytes = input.readAllBytes();
        }
        // Replace the record of 1.1.1.1 with {"asn": 13335}: a number where a text is expected.
        int record =
                new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1)
                        .indexOf("\u00e1\u0042ip\u00471.1.1.1");
        assertTrue(record > 0);
        byte[] other = {(byte) 0xE1, 0x43, 'a', 's', 'n', (byte) 0xC2, 0x34, 0x17};
        System.arraycopy(other, 0, bytes, record, other.length);
        String printed = failedLookup(bytes);
        assertTrue(printed.contains("Failed to look up"), printed);
        assertFalse(printed.contains("1.1.1.1"), printed);
    }

    /** What the console shows when the lookup of 1.1.1.1 fails in this database. */
    private String failedLookup(byte[] bytes) throws Exception {
        Path damaged = Files.write(dir.resolve("damaged.mmdb"), bytes);
        var output = new java.io.ByteArrayOutputStream();
        var out = System.out;
        var err = System.err;
        try (var database = new IPInfoDatabase()) {
            assertTrue(database.loadFrom(damaged));
            var stream = new java.io.PrintStream(output, true);
            System.setOut(stream);
            System.setErr(stream);
            assertNull(database.lookup(InetAddress.getByName("1.1.1.1")));
        } finally {
            System.setOut(out);
            System.setErr(err);
        }
        return output.toString();
    }
}
