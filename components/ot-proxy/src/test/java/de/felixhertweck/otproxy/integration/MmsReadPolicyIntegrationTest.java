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
 * End to end: configuration (YAML, as the container loads it) to {@link Main#createIec61850Proxy},
 * in front of a fake IED. Read and service policy are observed with an {@code iec61850bean} client.
 * Only requests are checked; what the IED answers is never changed.
 */
class MmsReadPolicyIntegrationTest {

    private static final String LD = "RelayIEDPROT";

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
    void structureIsForwardedUnchangedAndOnlyReadsOfNonReadableLogicalNodesAreDenied()
            throws Exception {
        start(HIDING_RULES);
        ClientAssociation association = associate(proxyPort);
        try {
            // GetNameList, GetVariableAccessAttributes and data set attributes: unchanged
            ServerModel model = association.retrieveModel();
            assertThat(lnNames(model))
                    .containsExactlyInAnyOrder("LLN0", "LPHD1", "MMXU1", "XCBR1", "CSWI1");

            // allow_read names XCBR1: readable
            association.getDataValues((FcModelNode) model.findModelNode(LD + "/XCBR1.Pos", Fc.ST));
            // MMXU1 is not named: the read is denied locally
            FcModelNode notReadable =
                    (FcModelNode) model.findModelNode(LD + "/MMXU1.TotW.mag", Fc.MX);
            assertThat(notReadable).isNotNull();
            assertThatThrownBy(() -> association.getDataValues(notReadable))
                    .isInstanceOfSatisfying(
                            ServiceError.class,
                            e ->
                                    assertThat(e.getErrorCode())
                                            .isEqualTo(ServiceError.INSTANCE_NOT_AVAILABLE));
        } finally {
            association.close();
        }
    }

    @Test
    void everythingIsReadableWhenDefaultReadIsAllow() throws Exception {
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
    void dataSetReadIsAllowedWhenDefaultReadIsAllowAndDeniedWhenItIsDeny() throws Exception {
        String allow = "rules:\n  default_action:\n    read: ALLOW\n    write: DENY\n";
        start("/test-relay-rcb.icd", allow);
        assertThat(readEventsDataSet()).isTrue();
        tearDown();

        start("/test-relay-rcb.icd", REPORT_RULES.formatted(false));
        assertThat(readEventsDataSet()).isFalse();
    }

    /** Reads {@code LLN0.Events} by name; true if every member value was returned. */
    private boolean readEventsDataSet() throws Exception {
        ClientAssociation association = associate(proxyPort);
        try {
            ServerModel model = association.retrieveModel();
            DataSet events = model.getDataSet(LD + "/LLN0.Events");
            assertThat(events).isNotNull();
            try {
                return association.getDataSetValues(events).stream().allMatch(e -> e == null);
            } catch (Exception e) {
                return false;
            }
        } finally {
            association.close();
        }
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
    void definingADataSetWithAControlMemberIsDenied() throws Exception {
        start(
                "rules:\n"
                        + "  default_action: ALLOW\n"
                        + "  iec61850_services:\n"
                        + "    allow_dynamic_datasets: true\n");
        ServerModel fullModel = directModel();
        ClientAssociation association = associate(proxyPort);
        try {
            association.setServerModel(fullModel);
            FcModelNode control = (FcModelNode) fullModel.findModelNode(LD + "/CSWI1.Pos", Fc.CO);
            DataSet dataSet = new DataSet(LD + "/LLN0.ControlDs", List.of(control));
            assertThatThrownBy(() -> association.createDataSet(dataSet))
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

    private static final String CONTROL_RULES =
            """
            rules:
              default_action:
                read: DENY
                write: DENY
              objects:
                - reference: "RelayIEDPROT/XCBR1.Pos"
                  allow_read: true
                - reference: "RelayIEDPROT/CSWI1.Pos"
                  allow_read: %s
                  allow_write: true
            """;

    @Test
    void controlObjectWithAllowReadCanBeSetUpSelectedAndOperated() throws Exception {
        start(CONTROL_RULES.formatted(true));
        ServerModel fullModel = directModel();
        String cswiPos = LD + "/CSWI1.Pos";
        ClientAssociation association = associate(proxyPort);
        try {
            association.setServerModel(fullModel);

            // What libiec61850's ControlObjectClient_create asks first: ctlModel and the type of
            // LN$CO$DO.
            BdaInt8 ctlModel = (BdaInt8) fullModel.findModelNode(cswiPos + ".ctlModel", Fc.CF);
            association.getDataValues(ctlModel);
            assertThat(ctlModel.getValue()).isEqualTo((byte) 2); // sbo-with-normal-security
            assertThat(typeOf(association, "CSWI1$CO$Pos").getGetVariableAccessAttributes())
                    .isNotNull();

            selectAndOperate(association, fullModel, cswiPos);
            assertThat(iedWrites).containsExactly(cswiPos + ".Oper.ctlVal=true");
        } finally {
            association.close();
        }
    }

    @Test
    void writeOnlyControlObjectCanBeSelectedAndOperatedButItsCtlModelIsNotReadable()
            throws Exception {
        start(CONTROL_RULES.formatted(false));
        ServerModel fullModel = directModel();
        String cswiPos = LD + "/CSWI1.Pos";
        ClientAssociation association = associate(proxyPort);
        try {
            association.setServerModel(fullModel);

            // Reads are judged by allow_read, so ctlModel needs allow_read: true ...
            BdaInt8 ctlModel = (BdaInt8) fullModel.findModelNode(cswiPos + ".ctlModel", Fc.CF);
            assertThatThrownBy(() -> association.getDataValues(ctlModel))
                    .isInstanceOfSatisfying(
                            ServiceError.class,
                            e ->
                                    assertThat(e.getErrorCode())
                                            .isEqualTo(ServiceError.INSTANCE_NOT_AVAILABLE));
            // ... GetVariableAccessAttributes is forwarded and does not select on the IED ...
            assertThat(typeOf(association, "CSWI1$CO$Pos").getGetVariableAccessAttributes())
                    .isNotNull();
            ClientAssociation other = associate(iedPort);
            try {
                ServerModel otherModel = other.retrieveModel();
                assertThat(other.select((FcModelNode) otherModel.findModelNode(cswiPos, Fc.CO)))
                        .isTrue();
            } finally {
                other.close();
            }

            // ... and Select / Operate follow allow_write alone.
            selectAndOperate(association, fullModel, cswiPos);
            assertThat(iedWrites).containsExactly(cswiPos + ".Oper.ctlVal=true");
        } finally {
            association.close();
        }
    }

    /** Select (retried until another client's selection is released) and Operate with true. */
    private static void selectAndOperate(
            ClientAssociation association, ServerModel model, String reference) throws Exception {
        FcModelNode pos = (FcModelNode) model.findModelNode(reference, Fc.CO);
        long deadline = System.nanoTime() + 5_000_000_000L;
        boolean selected = association.select(pos);
        while (!selected && System.nanoTime() < deadline) {
            Thread.sleep(50);
            selected = association.select(pos);
        }
        assertThat(selected).isTrue();
        ((BdaBoolean) model.findModelNode(reference + ".Oper.ctlVal", Fc.CO)).setValue(true);
        association.operate(pos);
    }

    private static final String REPORT_RULES =
            """
            rules:
              default_action:
                read: DENY
                write: DENY
              iec61850_services:
                allow_reports: %s
              objects:
                - reference: "RelayIEDPROT/XCBR1.Pos"
                  allow_read: true
            """;

    @Test
    void reportControlWritesAreDeniedByDefaultAndPassWhenAllowed() throws Exception {
        start("/test-relay-rcb.icd", REPORT_RULES.formatted(false));
        assertThat(configureReport()).isNotNull();
        tearDown();

        start("/test-relay-rcb.icd", REPORT_RULES.formatted(true));
        assertThat(configureReport()).isNull();
    }

    /** Writes DatSet and enables the URCB; returns the ServiceError of a denied step, or null. */
    private ServiceError configureReport() throws Exception {
        ClientAssociation association = associate(proxyPort);
        try {
            ServerModel model = association.retrieveModel();
            Urcb urcb = model.getUrcb(LD + "/LLN0.urcbA");
            assertThat(urcb).isNotNull();
            association.getRcbValues(urcb);
            try {
                association.setDataValues(urcb.getDatSet());
                association.enableReporting(urcb);
                association.disableReporting(urcb);
                return null;
            } catch (ServiceError e) {
                return e;
            }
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
