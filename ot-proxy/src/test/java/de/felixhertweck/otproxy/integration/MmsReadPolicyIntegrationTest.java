package de.felixhertweck.otproxy.integration;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.beanit.iec61850bean.BasicDataAttribute;
import com.beanit.iec61850bean.BdaBoolean;
import com.beanit.iec61850bean.BdaInt8;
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
import com.beanit.iec61850bean.Urcb;
import com.beanit.iec61850bean.internal.mms.asn1.ConfirmedServiceRequest;
import com.beanit.iec61850bean.internal.mms.asn1.ConfirmedServiceResponse;
import com.beanit.iec61850bean.internal.mms.asn1.GetVariableAccessAttributesRequest;
import com.beanit.iec61850bean.internal.mms.asn1.Identifier;
import com.beanit.iec61850bean.internal.mms.asn1.ObjectName;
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

    /** Every attribute write the IED received, as {@code reference=value}. */
    private final List<String> iedWrites = new CopyOnWriteArrayList<>();

    private void start(String rulesYaml) throws Exception {
        start("/test-relay-sbo.icd", rulesYaml);
    }

    private void start(String icd, String rulesYaml) throws Exception {
        String icdPath = Path.of(getClass().getResource(icd).toURI()).toString();
        ServerModel iedModel = SclParser.parse(icdPath).get(0);
        iedPort = findFreePort();
        fakeIed = new ServerSap(iedPort, 0, null, iedModel, null);
        fakeIed.startListening(
                new ServerEventListener() {
                    @Override
                    public List<ServiceError> write(List<BasicDataAttribute> bdas) {
                        for (BasicDataAttribute bda : bdas) {
                            String value =
                                    bda instanceof BdaBoolean b
                                            ? Boolean.toString(b.getValue())
                                            : "?";
                            iedWrites.add(bda.getReference() + "=" + value);
                        }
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

    private static final String WRITE_ONLY_RULES =
            """
            rules:
              default_action:
                read: DENY
                write: DENY
              iec61850_services:
                readable_fcs: [ST, MX]
              objects:
                - reference: "RelayIEDPROT/XCBR1.Pos"
                  allow_read: true
                - reference: "RelayIEDPROT/CSWI1.Pos"
                  allow_read: false
                  allow_write: true
            """;

    @Test
    void writeOnlyControlObjectCanBeSetUpSelectedAndOperatedWhileItsLnStaysHidden()
            throws Exception {
        start(WRITE_ONLY_RULES);
        ServerModel fullModel = directModel();
        String cswiPos = LD + "/CSWI1.Pos";
        ClientAssociation association = associate(proxyPort);
        try {
            assertThat(lnNames(association.retrieveModel())).doesNotContain("CSWI1");
            association.setServerModel(fullModel);

            // What libiec61850's ControlObjectClient_create asks first: ctlModel (FC CF, not
            // readable here) and the type of LN$CO$DO.
            BdaInt8 ctlModel = (BdaInt8) fullModel.findModelNode(cswiPos + ".ctlModel", Fc.CF);
            association.getDataValues(ctlModel);
            assertThat(ctlModel.getValue()).isEqualTo((byte) 2); // sbo-with-normal-security
            ConfirmedServiceResponse type = typeOf(association, "CSWI1$CO$Pos");
            assertThat(type.getGetVariableAccessAttributes().getTypeDescription()).isNotNull();

            // The type lookup did not select on the IED: another client can still select.
            ClientAssociation other = associate(iedPort);
            try {
                ServerModel otherModel = other.retrieveModel();
                assertThat(other.select((FcModelNode) otherModel.findModelNode(cswiPos, Fc.CO)))
                        .isTrue();
            } finally {
                other.close();
            }

            // Select (once the other client's selection is released) and Operate.
            FcModelNode pos = (FcModelNode) fullModel.findModelNode(cswiPos, Fc.CO);
            long deadline = System.nanoTime() + 5_000_000_000L;
            boolean selected = association.select(pos);
            while (!selected && System.nanoTime() < deadline) {
                Thread.sleep(50);
                selected = association.select(pos);
            }
            assertThat(selected).isTrue();
            ((BdaBoolean) fullModel.findModelNode(cswiPos + ".Oper.ctlVal", Fc.CO)).setValue(true);
            association.operate(pos);
            assertThat(iedWrites).containsExactly(cswiPos + ".Oper.ctlVal=true");

            // Everything else of the hidden Logical Node stays hidden.
            assertThatThrownBy(
                            () ->
                                    association.getDataValues(
                                            (FcModelNode) fullModel.findModelNode(cswiPos, Fc.ST)))
                    .isInstanceOfSatisfying(
                            ServiceError.class,
                            e ->
                                    assertThat(e.getErrorCode())
                                            .isEqualTo(ServiceError.INSTANCE_NOT_AVAILABLE));
            assertThatThrownBy(() -> typeOf(association, "CSWI1$ST$Pos"))
                    .isInstanceOf(ServiceError.class);
        } finally {
            association.close();
        }
    }

    private static final String REPORT_RULES =
            """
            rules:
              default_action:
                read: DENY
                write: DENY
              iec61850_services:
                allow_reports: true
              objects:
                - reference: "RelayIEDPROT/XCBR1.Pos"
                  allow_read: true
            """;

    @Test
    void rcbDataSetCanBeWrittenUnchangedButNotChangedWhileReadsAreFiltered() throws Exception {
        start("/test-relay-rcb.icd", REPORT_RULES);
        ClientAssociation association = associate(proxyPort);
        try {
            ServerModel model = association.retrieveModel();
            Urcb urcb = model.getUrcb(LD + "/LLN0.urcbA");
            assertThat(urcb).isNotNull();
            association.getRcbValues(urcb);
            assertThat(urcb.getDatSet().getStringValue()).isEqualTo(LD + "/LLN0$Events");

            // unchanged (as clients configuring an RCB send it): checked with the IED, forwarded
            association.setDataValues(urcb.getDatSet());
            urcb.getDatSet().setValue(LD + "/LLN0.Events"); // IEC form of the same reference
            association.setDataValues(urcb.getDatSet());

            // another data set: denied, the IED keeps its value
            urcb.getDatSet().setValue(LD + "/LLN0$Other");
            assertThatThrownBy(() -> association.setDataValues(urcb.getDatSet()))
                    .isInstanceOf(ServiceError.class);
            association.getRcbValues(urcb);
            assertThat(urcb.getDatSet().getStringValue().replace('.', '$'))
                    .isEqualTo(LD + "/LLN0$Events");

            // the rest of the RCB configuration and enabling still work
            association.enableReporting(urcb);
            association.disableReporting(urcb);
        } finally {
            association.close();
        }
    }

    // --- Helpers ---

    /** The full model, as a client that knows the IED would have it (fetched directly). */
    private ServerModel directModel() throws Exception {
        ClientAssociation direct = associate(iedPort);
        try {
            return direct.retrieveModel();
        } finally {
            direct.close();
        }
    }

    /**
     * GetVariableAccessAttributes of {@code LD/item} (iec61850bean has no public call for a single
     * item; its internal request/response method is used).
     */
    private static ConfirmedServiceResponse typeOf(ClientAssociation association, String item)
            throws Exception {
        ObjectName.DomainSpecific ds = new ObjectName.DomainSpecific();
        ds.setDomainID(new Identifier(LD.getBytes(StandardCharsets.US_ASCII)));
        ds.setItemID(new Identifier(item.getBytes(StandardCharsets.US_ASCII)));
        ObjectName name = new ObjectName();
        name.setDomainSpecific(ds);
        GetVariableAccessAttributesRequest request = new GetVariableAccessAttributesRequest();
        request.setName(name);
        ConfirmedServiceRequest service = new ConfirmedServiceRequest();
        service.setGetVariableAccessAttributes(request);
        Method call =
                ClientAssociation.class.getDeclaredMethod(
                        "encodeWriteReadDecode", ConfirmedServiceRequest.class);
        call.setAccessible(true);
        try {
            return (ConfirmedServiceResponse) call.invoke(association, service);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof Exception cause) {
                throw cause;
            }
            throw e;
        }
    }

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
