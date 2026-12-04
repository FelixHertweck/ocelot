package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

import de.felixhertweck.otproxy.config.DirectionalActionConfig;
import de.felixhertweck.otproxy.config.Iec61850PointRuleConfig;
import de.felixhertweck.otproxy.config.RulesConfig;
import org.junit.jupiter.api.Test;

/** Logical Node visibility keeps the semantics of the former {@code Iec61850ModelFilter}. */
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
    void denyByDefaultShowsOnlyAllowReadLogicalNodesPlusSystemNodes() {
        MmsReadPolicy p = MmsReadPolicy.from(rules("DENY", LD + "/XCBR1.Pos"));
        assertThat(p.isLnHidden(LD, "XCBR1")).isFalse();
        assertThat(p.isLnHidden(LD, "LLN0")).isFalse();
        assertThat(p.isLnHidden(LD, "LPHD1")).isFalse();
        assertThat(p.isLnHidden(LD, "MMXU1")).isTrue();
        assertThat(p.isLnHidden("OtherLD", "XCBR1")).isTrue();
    }

    @Test
    void allowReadOnOneDataObjectGrantsTheWholeLogicalNode() {
        MmsReadPolicy p = MmsReadPolicy.from(rules("DENY", LD + "/MMXU1.TotW"));
        assertThat(p.isHidden(LD, "MMXU1$MX$Hz")).isFalse();
    }

    @Test
    void allowByDefaultHidesNothing() {
        MmsReadPolicy p = MmsReadPolicy.from(rules("ALLOW"));
        assertThat(p.isLnHidden(LD, "MMXU1")).isFalse();
        assertThat(p.filters()).isFalse();
    }

    @Test
    void allowReadFalseRulesDoNotGrantVisibility() {
        RulesConfig r = rules("DENY");
        Iec61850PointRuleConfig c = new Iec61850PointRuleConfig();
        c.setReference(LD + "/XCBR1.Pos");
        c.setAllowRead(false);
        r.setObjects(List.of(c));
        assertThat(MmsReadPolicy.from(r).isLnHidden(LD, "XCBR1")).isTrue();
    }

    @Test
    void namesAreMatchedCaseInsensitivelyAndUnparsableNamesAreHidden() {
        MmsReadPolicy p = MmsReadPolicy.from(rules("DENY", LD + "/XCBR1.Pos"));
        assertThat(p.isLnHidden(LD, "xcbr1")).isFalse();
        assertThat(p.isLnHidden(LD.toLowerCase(), "XCBR1")).isFalse();
        assertThat(p.isHidden(LD, "XCBR1$$Pos")).isTrue();
        assertThat(p.isHidden(LD, "")).isTrue();
    }

    @Test
    void onlyExactSystemLogicalNodesAreAlwaysVisible() {
        MmsReadPolicy p = MmsReadPolicy.from(rules("DENY"));
        for (String ln : new String[] {"LLN0", "lln0", "LPHD", "LPHD1", "lphd12"}) {
            assertThat(p.isLnHidden(LD, ln)).as(ln).isFalse();
        }
        for (String ln :
                new String[] {"LLN0MMXU1", "LLN01", "XLLN0", "LPHD1MMXU1", "LPHDX", "MYLPHD1"}) {
            assertThat(p.isLnHidden(LD, ln)).as(ln).isTrue();
        }
    }
}
