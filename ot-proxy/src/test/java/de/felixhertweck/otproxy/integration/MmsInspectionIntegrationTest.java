package de.felixhertweck.otproxy.integration;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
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
import com.beanit.iec61850bean.Fc;
import com.beanit.iec61850bean.FcModelNode;
import com.beanit.iec61850bean.SclParser;
import com.beanit.iec61850bean.ServerEventListener;
import com.beanit.iec61850bean.ServerModel;
import com.beanit.iec61850bean.ServerSap;
import com.beanit.iec61850bean.ServiceError;
import de.felixhertweck.otproxy.config.DirectionalActionConfig;
import de.felixhertweck.otproxy.config.Iec61850PointRuleConfig;
import de.felixhertweck.otproxy.config.ProxyConfig;
import de.felixhertweck.otproxy.config.RulesConfig;
import de.felixhertweck.otproxy.core.model.WriteRequest;
import de.felixhertweck.otproxy.core.pipeline.RequestPipeline;
import de.felixhertweck.otproxy.core.rules.RuleEngine;
import de.felixhertweck.otproxy.protocol.iec61850.NoOpClientEventListener;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsPassthroughProxy;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsRequestInspector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Phase 2: the MMS inspector enforces control policy in front of a fake IED (an {@code
 * iec61850bean} ServerSap). {@code XCBR1.Pos} is direct-operate, {@code CSWI1.Pos} is
 * sbo-with-normal-security (ctlModel 2); see {@code test-relay-sbo.icd}.
 */
class MmsInspectionIntegrationTest {

    private static final String XCBR_POS = "RelayIEDPROT/XCBR1.Pos";
    private static final String XCBR_CTLVAL = "RelayIEDPROT/XCBR1.Pos.Oper.ctlVal";
    private static final String CSWI_POS = "RelayIEDPROT/CSWI1.Pos";
    private static final String CSWI_CTLVAL = "RelayIEDPROT/CSWI1.Pos.Oper.ctlVal";
    private static final String XCBR_CTLMODEL = "RelayIEDPROT/XCBR1.Pos.ctlModel";

    /** Every attribute write the IED actually received, as {@code reference=value}. */
    private final List<String> iedWrites = new CopyOnWriteArrayList<>();

    private final List<WriteRequest> evaluated = new CopyOnWriteArrayList<>();

    private ServerSap fakeIed;
    private int iedPort;
    private MmsPassthroughProxy proxy;
    private int proxyPort;

    private void start(Iec61850PointRuleConfig... rules) throws Exception {
        String icdPath = Path.of(getClass().getResource("/test-relay-sbo.icd").toURI()).toString();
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

        DirectionalActionConfig defaultAction = new DirectionalActionConfig();
        defaultAction.setRead("ALLOW");
        defaultAction.setWrite("DENY");
        RulesConfig rulesConfig = new RulesConfig();
        rulesConfig.setDefaultAction(defaultAction);
        rulesConfig.setObjects(List.of(rules));
        ProxyConfig config = new ProxyConfig();
        config.setProtocol("iec61850");
        config.setRules(rulesConfig);
        RequestPipeline pipeline =
                new RequestPipeline(
                        new RuleEngine(config), List.of((req, result) -> evaluated.add(req)));

        proxyPort = findFreePort();
        proxy =
                new MmsPassthroughProxy(
                        null, proxyPort, "127.0.0.1", iedPort, new MmsRequestInspector(pipeline));
        proxy.start();
    }

    @AfterEach
    void tearDown() {
        if (proxy != null) proxy.stop();
        if (fakeIed != null) fakeIed.stop();
    }

    @Test
    void allowedOperateReachesIedWithRealClientIp() throws Exception {
        start(rule(XCBR_POS, true));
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
        assertThat(iedWrites).containsExactly(XCBR_CTLVAL + "=true", XCBR_CTLVAL + "=false");
        assertThat(evaluated).hasSize(2);
        assertThat(evaluated).allSatisfy(r -> assertThat(r.sourceIp()).isEqualTo("127.0.0.1"));
        assertThat(evaluated).allSatisfy(r -> assertThat(r.target()).isEqualTo(XCBR_POS));
    }

    @Test
    void deniedOperateReturnsServiceErrorAndNeverReachesIed() throws Exception {
        start(rule(XCBR_POS, false));
        ClientAssociation association = associate(proxyPort);
        try {
            ServerModel model = association.retrieveModel();
            ((BdaBoolean) model.findModelNode(XCBR_CTLVAL, Fc.CO)).setValue(true);
            FcModelNode pos = (FcModelNode) model.findModelNode(XCBR_POS, Fc.CO);
            assertThatThrownBy(() -> association.operate(pos)).isInstanceOf(ServiceError.class);
            // The association is still usable after a denial.
            association.getAllDataValues();
        } finally {
            association.close();
        }
        assertThat(iedWrites).isEmpty();
    }

    @Test
    void valueOutOfRangeOperateIsDenied() throws Exception {
        Iec61850PointRuleConfig rule = rule(XCBR_POS, true);
        de.felixhertweck.otproxy.config.ValueRangeConfig range =
                new de.felixhertweck.otproxy.config.ValueRangeConfig();
        range.setMin(0);
        range.setMax(0); // only "open" (false) may be commanded
        rule.setValueRange(range);
        start(rule);
        ClientAssociation association = associate(proxyPort);
        try {
            ServerModel model = association.retrieveModel();
            BdaBoolean ctlVal = (BdaBoolean) model.findModelNode(XCBR_CTLVAL, Fc.CO);
            FcModelNode pos = (FcModelNode) model.findModelNode(XCBR_POS, Fc.CO);
            ctlVal.setValue(true);
            assertThatThrownBy(() -> association.operate(pos)).isInstanceOf(ServiceError.class);
            ctlVal.setValue(false);
            association.operate(pos);
        } finally {
            association.close();
        }
        assertThat(iedWrites).containsExactly(XCBR_CTLVAL + "=false");
    }

    @Test
    void writeToNonControlAttributeIsDenied() throws Exception {
        start(rule(XCBR_POS, true));
        ClientAssociation association = associate(proxyPort);
        try {
            ServerModel model = association.retrieveModel();
            BdaInt8 ctlModel = (BdaInt8) model.findModelNode(XCBR_CTLMODEL, Fc.CF);
            ctlModel.setValue((byte) 0);
            assertThatThrownBy(() -> association.setDataValues(ctlModel))
                    .isInstanceOf(ServiceError.class);
        } finally {
            association.close();
        }
        assertThat(iedWrites).isEmpty();
        // The IED's own value is untouched.
        BdaInt8 real = (BdaInt8) fakeIed.getModelCopy().findModelNode(XCBR_CTLMODEL, Fc.CF);
        assertThat(real.getValue()).isEqualTo((byte) 1);
    }

    @Test
    void modelAndValuesRetrievableThroughInspector() throws Exception {
        start(rule(XCBR_POS, true), rule(CSWI_POS, true));
        ClientAssociation association = associate(proxyPort);
        try {
            ServerModel model = association.retrieveModel();
            assertThat(model.findModelNode(CSWI_POS + ".SBO", Fc.CO)).isNotNull();
            association.getAllDataValues();
        } finally {
            association.close();
        }
    }

    @Test
    void selectBeforeOperateRoundTripWithSelectionHeldByIed() throws Exception {
        start(rule(XCBR_POS, true), rule(CSWI_POS, true));
        ClientAssociation first = associate(proxyPort);
        ClientAssociation second = associate(proxyPort);
        try {
            ServerModel firstModel = first.retrieveModel();
            ServerModel secondModel = second.retrieveModel();
            FcModelNode firstPos = (FcModelNode) firstModel.findModelNode(CSWI_POS, Fc.CO);
            FcModelNode secondPos = (FcModelNode) secondModel.findModelNode(CSWI_POS, Fc.CO);

            // Without a selection the IED refuses Operate on a ctlModel-2 object.
            ((BdaBoolean) firstModel.findModelNode(CSWI_CTLVAL, Fc.CO)).setValue(true);
            assertThatThrownBy(() -> first.operate(firstPos)).isInstanceOf(ServiceError.class);
            assertThat(iedWrites).isEmpty();

            // Select through the proxy: the IED grants it to the first client.
            assertThat(first.select(firstPos)).isTrue();
            // A second client cannot select the same object; the IED decides, the proxy relays.
            assertThat(second.select(secondPos)).isFalse();
            // ...and cannot operate it either (the IED refuses; the proxy allowed the request).
            ((BdaBoolean) secondModel.findModelNode(CSWI_CTLVAL, Fc.CO)).setValue(true);
            assertThatThrownBy(() -> second.operate(secondPos)).isInstanceOf(ServiceError.class);
            assertThat(iedWrites).isEmpty();

            // The first client operates its selection.
            first.operate(firstPos);
            assertThat(iedWrites).containsExactly(CSWI_CTLVAL + "=true");
        } finally {
            first.close();
            second.close();
        }
    }

    @Test
    void deniedSelectNeverReachesIed() throws Exception {
        start(rule(XCBR_POS, true), rule(CSWI_POS, false));
        ClientAssociation viaProxy = associate(proxyPort);
        ClientAssociation direct = associate(iedPort);
        try {
            ServerModel model = viaProxy.retrieveModel();
            FcModelNode pos = (FcModelNode) model.findModelNode(CSWI_POS, Fc.CO);
            assertThatThrownBy(() -> viaProxy.select(pos)).isInstanceOf(ServiceError.class);

            // Had the IED seen the Select, this client could not obtain the selection.
            ServerModel directModel = direct.retrieveModel();
            assertThat(direct.select((FcModelNode) directModel.findModelNode(CSWI_POS, Fc.CO)))
                    .isTrue();
        } finally {
            viaProxy.close();
            direct.close();
        }
        assertThat(iedWrites).isEmpty();
    }

    // --- Helpers ---

    private static Iec61850PointRuleConfig rule(String reference, boolean allowWrite) {
        Iec61850PointRuleConfig c = new Iec61850PointRuleConfig();
        c.setReference(reference);
        c.setAllowWrite(allowWrite);
        return c;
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
