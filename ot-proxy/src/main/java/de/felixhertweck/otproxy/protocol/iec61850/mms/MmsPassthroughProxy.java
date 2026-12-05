package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.beanit.josistack.AcseAssociation;
import com.beanit.josistack.AcseAssociationListener;
import com.beanit.josistack.ClientAcseSap;
import com.beanit.josistack.ServerAcseSap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Transparent IEC 61850 / MMS proxy. Every downstream ACSE association is paired with its own
 * upstream association; MMS PDUs are relayed through an {@link MmsPduInterceptor}.
 *
 * <p>Handshake: the downstream MMS Initiate-Request (the {@code psdu} of {@code
 * connectionIndication}) is sent upstream in the ACSE association request; the upstream's MMS
 * Initiate-Response ({@code getAssociateResponseAPdu()}) is used to accept the downstream
 * association. Negotiated parameters therefore come from the real IED.
 *
 * <p>Every session holds one of the IED's (scarce) association slots, so sessions are capped in
 * total and per client IP ({@link MmsSessionLimits}); an over-cap client is refused before any
 * upstream association is opened. Sessions without any PDU in either direction for the idle timeout
 * are closed by a watchdog (off by default).
 *
 * <p>Before a connection becomes a session it is in the handshake (COTP, then ACSE/MMS Initiate),
 * served by josistack. Those connections are bounded by a {@link HandshakeGate} (total and per IP,
 * absolute deadline) and josistack's message timeout, so silent clients cannot pin the transport's
 * connection slots; {@link #stop()} closes them as well.
 */
public class MmsPassthroughProxy {

    private static final Logger log = LoggerFactory.getLogger(MmsPassthroughProxy.class);

    private static final int UPSTREAM_RESPONSE_TIMEOUT_MS = 20000;
    private static final int UPSTREAM_FRAGMENT_TIMEOUT_MS = 10000;
    private static final long STOP_JOIN_MILLIS = 2000;

    private final InetAddress bindAddress;
    private final int bindPort;
    private final String upstreamHost;
    private final int upstreamPort;
    private final MmsPduInterceptor interceptor;
    private final UpstreamAcseParameters upstreamParameters;
    private final MmsSessionLimits limits;

    private final Set<MmsSession> sessions = ConcurrentHashMap.newKeySet();
    private final AtomicLong sessionCounter = new AtomicLong();

    /** Reserved session slots (including sessions still being set up), guarded by itself. */
    private final Map<String, Integer> slotsPerIp = new HashMap<>();

    private int slots;

    private ServerAcseSap serverSap;
    private volatile HandshakeGate handshakes;
    private ScheduledExecutorService idleWatchdog;
    private volatile boolean running;

    public MmsPassthroughProxy(int bindPort, String upstreamHost, int upstreamPort) {
        this(null, bindPort, upstreamHost, upstreamPort, MmsPduInterceptor.PASS_THROUGH);
    }

    public MmsPassthroughProxy(
            InetAddress bindAddress,
            int bindPort,
            String upstreamHost,
            int upstreamPort,
            MmsPduInterceptor interceptor) {
        this(
                bindAddress,
                bindPort,
                upstreamHost,
                upstreamPort,
                interceptor,
                UpstreamAcseParameters.defaults());
    }

    public MmsPassthroughProxy(
            InetAddress bindAddress,
            int bindPort,
            String upstreamHost,
            int upstreamPort,
            MmsPduInterceptor interceptor,
            UpstreamAcseParameters upstreamParameters) {
        this(
                bindAddress,
                bindPort,
                upstreamHost,
                upstreamPort,
                interceptor,
                upstreamParameters,
                MmsSessionLimits.defaults());
    }

    public MmsPassthroughProxy(
            InetAddress bindAddress,
            int bindPort,
            String upstreamHost,
            int upstreamPort,
            MmsPduInterceptor interceptor,
            UpstreamAcseParameters upstreamParameters,
            MmsSessionLimits limits) {
        this.upstreamParameters = upstreamParameters;
        this.limits = limits;
        this.bindAddress = bindAddress;
        this.bindPort = bindPort;
        this.upstreamHost = upstreamHost;
        this.upstreamPort = upstreamPort;
        this.interceptor = interceptor;
    }

    public synchronized void start() throws IOException {
        if (running) {
            return;
        }
        HandshakeGate gate =
                new HandshakeGate(
                        limits.maxHandshakes(),
                        limits.maxHandshakesPerIp(),
                        limits.handshakeTimeout());
        serverSap = new ServerAcseSap(bindPort, 0, bindAddress, new Listener(), gate);
        // Waiting for the CR and the AARQ is bounded (josistack's default is to wait forever);
        // handleConnection() resets the timeout to 0 once the association is accepted. The
        // upstream associations use their own ClientAcseSap timeouts and are unaffected.
        serverSap.serverTSap.setMessageTimeout(
                (int) Math.min(Integer.MAX_VALUE, limits.handshakeTimeout().toMillis()));
        serverSap.serverTSap.setMaxConnections(limits.transportConnectionCap());
        handshakes = gate;
        running = true;
        try {
            serverSap.startListening();
        } catch (IOException | RuntimeException e) {
            running = false;
            gate.close();
            throw e;
        }
        if (limits.idleTimeoutEnabled()) {
            long period = Math.clamp(limits.idleTimeout().toMillis() / 4, 50L, 1000L);
            idleWatchdog =
                    Executors.newSingleThreadScheduledExecutor(
                            r -> {
                                Thread t = new Thread(r, "mms-idle-watchdog-" + bindPort);
                                t.setDaemon(true);
                                return t;
                            });
            idleWatchdog.scheduleWithFixedDelay(
                    this::closeIdleSessions, period, period, TimeUnit.MILLISECONDS);
        }
        log.info(
                "MMS pass-through proxy listening on port {} -> {}:{}",
                bindPort,
                upstreamHost,
                upstreamPort);
    }

    public synchronized void stop() {
        if (!running) {
            return;
        }
        running = false;
        serverSap.stopListening();
        // josistack leaves accepted connections alone; those still in the handshake are ours.
        handshakes.close();
        if (idleWatchdog != null) {
            idleWatchdog.shutdownNow();
            idleWatchdog = null;
        }
        List<MmsSession> snapshot = List.copyOf(sessions);
        for (MmsSession s : snapshot) {
            s.close();
        }
        for (MmsSession s : snapshot) {
            s.awaitTermination(STOP_JOIN_MILLIS);
        }
        log.info("MMS pass-through proxy stopped");
    }

    /** Address the proxy binds to; {@code null} means all interfaces. */
    public InetAddress bindAddress() {
        return bindAddress;
    }

    /** Number of currently active proxied sessions. */
    public int sessionCount() {
        return sessions.size();
    }

    /** Number of connections that are still in the handshake. */
    public int handshakeCount() {
        HandshakeGate gate = handshakes;
        return gate != null ? gate.pendingCount() : 0;
    }

    /** Closes sessions without any PDU in either direction for the idle timeout. */
    private void closeIdleSessions() {
        long limit = limits.idleTimeout().toNanos();
        for (MmsSession s : sessions) {
            if (!s.isClosed() && s.idleNanos() >= limit) {
                log.info(
                        "MMS session {} ({}) without traffic for {} ms, closing",
                        s.id(),
                        s.peerAddress(),
                        limits.idleTimeout().toMillis());
                try {
                    s.close();
                } catch (RuntimeException e) {
                    log.warn("Closing idle session {} failed: {}", s.id(), e.toString());
                }
            }
        }
    }

    /** Reserves a session slot for {@code peer}; false if a cap is reached. */
    private boolean reserveSlot(String peer) {
        synchronized (slotsPerIp) {
            int forPeer = slotsPerIp.getOrDefault(peer, 0);
            if (slots >= limits.maxSessions() || forPeer >= limits.maxSessionsPerIp()) {
                return false;
            }
            slots++;
            slotsPerIp.put(peer, forPeer + 1);
            return true;
        }
    }

    private void releaseSlot(String peer) {
        synchronized (slotsPerIp) {
            slots--;
            slotsPerIp.computeIfPresent(peer, (k, v) -> v > 1 ? v - 1 : null);
        }
    }

    private void handleConnection(AcseAssociation downstream, ByteBuffer initiateRequest) {
        HandshakeGate gate = handshakes;
        if (!running || gate == null) {
            downstream.close();
            return;
        }
        // The handshake is over: leave the gate. A connection the gate no longer knows timed out
        // (or belongs to an earlier start()) and is already being closed; it must not proceed.
        Optional<Socket> socket = AcseSockets.socket(downstream);
        if (socket.isEmpty() || !gate.complete(socket.get())) {
            log.warn("MMS association dropped: handshake timed out or connection not tracked");
            downstream.close();
            return;
        }
        String peer = peerAddress(downstream);
        // Before anything is opened upstream: an over-cap client must not cost an IED slot.
        if (!reserveSlot(peer)) {
            log.warn(
                    "MMS association from {} refused: session limit reached (max_sessions={},"
                            + " max_sessions_per_ip={})",
                    peer,
                    limits.maxSessions(),
                    limits.maxSessionsPerIp());
            // No MMS reject is possible before accept(); dropping the connection aborts it.
            downstream.close();
            return;
        }
        AcseAssociation upstream = null;
        try {
            upstream = associateUpstream(initiateRequest);
            ByteBuffer initiateResponse = upstream.getAssociateResponseAPdu();
            if (initiateResponse == null) {
                throw new IOException("Upstream returned no MMS Initiate-Response");
            }
            downstream.accept(initiateResponse);
            downstream.setMessageTimeout(0);
            upstream.setMessageTimeout(0);
        } catch (IOException | RuntimeException e) {
            log.warn("Could not establish proxied association: {}", e.toString());
            if (upstream != null) {
                upstream.disconnect();
            }
            downstream.close();
            releaseSlot(peer);
            return;
        }

        String id = Long.toString(sessionCounter.incrementAndGet());
        MmsSession session =
                new MmsSession(
                        id,
                        peer,
                        downstream,
                        upstream,
                        interceptor.forSession(peer),
                        s -> {
                            sessions.remove(s);
                            releaseSlot(s.peerAddress());
                        });
        sessions.add(session);
        if (!running) { // stop() raced with setup
            session.close();
            return;
        }
        log.info("MMS session {} established ({})", id, peer);
        session.start(); // spawns nothing if a concurrent stop() already closed the session
    }

    /**
     * IP address of the downstream peer (see {@link AcseSockets}). Returns {@code "unknown"} if it
     * cannot be determined.
     */
    static String peerAddress(AcseAssociation association) {
        Optional<Socket> socket = AcseSockets.socket(association);
        if (socket.isPresent() && socket.get().getInetAddress() != null) {
            return socket.get().getInetAddress().getHostAddress();
        }
        log.warn("Could not determine downstream peer address");
        return "unknown";
    }

    private AcseAssociation associateUpstream(ByteBuffer initiateRequest) throws IOException {
        ClientAcseSap clientSap = new ClientAcseSap();
        upstreamParameters.applyTo(clientSap);
        clientSap.tSap.setMessageTimeout(UPSTREAM_RESPONSE_TIMEOUT_MS);
        clientSap.tSap.setMessageFragmentTimeout(UPSTREAM_FRAGMENT_TIMEOUT_MS);
        return clientSap.associate(
                InetAddress.getByName(upstreamHost), upstreamPort, null, -1, null, initiateRequest);
    }

    private final class Listener implements AcseAssociationListener {
        @Override
        public void connectionIndication(AcseAssociation association, ByteBuffer psdu) {
            handleConnection(association, psdu);
        }

        @Override
        public void serverStoppedListeningIndication(IOException e) {
            if (running) {
                log.error("MMS proxy server socket stopped unexpectedly", e);
            }
        }
    }
}
