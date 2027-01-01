package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

import com.beanit.iec61850bean.internal.mms.asn1.Data;
import com.beanit.iec61850bean.internal.mms.asn1.VariableDefs;
import de.felixhertweck.otproxy.Main;
import de.felixhertweck.otproxy.config.ConfigLoader;
import de.felixhertweck.otproxy.config.DirectionalActionConfig;
import de.felixhertweck.otproxy.config.Iec61850PointRuleConfig;
import de.felixhertweck.otproxy.config.Iec61850ServicesConfig;
import de.felixhertweck.otproxy.config.ProxyConfig;
import de.felixhertweck.otproxy.config.RateLimitConfig;
import de.felixhertweck.otproxy.config.RulesConfig;
import de.felixhertweck.otproxy.core.pipeline.RequestPipeline;
import de.felixhertweck.otproxy.core.rules.RuleEngine;
import org.junit.jupiter.api.Test;

/** {@code proxy.upstream.force_test_flag}: the Test flag of forwarded control commands is set. */
class MmsForceTestFlagTest {

    private static final String POS = "XCBR1$CO$Pos";

    private final List<byte[]> upstream = new ArrayList<>();
    private final List<byte[]> downstream = new ArrayList<>();

    @Test
    void setsOnlyTheTestFlag() throws IOException {
        for (String attribute : List.of("Oper", "SBOw")) {
            for (boolean operTm : List.of(true, false)) {
                for (boolean ctlVal : List.of(true, false)) {
                    upstream.clear();
                    send(
                            inspector(true, true, null),
                            write(attribute, command(ctlVal, operTm, false, true)));
                    assertThat(upstream)
                            .containsExactly(write(attribute, command(ctlVal, operTm, true, true)));
                }
            }
        }
        assertThat(downstream).isEmpty();
    }

    @Test
    void setsTheTestFlagOfCancelWhichHasNoCheck() throws IOException {
        send(inspector(true, true, null), write("Cancel", command(false, false, false, false)));
        assertThat(upstream).containsExactly(write("Cancel", command(false, false, true, false)));
    }

    @Test
    void offForwardsTheCommandUnchanged() throws IOException {
        byte[] pdu = write("Oper", command(false, false, false, true));
        send(inspector(false, true, null), pdu);
        assertThat(upstream).containsExactly(pdu);
    }

    @Test
    void namesAreMatchedCaseInsensitively() throws IOException {
        for (String item : List.of("XCBR1$co$Pos$Oper", "XCBR1$CO$Pos$oper")) {
            upstream.clear();
            send(
                    inspector(true, true, null),
                    MmsTestPdus.write(7, item, command(false, false, false, true)));
            assertThat(upstream)
                    .containsExactly(MmsTestPdus.write(7, item, command(false, false, true, true)));
        }
    }

    @Test
    void yamlKeyReachesTheInspector() throws IOException {
        for (boolean force : List.of(true, false)) {
            upstream.clear();
            String yaml =
                    """
                    protocol: iec61850
                    proxy:
                      upstream:
                        host: 127.0.0.1
                        port: 102
                        force_test_flag: %s
                    rules:
                      default_action: ALLOW
                    """
                            .formatted(force);
            ProxyConfig config =
                    ConfigLoader.load(
                            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
            send(
                    Main.createInspector(config, Main.createPipeline(config)),
                    write("Oper", command(false, false, false, true)));
            assertThat(upstream).containsExactly(write("Oper", command(false, false, force, true)));
        }
    }

    @Test
    void rulesStillApply() throws IOException {
        send(inspector(true, false, null), write("Oper", command(false, false, false, true)));
        assertThat(upstream).isEmpty();
        assertThat(downstream).hasSize(1);
    }

    @Test
    void commandWithoutTestMemberIsDeniedAndCostsNoRateLimit() throws IOException {
        RateLimitConfig once = new RateLimitConfig();
        once.setMaxRequests(1);
        once.setPerMillis(60_000);
        MmsRequestInspector inspector = inspector(true, true, once);

        // ctlVal is a BOOLEAN too, but must never be taken for the Test flag.
        send(inspector, write("Oper", structure(MmsTestPdus.bool(false))));
        send(inspector, write("Oper", structure(MmsTestPdus.bool(false), check())));
        send(inspector, write("Oper", MmsTestPdus.bool(false)));
        assertThat(upstream).isEmpty();
        assertThat(downstream).hasSize(3);

        send(inspector, write("Oper", command(false, false, false, true)));
        assertThat(upstream).hasSize(1);
    }

    @Test
    void otherItemsOfTheSameWriteAreUnchanged() throws IOException {
        VariableDefs.SEQUENCE[] items = {
            MmsTestPdus.var("LLN0$RP$urcb01$RptEna"), MmsTestPdus.var(POS + "$Oper")
        };
        send(
                inspector(true, true, null),
                MmsTestPdus.write(
                        7, items, MmsTestPdus.bool(false), command(false, false, false, true)));
        assertThat(upstream)
                .containsExactly(
                        MmsTestPdus.write(
                                7,
                                items,
                                MmsTestPdus.bool(false),
                                command(false, false, true, true)));
    }

    private void send(MmsRequestInspector inspector, byte[] pdu) throws IOException {
        inspector.onDownstreamPdu(pdu, upstream::add, downstream::add);
    }

    private static byte[] write(String attribute, Data data) {
        return MmsTestPdus.write(7, POS + "$" + attribute, data);
    }

    /** ctlVal, [operTm], origin, ctlNum, T, Test, [Check]. */
    private static Data command(boolean ctlVal, boolean operTm, boolean test, boolean check) {
        List<Data> members = new ArrayList<>();
        members.add(MmsTestPdus.bool(ctlVal));
        if (operTm) {
            members.add(MmsTestPdus.integer(0));
        }
        members.add(structure(MmsTestPdus.integer(3), MmsTestPdus.visibleString("scada")));
        members.add(MmsTestPdus.unsigned(1));
        members.add(MmsTestPdus.integer(0));
        members.add(MmsTestPdus.bool(test));
        if (check) {
            members.add(check());
        }
        return structure(members.toArray(Data[]::new));
    }

    private static Data check() {
        return MmsTestPdus.bitString("00");
    }

    private static Data structure(Data... members) {
        Data.Structure structure = new Data.Structure();
        structure.getData().addAll(List.of(members));
        Data data = new Data();
        data.setStructure(structure);
        return data;
    }

    private static MmsRequestInspector inspector(
            boolean forceTestFlag, boolean allowWrite, RateLimitConfig write) {
        Iec61850PointRuleConfig object = new Iec61850PointRuleConfig();
        object.setReference(MmsTestPdus.LD + "/XCBR1.Pos");
        object.setAllowWrite(allowWrite);
        object.setWrite(write);
        DirectionalActionConfig deny = new DirectionalActionConfig();
        deny.setRead("DENY");
        deny.setWrite("DENY");
        Iec61850ServicesConfig services = new Iec61850ServicesConfig();
        services.setAllowReports(true);
        RulesConfig rules = new RulesConfig();
        rules.setDefaultAction(deny);
        rules.setObjects(List.of(object));
        rules.setIec61850Services(services);
        ProxyConfig config = new ProxyConfig();
        config.setProtocol("iec61850");
        config.setRules(rules);
        return new MmsRequestInspector(
                new RequestPipeline(new RuleEngine(config), List.of()), rules, forceTestFlag);
    }
}
