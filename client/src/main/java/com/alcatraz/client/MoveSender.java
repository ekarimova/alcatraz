package com.alcatraz.client;

import com.alcatraz.client.Messages.*;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;
import java.util.logging.Logger;

/** Gives each peer its own outgoing queue and worker. */
final class MoveSender implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(MoveSender.class.getName());
    private static final long RETRY_MS = 2000;
    private final ClientHttp http;
    private final List<Peer> peers;
    private final ExecutorService workers = Executors.newCachedThreadPool(Thread.ofPlatform().daemon().factory());

    /**
     * Starts a sender for each remote player.
     * @param http shared HTTP transport
     * @param players frozen roster
     * @param localId local player ID
     */
    MoveSender(ClientHttp http, List<PlayerInfo> players, int localId) {
        this.http = http;
        peers = players.stream().filter(p -> p.id() != localId).map(Peer::new).toList();
        peers.forEach(peer -> workers.submit(() -> deliver(peer)));
    }

    /**
     * Queues the local move for every peer.
     * @param move completed local move
     */
    void broadcast(MovePayload move) {
        peers.forEach(peer -> peer.queue.addLast(new Outgoing("/move", move, "move " + move.sequenceNumber())));
    }

    /**
     * Queues the local player's new callback address for every peer, ahead of waiting moves.
     * @param address new local address announcement
     */
    void announce(AddressPayload address) {
        peers.forEach(peer -> peer.queue.addFirst(new Outgoing("/address", address,
                "address " + address.callbackUrl())));
    }

    /**
     * Redirects delivery to a peer's new callback address; older announcements are ignored.
     * @param playerId remote player
     * @param callbackUrl new normalized base URL
     * @param version announcement version
     * @return true when the address was changed
     */
    boolean updatePeer(int playerId, String callbackUrl, long version) {
        for (var peer : peers) {
            if (peer.player.id() != playerId) continue;
            synchronized (peer) {
                if (version <= peer.version) return false;
                peer.version = version;
                peer.url = callbackUrl;
            }
            LOG.info("Player " + peer.player.name() + " moved to " + callbackUrl);
            return true;
        }
        return false;
    }

    /**
     * Lists the peers' current callback addresses.
     * @return base URLs, used to find a route after a local address change
     */
    List<String> peerUrls() {
        return peers.stream().map(peer -> peer.url).toList();
    }

    /**
     * Sends queued messages in order, retrying temporary failures. The peer's current URL is read
     * on every attempt, so a message stuck on an old address follows an address update.
     * @param peer recipient and its queue
     */
    private void deliver(Peer peer) {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                var message = peer.queue.takeFirst();
                boolean retry;
                do {
                    retry = false;
                    String url = peer.url;
                    try {
                        int status = http.send("POST", url + message.path, message.body, null,
                                Duration.ofSeconds(3)).statusCode();
                        if (status >= 500 && status <= 599) retry = true;
                        else if (status != 200 && !url.equals(peer.url)) retry = true; // reached a stale address
                        else if (status != 200) LOG.warning("Dropped " + message.label
                                + " for " + peer.player.name() + ": HTTP " + status);
                    } catch (IOException e) {
                        retry = true;
                    }
                    if (retry) {
                        LOG.info("Waiting to deliver " + message.label + " to " + peer.player.name());
                        Thread.sleep(RETRY_MS);
                    }
                } while (retry);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Stops all peer sender workers. */
    @Override
    public void close() {
        workers.shutdownNow();
    }

    private record Outgoing(String path, Object body, String label) {}

    private static final class Peer {
        final PlayerInfo player;
        final BlockingDeque<Outgoing> queue = new LinkedBlockingDeque<>();
        volatile String url;
        long version;

        Peer(PlayerInfo player) {
            this.player = player;
            url = player.callbackUrl();
        }
    }
}
