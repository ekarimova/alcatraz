package com.alcatraz.client;

import java.net.*;

/** Finds and checks the local LAN address advertised to servers and peers. */
final class LocalAddress {
    private LocalAddress() {}

    /**
     * Finds the local interface address the OS would use to reach a target. Sends no packets.
     * @param target remote host
     * @param port remote port, used only for route selection
     * @return local address, or null when no route is currently available
     */
    static String toward(InetAddress target, int port) {
        if (target.isLoopbackAddress()) return target.getHostAddress();
        try (var socket = new DatagramSocket()) {
            socket.connect(target, port > 0 ? port : 80);
            var local = socket.getLocalAddress();
            return local == null || local.isAnyLocalAddress() ? null : local.getHostAddress();
        } catch (SocketException | java.io.UncheckedIOException e) {
            return null;
        }
    }

    /**
     * Finds the local address used to reach a URL's host.
     * @param url remote base URL
     * @return local address, or null when unresolvable or unroutable
     */
    static String toward(String url) {
        try {
            var uri = URI.create(url);
            return toward(InetAddress.getByName(uri.getHost()), uri.getPort());
        } catch (UnknownHostException | IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Checks whether an address is currently assigned to this machine.
     * @param host IP literal, optionally in IPv6 brackets
     * @return true for loopback or an address on an active interface
     */
    static boolean isAssigned(String host) {
        try {
            var address = InetAddress.getByName(host.replace("[", "").replace("]", ""));
            return address.isLoopbackAddress() || NetworkInterface.getByInetAddress(address) != null;
        } catch (UnknownHostException | SocketException e) {
            return false;
        }
    }

    /**
     * Checks for a loopback IP literal.
     * @param host IP literal, optionally in IPv6 brackets
     * @return true for loopback
     */
    static boolean isLoopback(String host) {
        try {
            return InetAddress.getByName(host.replace("[", "").replace("]", "")).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }

    /**
     * Builds a callback base URL.
     * @param host IP address
     * @param port listener port
     * @return HTTP base URL
     */
    static String callbackUrl(String host, int port) {
        return "http://" + (host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host) + ":" + port;
    }
}
