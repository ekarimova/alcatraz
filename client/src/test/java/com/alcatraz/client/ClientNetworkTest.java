package com.alcatraz.client;

import com.alcatraz.client.Messages.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class ClientNetworkTest {
    @Test
    void registrationFailsOverFromBackupAndReadsHeaderToken() throws Exception {
        var backup = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var primary = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var attempts = new AtomicInteger();
        backup.createContext("/", exchange -> {
            attempts.incrementAndGet();
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        primary.createContext("/", exchange -> {
            byte[] body = "{\"players\":[{\"id\":null,\"name\":\"Alice\",\"callbackUrl\":\"http://localhost:9001\"}]}".getBytes();
            exchange.getResponseHeaders().set("Authorization", "Bearer secret");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        backup.start();
        primary.start();
        try (var http = new ClientHttp()) {
            var registration = new RegistrationClient(http, List.of(url(backup), url(primary)), Duration.ofSeconds(2));
            assertEquals("not contacted yet", registration.currentServer());
            var result = registration.register("demo", "Alice", "http://localhost:9001");
            assertEquals("Bearer secret", result.token());
            assertEquals("Alice", result.players().getFirst().name());
            assertEquals(1, attempts.get());
            assertEquals(url(primary), registration.currentServer(), "Shows the primary, not the 503 backup");
            registration.register("demo", "Alice", "http://localhost:9001");
            assertEquals(1, attempts.get(), "Reuse the last working server");
        } finally {
            backup.stop(0);
            primary.stop(0);
        }
    }

    @Test
    void moveRetriesDoNotBlockOtherPeersAndFourHundredsArePermanent() throws Exception {
        var flaky = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var healthy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var flakyAttempts = new AtomicInteger();
        var healthyAttempts = new AtomicInteger();
        var recovered = new CountDownLatch(1);
        var received = new CountDownLatch(1);
        var followingMove = new CountDownLatch(1);
        flaky.createContext("/move", exchange -> {
            int attempt = flakyAttempts.incrementAndGet();
            exchange.sendResponseHeaders(attempt == 1 ? 503 : 200, -1);
            exchange.close();
            if (attempt == 2) recovered.countDown();
        });
        healthy.createContext("/move", exchange -> {
            int attempt = healthyAttempts.incrementAndGet();
            exchange.sendResponseHeaders(attempt == 1 ? 409 : 200, -1);
            exchange.close();
            if (attempt == 1) received.countDown();
            else followingMove.countDown();
        });
        flaky.start();
        healthy.start();
        try (var http = new ClientHttp();
             var sender = new MoveSender(http, List.of(new PlayerInfo(0, "Alice", "http://localhost:1"),
                     new PlayerInfo(1, "Bob", url(flaky)), new PlayerInfo(2, "Charlie", url(healthy))), 0)) {
            sender.broadcast(new MovePayload("demo", 0, 0, 0, 0, 1, 1));
            assertTrue(received.await(2, TimeUnit.SECONDS), "Other peer receives while one retries");
            assertTrue(recovered.await(6, TimeUnit.SECONDS), "Temporary server error is retried");
            assertEquals(1, healthyAttempts.get(), "409 must not be retried");
            sender.broadcast(new MovePayload("demo", 3, 0, 1, 1, 2, 2));
            assertTrue(followingMove.await(3, TimeUnit.SECONDS), "Permanent failure allows later moves");
        } finally {
            flaky.stop(0);
            healthy.stop(0);
        }
    }

    @Test
    void movesQueuedDuringNetworkInterruptionArriveInOrderAfterReconnect() throws Exception {
        int port = freePort();
        var received = Collections.synchronizedList(new ArrayList<String>());
        var both = new CountDownLatch(2);
        try (var http = new ClientHttp();
             var sender = new MoveSender(http, List.of(new PlayerInfo(0, "Alice", "http://localhost:1"),
                     new PlayerInfo(1, "Bob", "http://127.0.0.1:" + port)), 0)) {
            // Bob is unreachable (connection refused), like a pulled cable.
            sender.broadcast(new MovePayload("demo", 0, 0, 0, 0, 1, 1));
            sender.broadcast(new MovePayload("demo", 2, 0, 1, 1, 2, 2));
            Thread.sleep(2500);
            var bob = recorder(port, received, both);
            try {
                assertTrue(both.await(6, TimeUnit.SECONDS), "Queued moves are delivered after reconnecting");
                assertEquals(List.of("/move 0", "/move 2"), received);
            } finally {
                bob.stop(0);
            }
        }
    }

    @Test
    void queuedMovesFollowAPeersNewAddress() throws Exception {
        var received = Collections.synchronizedList(new ArrayList<String>());
        var arrived = new CountDownLatch(1);
        var moved = recorder(0, received, arrived);
        try (var http = new ClientHttp();
             var sender = new MoveSender(http, List.of(new PlayerInfo(0, "Alice", "http://localhost:1"),
                     new PlayerInfo(1, "Bob", "http://127.0.0.1:" + freePort())), 0)) {
            sender.broadcast(new MovePayload("demo", 0, 0, 0, 0, 1, 1));
            Thread.sleep(500);
            assertTrue(sender.updatePeer(1, url(moved), 1));
            assertFalse(sender.updatePeer(1, "http://127.0.0.1:2", 1), "Stale announcements are ignored");
            assertTrue(arrived.await(5, TimeUnit.SECONDS), "Queued move follows the new address");
            assertEquals(List.of("/move 0"), received);
        } finally {
            moved.stop(0);
        }
    }

    @Test
    void addressAnnouncementOvertakesWaitingMoves() throws Exception {
        int port = freePort();
        var received = Collections.synchronizedList(new ArrayList<String>());
        var all = new CountDownLatch(3);
        try (var http = new ClientHttp();
             var sender = new MoveSender(http, List.of(new PlayerInfo(0, "Alice", "http://localhost:1"),
                     new PlayerInfo(1, "Bob", "http://127.0.0.1:" + port)), 0)) {
            sender.broadcast(new MovePayload("demo", 0, 0, 0, 0, 1, 1));
            sender.broadcast(new MovePayload("demo", 2, 0, 1, 1, 2, 2));
            Thread.sleep(500); // move 0 is now being retried
            sender.announce(new AddressPayload("demo", 0, "http://127.0.0.1:9100", 1));
            var bob = recorder(port, received, all);
            try {
                assertTrue(all.await(6, TimeUnit.SECONDS));
                assertEquals(List.of("/move 0", "/address", "/move 2"), received);
            } finally {
                bob.stop(0);
            }
        }
    }

    private static HttpServer recorder(int port, List<String> received, CountDownLatch latch) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes());
            String path = exchange.getRequestURI().getPath();
            received.add(path.equals("/move")
                    ? path + " " + ClientHttp.JSON.readValue(body, MovePayload.class).sequenceNumber() : path);
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
            latch.countDown();
        });
        server.start();
        return server;
    }

    private static int freePort() throws Exception {
        try (var socket = new java.net.ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static String url(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }
}
