package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;

import com.beanit.josistack.AcseAssociation;
import com.beanit.josistack.AcseAssociationListener;
import com.beanit.josistack.ClientAcseSap;
import com.beanit.josistack.ServerAcseSap;
import de.felixhertweck.otproxy.config.ListenConfig;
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
 * <p>Every session holds one of the IED's (scarce) association slots, so sessions are capped
 * ({@code max_sessions}); an over-cap client is refused before any upstream association is opened.
 * Connections that complete the transport connection but never send the association request are
 * closed by josistack after {@link #HANDSHAKE_TIMEOUT_MS}; the transport's connection count is
 * capped at the session cap plus a small headroom.
 */
public class MmsPassthroughProxy {

    private static final Logger log = LoggerFactory.getLogger(MmsPassthroughProxy.class);

    private static final int UPSTREAM_RESPONSE_TIMEOUT_MS = 20000;
    private static final int UPSTREAM_FRAGMENT_TIMEOUT_MS = 10000;
    private static final long STOP_JOIN_MILLIS = 2000;

    /**
     * How long a connection may take to send the association request (josistack message timeout).
     */
    public static final int HANDSHAKE_TIMEOUT_MS = 10_000;

    /** Transport connections allowed beyond {@code max_sessions} (connections still in set-up). */
    public static final int TRANSPORT_HEADROOM = 4;

    private final InetAddress bindAddress;
    private final int bindPort;
    private final String upstreamHost;
    private final int upstreamPort;
    private final MmsPduInterceptor interceptor;
    private final UpstreamAcseParameters upstreamParameters;
    private final int maxSessions;

    private final Set<MmsSession> sessions = ConcurrentHashMap.newKeySet();
    private final AtomicLong sessionCounter = new AtomicLong();

    /** Session slots (including sessions still being set up). */
    private final Semaphore slots;

    private ServerAcseSap serverSap;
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
                UpstreamAcseParameters.defaults(),
                new ListenConfig().getMaxSessions());
    }

    /**
     * @param maxSessions concurrent sessions in total (at least 1)
     */
    public MmsPassthroughProxy(
            InetAddress bindAddress,
            int bindPort,
            String upstreamHost,
            int upstreamPort,
            MmsPduInterceptor interceptor,
            UpstreamAcseParameters upstreamParameters,
            int maxSessions) {
        if (maxSessions < 1) {
            throw new IllegalArgumentException("max_sessions must be at least 1");
        }
        this.upstreamParameters = upstreamParameters;
        this.maxSessions = maxSessions;
        this.slots = new Semaphore(maxSessions);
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
        serverSap = new ServerAcseSap(bindPort, 0, bindAddress, new Listener());
        // Waiting for the CR and the association request is bounded (josistack's defaults are
        // 60 s for the CR and forever for the association); handleConnection() resets the message
        // timeout to 0 once the association is accepted. The upstream associations use their own
        // ClientAcseSap timeouts.
        serverSap.serverTSap.setMessageTimeout(HANDSHAKE_TIMEOUT_MS);
        serverSap.serverTSap.setMessageFragmentTimeout(HANDSHAKE_TIMEOUT_MS);
        serverSap.serverTSap.setMaxConnections(maxSessions + TRANSPORT_HEADROOM);
        running = true;
        try {
            serverSap.startListening();
        } catch (IOException | RuntimeException e) {
            running = false;
            throw e;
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

    private void handleConnection(AcseAssociation downstream, ByteBuffer initiateRequest) {
        if (!running) {
            downstream.close();
            return;
        }
        String peer = peerAddress(downstream);
        // Before anything is opened upstream: an over-cap client must not cost an IED slot.
        if (!slots.tryAcquire()) {
            log.warn(
                    "MMS association from {} refused: session limit reached (max_sessions={})",
                    peer,
                    maxSessions);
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
            slots.release();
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
                            slots.release();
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
