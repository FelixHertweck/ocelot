package de.felixhertweck.otproxy.integration;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.beanit.iec61850bean.BasicDataAttribute;
import com.beanit.iec61850bean.BdaBoolean;
import com.beanit.iec61850bean.BdaFloat32;
import com.beanit.iec61850bean.ClientAssociation;
import com.beanit.iec61850bean.ClientSap;
import com.beanit.iec61850bean.Fc;
import com.beanit.iec61850bean.FcModelNode;
import com.beanit.iec61850bean.ModelNode;
import com.beanit.iec61850bean.SclParser;
import com.beanit.iec61850bean.ServerEventListener;
import com.beanit.iec61850bean.ServerModel;
import com.beanit.iec61850bean.ServerSap;
import com.beanit.iec61850bean.ServiceError;
import com.beanit.jositransport.ClientTSap;
import com.beanit.jositransport.TConnection;
import de.felixhertweck.otproxy.protocol.iec61850.NoOpClientEventListener;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsPassthroughProxy;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsPduInterceptor;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsSessionLimits;
import de.felixhertweck.otproxy.protocol.iec61850.mms.UpstreamAcseParameters;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Phase 1 spike: the MMS pass-through proxy relays ACSE associations and MMS PDUs between an {@code
 * iec61850bean} client and a fake IED ({@code iec61850bean} ServerSap) without inspecting them.
 */
class MmsPassthroughIntegrationTest {

    private static final String XCBR_POS = "RelayIEDPROT/XCBR1.Pos";
    private static final String XCBR_CTLVAL = "RelayIEDPROT/XCBR1.Pos.Oper.ctlVal";
    private static final String MMXU_TOTW = "RelayIEDPROT/MMXU1.TotW.mag.f";

    private final List<Boolean> iedReceivedCtlVals = new CopyOnWriteArrayList<>();

    private ServerSap fakeIed;
    private int iedPort;
    private MmsPassthroughProxy proxy;
    private int proxyPort;

    @BeforeEach
    void setUp() throws Exception {
        String icdPath = Path.of(getClass().getResource("/test-relay.icd").toURI()).toString();
        ServerModel iedModel = SclParser.parse(icdPath).get(0);
        iedPort = findFreePort();
        fakeIed = new ServerSap(iedPort, 0, null, iedModel, null);
        fakeIed.startListening(
                new ServerEventListener() {
                    @Override
                    public List<ServiceError> write(List<BasicDataAttribute> bdas) {
                        for (BasicDataAttribute bda : bdas) {
                            if (bda.getReference().toString().equals(XCBR_CTLVAL)
                                    && bda instanceof BdaBoolean b) {
                                iedReceivedCtlVals.add(b.getValue());
                            }
                        }
                        return null;
                    }

                    @Override
                    public void serverStoppedListening(ServerSap serverSap) {}
                });

        proxyPort = findFreePort();
        proxy = new MmsPassthroughProxy(proxyPort, "127.0.0.1", iedPort);
        proxy.start();
    }

    @AfterEach
    void tearDown() {
        if (proxy != null) proxy.stop();
        if (fakeIed != null) fakeIed.stop();
    }

    @Test
    void retrieveModelThroughProxyMatchesDirectConnection() throws Exception {
        Set<String> direct;
        ClientAssociation a = associate(iedPort);
        try {
            direct = leafReferences(a.retrieveModel());
        } finally {
            a.close();
        }

        Set<String> viaProxy;
        ClientAssociation b = associate(proxyPort);
        try {
            viaProxy = leafReferences(b.retrieveModel());
        } finally {
            b.close();
        }

        assertThat(direct).isNotEmpty();
        assertThat(viaProxy).isEqualTo(direct);
        assertThat(viaProxy).contains("RelayIEDPROT/XCBR1.Pos.Oper.ctlVal [CO]");
    }

    @Test
    void getAllDataValuesReturnsValuesSetOnIed() throws Exception {
        ServerModel copy = fakeIed.getModelCopy();
        BdaFloat32 totW = (BdaFloat32) copy.findModelNode(MMXU_TOTW, Fc.MX);
        totW.setFloat(123.5f);
        fakeIed.setValues(List.of(totW));

        ClientAssociation association = associate(proxyPort);
        try {
            ServerModel model = association.retrieveModel();
            association.getAllDataValues();
            BdaFloat32 seen = (BdaFloat32) model.findModelNode(MMXU_TOTW, Fc.MX);
            assertThat(seen.getFloat()).isEqualTo(123.5f);
        } finally {
            association.close();
        }
    }

    @Test
    void directOperateReachesIedWithCtlVal() throws Exception {
        ClientAssociation association = associate(proxyPort);
        try {
            ServerModel model = association.retrieveModel();
            BdaBoolean ctlVal = (BdaBoolean) model.findModelNode(XCBR_CTLVAL, Fc.CO);
            ctlVal.setValue(true);
            association.operate((FcModelNode) model.findModelNode(XCBR_POS, Fc.CO));
            ctlVal.setValue(false);
            association.operate((FcModelNode) model.findModelNode(XCBR_POS, Fc.CO));
        } finally {
            association.close();
        }
        assertThat(iedReceivedCtlVals).containsExactly(true, false);
    }

    @Test
    void concurrentClientsGetOwnUpstreamAssociations() throws Exception {
        ClientAssociation a = associate(proxyPort);
        ClientAssociation b = associate(proxyPort);
        try {
            assertThat(a.retrieveModel()).isNotNull();
            assertThat(b.retrieveModel()).isNotNull();
            assertThat(proxy.sessionCount()).isEqualTo(2);
            a.getAllDataValues();
            b.getAllDataValues();

            // Closing one client must not affect the other.
            a.close();
            awaitSessions(1);
            b.getAllDataValues();
        } finally {
            a.close();
            b.close();
        }
        awaitSessions(0);
    }

    @Test
    void closingClientClosesUpstreamAndStopIsClean() throws Exception {
        ClientAssociation association = associate(proxyPort);
        association.retrieveModel();
        assertThat(proxy.sessionCount()).isEqualTo(1);
        association.close();
        awaitSessions(0);

        // stop() closes sessions that are still open; the client observes the disconnect.
        ClientAssociation open = associate(proxyPort);
        open.retrieveModel();
        assertThat(proxy.sessionCount()).isEqualTo(1);
        proxy.stop();
        assertThat(proxy.sessionCount()).isZero();
        open.close();
    }

    @Test
    void idleSessionSurvivesAndUpstreamFailureRejectsClient() throws Exception {
        ClientAssociation association = associate(proxyPort);
        try {
            association.retrieveModel();
            Thread.sleep(1500);
            association.getAllDataValues(); // still works after idling
        } finally {
            association.close();
        }

        fakeIed.stop();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> associate(proxyPort))
                .isInstanceOf(IOException.class);
        assertThat(proxy.sessionCount()).isZero();
    }

    @Test
    void sessionsOverACapAreRefusedBeforeAnUpstreamAssociationIsOpened() throws Exception {
        // per-IP cap (all test clients are 127.0.0.1) and global cap
        for (MmsSessionLimits limits :
                new MmsSessionLimits[] {
                    new MmsSessionLimits(5, 1, Duration.ZERO),
                    new MmsSessionLimits(1, 5, Duration.ZERO)
                }) {
            try (CountingRelay relay = new CountingRelay(iedPort)) {
                int port = findFreePort();
                MmsPassthroughProxy capped =
                        new MmsPassthroughProxy(
                                null,
                                port,
                                "127.0.0.1",
                                relay.port(),
                                MmsPduInterceptor.PASS_THROUGH,
                                UpstreamAcseParameters.defaults(),
                                limits);
                capped.start();
                try {
                    ClientAssociation first = associate(port);
                    first.retrieveModel();
                    assertThat(relay.connections()).isEqualTo(1);

                    org.assertj.core.api.Assertions.assertThatThrownBy(() -> associate(port))
                            .isInstanceOf(IOException.class);
                    assertThat(relay.connections()).as("no IED slot used").isEqualTo(1);
                    assertThat(capped.sessionCount()).isEqualTo(1);

                    // closing frees the slot
                    first.close();
                    long deadline = System.nanoTime() + 5_000_000_000L;
                    while (capped.sessionCount() != 0 && System.nanoTime() < deadline) {
                        Thread.sleep(20);
                    }
                    ClientAssociation again = associate(port);
                    again.retrieveModel();
                    assertThat(relay.connections()).isEqualTo(2);
                    again.close();
                } finally {
                    capped.stop();
                }
            }
        }
    }

    @Test
    void idleSessionsAreClosedWhileTrafficKeepsThemOpen() throws Exception {
        int port = findFreePort();
        MmsPassthroughProxy idle =
                new MmsPassthroughProxy(
                        null,
                        port,
                        "127.0.0.1",
                        iedPort,
                        MmsPduInterceptor.PASS_THROUGH,
                        UpstreamAcseParameters.defaults(),
                        new MmsSessionLimits(8, 4, Duration.ofMillis(600)));
        idle.start();
        try {
            ClientAssociation association = associate(port);
            association.retrieveModel();
            for (int i = 0; i < 8; i++) { // 1.6 s of traffic, well beyond the timeout
                Thread.sleep(200);
                association.getAllDataValues();
            }
            assertThat(idle.sessionCount()).isEqualTo(1);

            long deadline = System.nanoTime() + 5_000_000_000L;
            while (idle.sessionCount() != 0 && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }
            assertThat(idle.sessionCount()).isZero();
            org.assertj.core.api.Assertions.assertThatThrownBy(association::getAllDataValues)
                    .isInstanceOf(Exception.class);
            association.close();
        } finally {
            idle.stop();
        }
    }

    @Test
    void stalledHandshakesAreBoundedAndTimeOutSoClientsAreNotLockedOut() throws Exception {
        // As in the review reproducer: clients complete COTP CR/CC and never send the AARQ.
        int port = findFreePort();
        MmsPassthroughProxy guarded =
                new MmsPassthroughProxy(
                        null,
                        port,
                        "127.0.0.1",
                        iedPort,
                        MmsPduInterceptor.PASS_THROUGH,
                        UpstreamAcseParameters.defaults(),
                        new MmsSessionLimits(8, 4, Duration.ZERO, Duration.ofSeconds(2), 16, 4));
        guarded.start();
        List<TConnection> stalled = new ArrayList<>();
        List<Socket> silent = new ArrayList<>();
        try {
            int refused = 0;
            for (int i = 0; i < 40; i++) {
                try {
                    stalled.add(new ClientTSap().connectTo(InetAddress.getLoopbackAddress(), port));
                } catch (IOException e) {
                    refused++; // over max_handshakes_per_ip: closed right after accept
                }
            }
            // A plain TCP connection that never even sends the CR is not admitted either.
            assertThatThrownBy(() -> silent.add(silentConnection(port)))
                    .isInstanceOf(IOException.class);
            assertThat(stalled).hasSize(4);
            assertThat(refused).isEqualTo(36);
            assertThat(guarded.handshakeCount()).isEqualTo(4);

            // After the handshake timeout the stalled connections are closed...
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (guarded.handshakeCount() != 0 && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertThat(guarded.handshakeCount()).isZero();
            for (TConnection t : stalled) {
                assertThatThrownBy(() -> receive(t)).isInstanceOf(IOException.class);
            }
            // ...a connection that never sent the CR as well (absolute deadline)...
            Socket quiet = silentConnection(port);
            silent.add(quiet);
            quiet.setSoTimeout(5000);
            assertThat(quiet.getInputStream().read()).isEqualTo(-1);

            // ...and a legitimate client gets through while the attackers stay connected.
            ClientAssociation association = associate(port);
            association.retrieveModel();
            assertThat(guarded.sessionCount()).isEqualTo(1);
            association.close();
        } finally {
            guarded.stop();
            for (TConnection t : stalled) {
                t.close();
            }
            for (Socket s : silent) {
                s.close();
            }
        }
    }

    @Test
    void stopClosesConnectionsStillInTheHandshake() throws Exception {
        int port = findFreePort();
        MmsPassthroughProxy guarded =
                new MmsPassthroughProxy(
                        null,
                        port,
                        "127.0.0.1",
                        iedPort,
                        MmsPduInterceptor.PASS_THROUGH,
                        UpstreamAcseParameters.defaults(),
                        new MmsSessionLimits(8, 4, Duration.ZERO, Duration.ofSeconds(60), 16, 4));
        guarded.start();
        TConnection stalled = new ClientTSap().connectTo(InetAddress.getLoopbackAddress(), port);
        try {
            assertThat(guarded.handshakeCount()).isEqualTo(1);
            long started = System.nanoTime();
            guarded.stop();
            assertThat(guarded.handshakeCount()).isZero();
            assertThatThrownBy(() -> receive(stalled)).isInstanceOf(IOException.class);
            assertThat(System.nanoTime() - started).isLessThan(10_000_000_000L);
        } finally {
            stalled.close();
        }
    }

    // --- Helpers ---

    /** Waits up to 5 s for a TPDU; an IOException (EOF) means the proxy closed the connection. */
    private static void receive(TConnection connection) throws Exception {
        connection.setMessageTimeout(5000);
        connection.receive(java.nio.ByteBuffer.allocate(1024));
    }

    /** A TCP connection that never sends anything; throws if the proxy closes it at once. */
    private static Socket silentConnection(int port) throws IOException {
        Socket socket = new Socket(InetAddress.getLoopbackAddress(), port);
        socket.setSoTimeout(300);
        try {
            if (socket.getInputStream().read() == -1) {
                socket.close();
                throw new IOException("closed by the proxy");
            }
        } catch (java.net.SocketTimeoutException stillOpen) {
            return socket;
        } catch (IOException e) {
            socket.close();
            throw e;
        }
        return socket;
    }

    /** TCP relay in front of the fake IED that counts the connections it forwards. */
    private static final class CountingRelay implements AutoCloseable {
        private final ServerSocket server;
        private final AtomicInteger connections = new AtomicInteger();
        private final List<Socket> sockets = new CopyOnWriteArrayList<>();

        CountingRelay(int targetPort) throws IOException {
            server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
            Thread acceptor =
                    new Thread(
                            () -> {
                                try {
                                    while (true) {
                                        Socket in = server.accept();
                                        connections.incrementAndGet();
                                        Socket out = new Socket("127.0.0.1", targetPort);
                                        sockets.add(in);
                                        sockets.add(out);
                                        pipe(in, out);
                                        pipe(out, in);
                                    }
                                } catch (IOException ignored) {
                                    // closed
                                }
                            },
                            "relay-accept");
            acceptor.setDaemon(true);
            acceptor.start();
        }

        private static void pipe(Socket from, Socket to) {
            Thread t =
                    new Thread(
                            () -> {
                                try {
                                    from.getInputStream().transferTo(to.getOutputStream());
                                } catch (IOException ignored) {
                                    // closed
                                } finally {
                                    try {
                                        to.close();
                                        from.close();
                                    } catch (IOException ignored) {
                                        // closed
                                    }
                                }
                            },
                            "relay-pipe");
            t.setDaemon(true);
            t.start();
        }

        int port() {
            return server.getLocalPort();
        }

        int connections() {
            return connections.get();
        }

        @Override
        public void close() throws IOException {
            server.close();
            for (Socket s : sockets) {
                s.close();
            }
        }
    }

    private void awaitSessions(int expected) throws InterruptedException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (proxy.sessionCount() != expected && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(proxy.sessionCount()).isEqualTo(expected);
    }

    private static Set<String> leafReferences(ServerModel model) {
        Set<String> out = new TreeSet<>();
        collect(model, out);
        return out;
    }

    private static void collect(ModelNode node, Set<String> out) {
        if (node instanceof BasicDataAttribute bda) {
            out.add(bda.getReference() + " [" + bda.getFc() + "]");
        }
        if (node.getChildren() == null) {
            return;
        }
        for (ModelNode child : node.getChildren()) {
            collect(child, out);
        }
    }

    private ClientAssociation associate(int port) throws Exception {
        return new ClientSap()
                .associate(
                        InetAddress.getByName("127.0.0.1"),
                        port,
                        null,
                        new NoOpClientEventListener());
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }
}
