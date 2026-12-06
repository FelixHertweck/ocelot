package de.felixhertweck.otproxy.integration;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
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
import de.felixhertweck.otproxy.protocol.iec61850.mms.UpstreamAcseParameters;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The MMS pass-through proxy relays ACSE associations and MMS PDUs between an {@code iec61850bean}
 * client and a fake IED ({@code iec61850bean} ServerSap) without inspecting them, and bounds the
 * connections it accepts.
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
        assertThatThrownBy(() -> associate(proxyPort)).isInstanceOf(IOException.class);
        assertThat(proxy.sessionCount()).isZero();
    }

    @Test
    void sessionsOverTheCapAreRefusedBeforeAnUpstreamAssociationIsOpened() throws Exception {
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
                            1);
            capped.start();
            try {
                ClientAssociation first = associate(port);
                first.retrieveModel();
                assertThat(relay.connections()).isEqualTo(1);

                assertThatThrownBy(() -> associate(port)).isInstanceOf(IOException.class);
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

    @Test
    void silentTransportConnectionIsClosedAfterTheTimeoutAndLegitimateClientsStillConnect()
            throws Exception {
        // As in the review reproducer: a client completes COTP CR/CC and never sends the AARQ.
        TConnection stalled =
                new ClientTSap().connectTo(InetAddress.getLoopbackAddress(), proxyPort);
        try {
            // A legitimate client gets through while the silent one is still connected.
            ClientAssociation association = associate(proxyPort);
            association.retrieveModel();
            assertThat(proxy.sessionCount()).isEqualTo(1);
            association.close();

            // After the timeout josistack closes the silent connection.
            long timeout = MmsPassthroughProxy.HANDSHAKE_TIMEOUT_MS + 5000L;
            stalled.setMessageTimeout((int) timeout);
            // closed by the proxy, not our own read timeout expiring
            assertThatThrownBy(() -> stalled.receive(java.nio.ByteBuffer.allocate(1024)))
                    .isInstanceOf(IOException.class)
                    .isNotInstanceOf(java.net.SocketTimeoutException.class);
            assertThat(proxy.sessionCount()).isZero();
        } finally {
            stalled.close();
        }
    }

    @Test
    void plainTcpConnectionWithoutCotpRequestIsClosedAfterTheTimeout() throws Exception {
        try (Socket silent = new Socket(InetAddress.getLoopbackAddress(), proxyPort)) {
            silent.setSoTimeout(MmsPassthroughProxy.HANDSHAKE_TIMEOUT_MS + 5000);
            long start = System.nanoTime();
            // -1 (EOF) or a reset: the proxy closed it; a SocketTimeoutException would fail here
            try {
                assertThat(silent.getInputStream().read()).isEqualTo(-1);
            } catch (java.net.SocketException reset) {
                // connection reset by the proxy also counts as closed
            }
            assertThat((System.nanoTime() - start) / 1_000_000)
                    .isLessThan(MmsPassthroughProxy.HANDSHAKE_TIMEOUT_MS + 5000L);
        }
    }

    // --- Helpers ---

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
