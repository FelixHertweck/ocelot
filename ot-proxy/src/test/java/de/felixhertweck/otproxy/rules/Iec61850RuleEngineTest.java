package de.felixhertweck.otproxy.rules;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

import de.felixhertweck.otproxy.config.DirectionalActionConfig;
import de.felixhertweck.otproxy.config.Iec61850PointRuleConfig;
import de.felixhertweck.otproxy.config.ProxyConfig;
import de.felixhertweck.otproxy.config.RulesConfig;
import de.felixhertweck.otproxy.config.ValueRangeConfig;
import de.felixhertweck.otproxy.core.model.RuleResult;
import de.felixhertweck.otproxy.core.model.WriteRequest;
import de.felixhertweck.otproxy.core.rules.RuleEngine;
import org.junit.jupiter.api.Test;

/** The shared rule engine keyed on IEC 61850 object references instead of Modbus addresses. */
class Iec61850RuleEngineTest {

    private static final String XCBR = "RelayIEDPROT/XCBR1.Pos";

    @Test
    void allowsConfiguredControlObject() {
        RuleEngine engine = engine(object(XCBR, true, null));
        assertThat(engine.evaluate(control(XCBR, 0)).allowed()).isTrue();
    }

    @Test
    void deniesControlObjectThatDisallowsWrite() {
        RuleEngine engine = engine(object(XCBR, false, null));
        RuleResult result = engine.evaluate(control(XCBR, 0));
        assertThat(result.allowed()).isFalse();
        assertThat(result.reason()).contains(XCBR);
    }

    @Test
    void deniesUnlistedObjectUnderDefaultDeny() {
        RuleEngine engine = engine(object(XCBR, true, null));
        RuleResult result = engine.evaluate(control("RelayIEDPROT/XCBR9.Pos", 1));
        assertThat(result.allowed()).isFalse();
        assertThat(result.reason()).contains("not in the whitelist");
    }

    @Test
    void enforcesValueRangeOnControlValue() {
        // Reject "close" (ctlVal=1 -> value 1) by restricting the allowed range to {0}.
        RuleEngine engine = engine(object(XCBR, true, range(0, 0)));
        assertThat(engine.evaluate(control(XCBR, 0)).allowed()).isTrue();
        assertThat(engine.evaluate(control(XCBR, 1)).allowed()).isFalse();
    }

    @Test
    void valueRangeSupportsFractionalValuesAndRejectsNaN() {
        RuleEngine engine = engine(object(XCBR, true, range(0, 10)));
        assertThat(engine.evaluate(control(XCBR, 9.5)).allowed()).isTrue();
        assertThat(engine.evaluate(control(XCBR, 10.5)).allowed()).isFalse();
        assertThat(engine.evaluate(control(XCBR, Double.NaN)).allowed()).isFalse();
        assertThat(engine.evaluate(control(XCBR, 3_000_000_000.0)).allowed()).isFalse();
    }

    @Test
    void checkModesSelectWhichRulesApply() {
        Iec61850PointRuleConfig rule = object(XCBR, true, range(0, 1));
        de.felixhertweck.otproxy.config.RateLimitConfig limit =
                new de.felixhertweck.otproxy.config.RateLimitConfig();
        limit.setMaxRequests(1);
        limit.setPerMillis(60_000);
        rule.setWrite(limit);
        RuleEngine engine = engine(rule);

        // WHITELIST_ONLY ignores range (and NaN) and never consumes the rate limit.
        for (int i = 0; i < 3; i++) {
            assertThat(
                            engine.evaluate(control(XCBR, 99), RuleEngine.Check.WHITELIST_ONLY)
                                    .allowed())
                    .isTrue();
            assertThat(engine.evaluate(control(XCBR, 1), RuleEngine.Check.NO_RATE_LIMIT).allowed())
                    .isTrue();
        }
        assertThat(engine.evaluate(control(XCBR, 99), RuleEngine.Check.NO_RATE_LIMIT).allowed())
                .isFalse();
        // The budget of 1 is still intact for a full check, then consumed.
        assertThat(engine.evaluate(control(XCBR, 1)).allowed()).isTrue();
        assertThat(engine.evaluate(control(XCBR, 1)).allowed()).isFalse();

        RuleEngine denying = engine(object(XCBR, false, null));
        assertThat(denying.evaluate(control(XCBR, 0), RuleEngine.Check.WHITELIST_ONLY).allowed())
                .isFalse();
    }

    @Test
    void fullAndRateLimitOnlyChecksShareOneRateLimitWindow() {
        Iec61850PointRuleConfig rule = object(XCBR, true, null);
        de.felixhertweck.otproxy.config.RateLimitConfig limit =
                new de.felixhertweck.otproxy.config.RateLimitConfig();
        limit.setMaxRequests(1);
        limit.setPerMillis(60_000);
        rule.setWrite(limit);

        RuleEngine engine = engine(rule);
        assertThat(engine.evaluate(control(XCBR, 1)).allowed()).isTrue();
        assertThat(engine.evaluate(control(XCBR, 1), RuleEngine.Check.RATE_LIMIT_ONLY).allowed())
                .isFalse();

        RuleEngine reversed = engine(rule);
        assertThat(reversed.evaluate(control(XCBR, 1), RuleEngine.Check.RATE_LIMIT_ONLY).allowed())
                .isTrue();
        assertThat(reversed.evaluate(control(XCBR, 1)).allowed()).isFalse();
    }

    private WriteRequest control(String reference, double value) {
        return new WriteRequest("iec61850", reference, value, "mms", Instant.now());
    }

    private Iec61850PointRuleConfig object(
            String reference, boolean allowWrite, ValueRangeConfig r) {
        Iec61850PointRuleConfig c = new Iec61850PointRuleConfig();
        c.setReference(reference);
        c.setAllowWrite(allowWrite);
        c.setValueRange(r);
        return c;
    }

    private ValueRangeConfig range(int min, int max) {
        ValueRangeConfig r = new ValueRangeConfig();
        r.setMin(min);
        r.setMax(max);
        return r;
    }

    private RuleEngine engine(Iec61850PointRuleConfig... objects) {
        DirectionalActionConfig defaultAction = new DirectionalActionConfig();
        defaultAction.setRead("DENY");
        defaultAction.setWrite("DENY");

        RulesConfig rules = new RulesConfig();
        rules.setDefaultAction(defaultAction);
        rules.setObjects(List.of(objects));

        ProxyConfig config = new ProxyConfig();
        config.setProtocol("iec61850");
        config.setRules(rules);
        return new RuleEngine(config);
    }
}
