package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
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

    private final Set<MmsSession> sessions = ConcurrentHashMap.newKeySet();
    private final AtomicLong sessionCounter = new AtomicLong();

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
                UpstreamAcseParameters.defaults());
    }

    public MmsPassthroughProxy(
            InetAddress bindAddress,
            int bindPort,
            String upstreamHost,
            int upstreamPort,
            MmsPduInterceptor interceptor,
            UpstreamAcseParameters upstreamParameters) {
        this.upstreamParameters = upstreamParameters;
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

    /** Number of currently active proxied sessions. */
    public int sessionCount() {
        return sessions.size();
    }

    private void handleConnection(AcseAssociation downstream, ByteBuffer initiateRequest) {
        if (!running) {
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
            // No MMS reject is possible before accept(); dropping the connection aborts it.
            downstream.close();
            return;
        }

        String id = Long.toString(sessionCounter.incrementAndGet());
        MmsSession session =
                new MmsSession(
                        id,
                        downstream,
                        upstream,
                        interceptor.forSession(peerAddress(downstream)),
                        sessions::remove);
        sessions.add(session);
        if (!running) { // stop() raced with setup
            session.close();
            return;
        }
        log.info("MMS session {} established", id);
        session.start();
    }

    /**
     * IP address of the downstream peer. {@code AcseAssociation} exposes neither its transport
     * connection nor the socket, so the private {@code tConnection} / {@code socket} fields of the
     * (pinned) iec61850bean 1.9.0 are read reflectively. Returns {@code "unknown"} if that fails.
     */
    static String peerAddress(AcseAssociation association) {
        try {
            Field tConnectionField = AcseAssociation.class.getDeclaredField("tConnection");
            tConnectionField.setAccessible(true);
            Object tConnection = tConnectionField.get(association);
            Field socketField = tConnection.getClass().getDeclaredField("socket");
            socketField.setAccessible(true);
            Socket socket = (Socket) socketField.get(tConnection);
            if (socket.getInetAddress() != null) {
                return socket.getInetAddress().getHostAddress();
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            log.warn("Could not determine downstream peer address: {}", e.toString());
        }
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
