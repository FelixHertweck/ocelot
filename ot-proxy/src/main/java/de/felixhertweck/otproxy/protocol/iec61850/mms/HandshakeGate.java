package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.net.ServerSocketFactory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Bounds connections that have not completed the handshake yet (COTP CR/CC, then the ACSE AARQ
 * carrying the MMS Initiate-Request). josistack serves each accepted socket on its own thread until
 * {@code connectionIndication}; without a bound, clients that connect and then stay silent would
 * pin josistack's connection slots forever and lock everybody out.
 *
 * <p>Plugged into {@code ServerAcseSap} as its {@link ServerSocketFactory}: the server socket it
 * creates registers every accepted socket as a pending handshake and closes it right away if the
 * total or per-IP cap is reached. A pending handshake ends when
 *
 * <ul>
 *   <li>the association indication reaches the proxy ({@link #complete(Socket)}),
 *   <li>the socket is closed (josistack gave up, or the peer left), or
 *   <li>its deadline expires: the socket is closed, which makes josistack's blocked read fail.
 * </ul>
 *
 * The deadline is absolute (from accept), so a client trickling single bytes cannot extend it.
 * {@link #close()} closes every connection still in the handshake (used by {@code stop()}, as
 * josistack's {@code stopListening} only closes the server socket).
 */
final class HandshakeGate extends ServerSocketFactory implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(HandshakeGate.class);

    private final int maxHandshakes;
    private final int maxPerIp;
    private final Duration timeout;
    private final ScheduledThreadPoolExecutor deadlines;

    /** Guards {@link #pending}, {@link #perIp} and {@link #closed}. */
    private final Object lock = new Object();

    private final Map<HandshakeSocket, String> pending = new HashMap<>();
    private final Map<String, Integer> perIp = new HashMap<>();
    private boolean closed;

    HandshakeGate(int maxHandshakes, int maxPerIp, Duration timeout) {
        this.maxHandshakes = maxHandshakes;
        this.maxPerIp = maxPerIp;
        this.timeout = timeout;
        this.deadlines =
                new ScheduledThreadPoolExecutor(
                        1,
                        r -> {
                            Thread t = Executors.defaultThreadFactory().newThread(r);
                            t.setName("mms-handshake-deadline");
                            t.setDaemon(true);
                            return t;
                        });
        deadlines.setRemoveOnCancelPolicy(true);
    }

    /** Number of connections currently in the handshake. */
    int pendingCount() {
        synchronized (lock) {
            return pending.size();
        }
    }

    /**
     * Ends the handshake of {@code socket} (the association indication arrived). Returns false if
     * the socket is not a pending handshake of this gate any more (its deadline expired, it was
     * closed, or it was never registered): the caller must then drop the connection.
     */
    boolean complete(Socket socket) {
        return socket instanceof HandshakeSocket hs && release(hs);
    }

    /** Closes every connection still in the handshake; later accepted sockets are closed too. */
    @Override
    public void close() {
        List<HandshakeSocket> open;
        synchronized (lock) {
            closed = true;
            open = new ArrayList<>(pending.keySet());
        }
        for (HandshakeSocket s : open) {
            closeQuietly(s);
        }
        deadlines.shutdownNow();
    }

    private boolean admit(HandshakeSocket socket) {
        String ip = ip(socket);
        synchronized (lock) {
            int forIp = perIp.getOrDefault(ip, 0);
            if (closed || pending.size() >= maxHandshakes || forIp >= maxPerIp) {
                if (!closed) {
                    log.warn(
                            "MMS connection from {} refused: too many connections in the handshake"
                                    + " (max_handshakes={}, max_handshakes_per_ip={})",
                            ip,
                            maxHandshakes,
                            maxPerIp);
                }
                return false;
            }
            pending.put(socket, ip);
            perIp.put(ip, forIp + 1);
        }
        try {
            socket.deadline =
                    deadlines.schedule(
                            () -> expire(socket), timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (RuntimeException e) { // scheduler shut down by a concurrent close()
            release(socket);
            return false;
        }
        return true;
    }

    /** Removes {@code socket} from the pending handshakes; false if it was not pending. */
    private boolean release(HandshakeSocket socket) {
        synchronized (lock) {
            String ip = pending.remove(socket);
            if (ip == null) {
                return false;
            }
            perIp.computeIfPresent(ip, (k, v) -> v > 1 ? v - 1 : null);
        }
        ScheduledFuture<?> deadline = socket.deadline;
        if (deadline != null) {
            deadline.cancel(false);
        }
        return true;
    }

    private void expire(HandshakeSocket socket) {
        if (release(socket)) {
            log.warn(
                    "MMS connection from {} closed: handshake not completed within {} ms",
                    ip(socket),
                    timeout.toMillis());
            closeQuietly(socket);
        }
    }

    private static String ip(Socket socket) {
        InetAddress address = socket.getInetAddress();
        return address != null ? address.getHostAddress() : "unknown";
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // closed anyway
        }
    }

    // --- ServerSocketFactory ---

    @Override
    public ServerSocket createServerSocket(int port) throws IOException {
        return new GatedServerSocket(port, 0, null);
    }

    @Override
    public ServerSocket createServerSocket(int port, int backlog) throws IOException {
        return new GatedServerSocket(port, backlog, null);
    }

    @Override
    public ServerSocket createServerSocket(int port, int backlog, InetAddress bindAddress)
            throws IOException {
        return new GatedServerSocket(port, backlog, bindAddress);
    }

    /** A server socket whose {@link #accept()} only returns sockets admitted by the gate. */
    private final class GatedServerSocket extends ServerSocket {

        GatedServerSocket(int port, int backlog, InetAddress bindAddress) throws IOException {
            super(port, backlog, bindAddress);
        }

        @Override
        public Socket accept() throws IOException {
            while (true) {
                HandshakeSocket socket = new HandshakeSocket();
                implAccept(socket);
                if (admit(socket)) {
                    return socket;
                }
                closeQuietly(socket); // over a cap: refused before josistack sees it
            }
        }
    }

    /** An accepted socket that leaves the pending handshakes when it is closed. */
    private final class HandshakeSocket extends Socket {

        private volatile ScheduledFuture<?> deadline;

        @Override
        public void close() throws IOException {
            release(this);
            super.close();
        }
    }
}
