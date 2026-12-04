package de.felixhertweck.otproxy.integration;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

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
import de.felixhertweck.otproxy.protocol.iec61850.NoOpClientEventListener;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsPassthroughProxy;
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

    // --- Helpers ---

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
