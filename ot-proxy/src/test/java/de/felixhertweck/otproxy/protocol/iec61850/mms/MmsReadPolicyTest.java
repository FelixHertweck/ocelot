package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

import de.felixhertweck.otproxy.config.DirectionalActionConfig;
import de.felixhertweck.otproxy.config.Iec61850PointRuleConfig;
import de.felixhertweck.otproxy.config.RulesConfig;
import org.junit.jupiter.api.Test;

/** Which Logical Nodes a client may read (request side only). */
class MmsReadPolicyTest {

    private static final String LD = "RelayIEDPROT";

    private static RulesConfig rules(String read, String... allowReadReferences) {
        DirectionalActionConfig action = new DirectionalActionConfig();
        action.setRead(read);
        action.setWrite("DENY");
        RulesConfig rules = new RulesConfig();
        rules.setDefaultAction(action);
        rules.setObjects(
                java.util.Arrays.stream(allowReadReferences)
                        .map(
                                ref -> {
                                    Iec61850PointRuleConfig c = new Iec61850PointRuleConfig();
                                    c.setReference(ref);
                                    c.setAllowRead(true);
                                    return c;
                                })
                        .toList());
        return rules;
    }

    @Test
    void denyByDefaultReadsOnlyAllowReadLogicalNodesPlusSystemNodes() {
        MmsReadPolicy p = MmsReadPolicy.from(rules("DENY", LD + "/XCBR1.Pos"));
        assertThat(p.defaultAllows()).isFalse();
        assertThat(p.isLnReadable(LD, "XCBR1")).isTrue();
        assertThat(p.isLnReadable(LD, "LLN0")).isTrue();
        assertThat(p.isLnReadable(LD, "LPHD1")).isTrue();
        assertThat(p.isLnReadable(LD, "MMXU1")).isFalse();
        assertThat(p.isLnReadable("OtherLD", "XCBR1")).isFalse();
    }

    @Test
    void allowReadOnOneDataObjectGrantsTheWholeLogicalNode() {
        MmsReadPolicy p = MmsReadPolicy.from(rules("DENY", LD + "/MMXU1.TotW"));
        assertThat(p.isLnReadable(LD, "MMXU1")).isTrue();
    }

    @Test
    void allowByDefaultReadsEverything() {
        MmsReadPolicy p = MmsReadPolicy.from(rules("ALLOW"));
        assertThat(p.defaultAllows()).isTrue();
        assertThat(p.isLnReadable(LD, "MMXU1")).isTrue();
        assertThat(MmsReadPolicy.permissive().defaultAllows()).isTrue();
    }

    @Test
    void allowReadFalseRulesDoNotGrantReads() {
        RulesConfig r = rules("DENY");
        Iec61850PointRuleConfig c = new Iec61850PointRuleConfig();
        c.setReference(LD + "/XCBR1.Pos");
        c.setAllowRead(false);
        r.setObjects(List.of(c));
        assertThat(MmsReadPolicy.from(r).isLnReadable(LD, "XCBR1")).isFalse();
    }

    @Test
    void namesAreMatchedCaseInsensitively() {
        MmsReadPolicy p = MmsReadPolicy.from(rules("DENY", LD + "/XCBR1.Pos"));
        assertThat(p.isLnReadable(LD, "xcbr1")).isTrue();
        assertThat(p.isLnReadable(LD.toLowerCase(), "XCBR1")).isTrue();
    }

    @Test
    void onlyExactSystemLogicalNodesAreAlwaysReadable() {
        MmsReadPolicy p = MmsReadPolicy.from(rules("DENY"));
        for (String ln : new String[] {"LLN0", "lln0", "LPHD", "LPHD1", "lphd12"}) {
            assertThat(p.isLnReadable(LD, ln)).as(ln).isTrue();
        }
        for (String ln :
                new String[] {"LLN0MMXU1", "LLN01", "XLLN0", "LPHD1MMXU1", "LPHDX", "MYLPHD1"}) {
            assertThat(p.isLnReadable(LD, ln)).as(ln).isFalse();
        }
    }
}
