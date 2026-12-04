package de.felixhertweck.otproxy.integration;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.beanit.iec61850bean.BasicDataAttribute;
import com.beanit.iec61850bean.ClientAssociation;
import com.beanit.iec61850bean.ClientSap;
import com.beanit.iec61850bean.DataSet;
import com.beanit.iec61850bean.Fc;
import com.beanit.iec61850bean.FcModelNode;
import com.beanit.iec61850bean.LogicalDevice;
import com.beanit.iec61850bean.ModelNode;
import com.beanit.iec61850bean.SclParser;
import com.beanit.iec61850bean.ServerEventListener;
import com.beanit.iec61850bean.ServerModel;
import com.beanit.iec61850bean.ServerSap;
import com.beanit.iec61850bean.ServiceError;
import de.felixhertweck.otproxy.Main;
import de.felixhertweck.otproxy.config.ConfigLoader;
import de.felixhertweck.otproxy.config.ProxyConfig;
import de.felixhertweck.otproxy.protocol.iec61850.NoOpClientEventListener;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsPassthroughProxy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Phase 3 end to end: configuration (YAML, as the container loads it) to {@link
 * Main#createIec61850Proxy}, in front of a fake IED. Read and service policy are observed with an
 * {@code iec61850bean} client.
 */
class MmsReadPolicyIntegrationTest {

    private static final String LD = "RelayIEDPROT";
    private static final String XCBR_ST = LD + "/XCBR1.Pos.stVal";
    private static final String MMXU_TOTW_F = LD + "/MMXU1.TotW.mag.f";
    private static final String XCBR_CTLMODEL = LD + "/XCBR1.Pos.ctlModel";

    private ServerSap fakeIed;
    private int iedPort;
    private MmsPassthroughProxy proxy;
    private int proxyPort;

    private void start(String rulesYaml) throws Exception {
        String icdPath = Path.of(getClass().getResource("/test-relay-sbo.icd").toURI()).toString();
        ServerModel iedModel = SclParser.parse(icdPath).get(0);
        iedPort = findFreePort();
        fakeIed = new ServerSap(iedPort, 0, null, iedModel, null);
        fakeIed.startListening(
                new ServerEventListener() {
                    @Override
                    public List<ServiceError> write(List<BasicDataAttribute> bdas) {
                        return null;
                    }

                    @Override
                    public void serverStoppedListening(ServerSap serverSap) {}
                });

        proxyPort = findFreePort();
        String yaml =
                """
                protocol: iec61850
                proxy:
                  listen:
                    host: 0.0.0.0
                    port: %d
                  upstream:
                    host: 127.0.0.1
                    port: %d
                    tsel_local: "0000"
                    tsel_remote: "0001"
                    psel_remote: "00000001"
                    ssel_remote: "0001"
                    ap_title_called: "1.1.999.1.1"
                    ae_qualifier_called: 12
                """
                                .formatted(proxyPort, iedPort)
                        + rulesYaml;
        ProxyConfig config =
                ConfigLoader.load(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
        proxy = Main.createIec61850Proxy(config, Main.createPipeline(config));
        proxy.start();
    }

    @AfterEach
    void tearDown() {
        if (proxy != null) proxy.stop();
        if (fakeIed != null) fakeIed.stop();
    }

    private static final String HIDING_RULES =
            """
            rules:
              default_action:
                read: DENY
                write: DENY
              objects:
                - reference: "RelayIEDPROT/XCBR1.Pos"
                  allow_read: true
                  allow_write: false
            """;

    @Test
    void hiddenLogicalNodeIsAbsentFromRetrievedModelAndVisibleValuesStillWork() throws Exception {
        start(HIDING_RULES);
        ClientAssociation association = associate(proxyPort);
        try {
            ServerModel model = association.retrieveModel();
            assertThat(lnNames(model)).containsExactlyInAnyOrder("LLN0", "LPHD1", "XCBR1");

            association.getAllDataValues();
            assertThat(model.findModelNode(XCBR_ST, Fc.ST)).isNotNull();
        } finally {
            association.close();
        }
    }

    @Test
    void everythingIsVisibleWhenDefaultReadIsAllow() throws Exception {
        start(
                """
                rules:
                  default_action:
                    read: ALLOW
                    write: DENY
                """);
        ClientAssociation association = associate(proxyPort);
        try {
            assertThat(lnNames(association.retrieveModel()))
                    .containsExactlyInAnyOrder("LLN0", "LPHD1", "MMXU1", "XCBR1", "CSWI1");
            association.getAllDataValues();
        } finally {
            association.close();
        }
    }

    @Test
    void directReadOfHiddenLogicalNodeIsDeniedAsNonExistent() throws Exception {
        start(HIDING_RULES);
        // A client that knows the real model (here: fetched directly from the IED).
        ServerModel fullModel;
        ClientAssociation direct = associate(iedPort);
        try {
            fullModel = direct.retrieveModel();
        } finally {
            direct.close();
        }
        ClientAssociation association = associate(proxyPort);
        try {
            association.setServerModel(fullModel);
            FcModelNode hidden =
                    (FcModelNode)
                            fullModel.findModelNode(MMXU_TOTW_F.replace(".mag.f", ".mag"), Fc.MX);
            assertThat(hidden).isNotNull();
            assertThatThrownBy(() -> association.getDataValues(hidden))
                    .isInstanceOfSatisfying(
                            ServiceError.class,
                            e ->
                                    assertThat(e.getErrorCode())
                                            .isEqualTo(ServiceError.INSTANCE_NOT_AVAILABLE));

            // a visible read on the same association still works
            FcModelNode visible = (FcModelNode) fullModel.findModelNode(LD + "/XCBR1.Pos", Fc.ST);
            association.getDataValues(visible);
        } finally {
            association.close();
        }
    }

    @Test
    void readableFcsRestrictReadsToTheListedFunctionalConstraints() throws Exception {
        start(
                """
                rules:
                  default_action:
                    read: ALLOW
                    write: DENY
                  iec61850_services:
                    readable_fcs: [ST, MX]
                """);
        ServerModel fullModel;
        ClientAssociation direct = associate(iedPort);
        try {
            fullModel = direct.retrieveModel();
        } finally {
            direct.close();
        }
        ClientAssociation association = associate(proxyPort);
        try {
            association.setServerModel(fullModel);
            association.getDataValues(
                    (FcModelNode) fullModel.findModelNode(LD + "/XCBR1.Pos", Fc.ST));
            FcModelNode cf = (FcModelNode) fullModel.findModelNode(LD + "/XCBR1.Pos", Fc.CF);
            assertThat(cf).isNotNull();
            assertThatThrownBy(() -> association.getDataValues(cf))
                    .isInstanceOfSatisfying(
                            ServiceError.class,
                            e ->
                                    assertThat(e.getErrorCode())
                                            .isEqualTo(ServiceError.INSTANCE_NOT_AVAILABLE));
        } finally {
            association.close();
        }
        assertThat(XCBR_CTLMODEL).isNotEmpty();
    }

    @Test
    void readRateLimitDeniesTheReadsOverTheBudget() throws Exception {
        start(
                """
                rules:
                  default_action:
                    read: ALLOW
                    write: DENY
                  objects:
                    - reference: "RelayIEDPROT/XCBR1.Pos"
                      allow_read: true
                      read:
                        max_requests: 2
                        per_millis: 60000
                """);
        ServerModel fullModel;
        ClientAssociation direct = associate(iedPort);
        try {
            fullModel = direct.retrieveModel();
        } finally {
            direct.close();
        }
        ClientAssociation association = associate(proxyPort);
        try {
            association.setServerModel(fullModel);
            FcModelNode pos = (FcModelNode) fullModel.findModelNode(LD + "/XCBR1.Pos", Fc.ST);
            association.getDataValues(pos);
            association.getDataValues(pos);
            assertThatThrownBy(() -> association.getDataValues(pos))
                    .isInstanceOfSatisfying(
                            ServiceError.class,
                            e ->
                                    assertThat(e.getErrorCode())
                                            .isEqualTo(ServiceError.ACCESS_VIOLATION));
        } finally {
            association.close();
        }
    }

    @Test
    void dynamicDataSetsAreDeniedByDefaultAndWorkWhenEnabled() throws Exception {
        String denyRead = "rules:\n  default_action: ALLOW\n";
        start(denyRead);
        assertThat(tryCreateAndDeleteDataSet()).isNotNull();
        tearDown();

        start(denyRead + "  iec61850_services:\n    allow_dynamic_datasets: true\n");
        assertThat(tryCreateAndDeleteDataSet()).isNull();
    }

    /** Returns the ServiceError of the first denied step, or null if both steps worked. */
    private ServiceError tryCreateAndDeleteDataSet() throws Exception {
        ServerModel fullModel;
        ClientAssociation direct = associate(iedPort);
        try {
            fullModel = direct.retrieveModel();
        } finally {
            direct.close();
        }
        ClientAssociation association = associate(proxyPort);
        try {
            association.setServerModel(fullModel);
            FcModelNode member = (FcModelNode) fullModel.findModelNode(LD + "/XCBR1.Pos", Fc.ST);
            DataSet dataSet = new DataSet(LD + "/LLN0.ProxyTestDs", List.of(member));
            try {
                association.createDataSet(dataSet);
                association.deleteDataSet(dataSet);
                return null;
            } catch (ServiceError e) {
                return e;
            }
        } finally {
            association.close();
        }
    }

    @Test
    void fileServicesAreDeniedByDefault() throws Exception {
        start("rules:\n  default_action: ALLOW\n");
        ClientAssociation association = associate(proxyPort);
        try {
            assertThatThrownBy(() -> association.getFileDirectory("/"))
                    .isInstanceOfSatisfying(
                            ServiceError.class,
                            e ->
                                    assertThat(e.getErrorCode())
                                            .isEqualTo(ServiceError.ACCESS_VIOLATION));
        } finally {
            association.close();
        }
    }

    @Test
    void fileServicesReachTheIedWhenEnabled() throws Exception {
        start("rules:\n  default_action: ALLOW\n  iec61850_services:\n    allow_files: true\n");
        ClientAssociation association = associate(proxyPort);
        try {
            // The fake IED has no file system; what matters is that the answer is not the
            // proxy's "object-access-denied".
            try {
                association.getFileDirectory("/");
            } catch (ServiceError e) {
                assertThat(e.getErrorCode()).isNotEqualTo(ServiceError.ACCESS_VIOLATION);
            }
        } finally {
            association.close();
        }
    }

    // --- Helpers ---

    private static List<String> lnNames(ServerModel model) {
        LogicalDevice ld = (LogicalDevice) model.getChildren().iterator().next();
        return ld.getChildren().stream().map(ModelNode::getName).toList();
    }

    private static ClientAssociation associate(int port) throws Exception {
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
