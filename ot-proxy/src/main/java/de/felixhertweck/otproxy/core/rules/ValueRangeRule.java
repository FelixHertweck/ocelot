package de.felixhertweck.otproxy.core.rules;

import de.felixhertweck.otproxy.config.PointRuleConfig;
import de.felixhertweck.otproxy.config.ValueRangeConfig;
import de.felixhertweck.otproxy.core.model.RuleResult;
import de.felixhertweck.otproxy.core.model.ViolationAction;
import de.felixhertweck.otproxy.core.model.WriteRequest;

public class ValueRangeRule implements Rule {

    @Override
    public RuleResult evaluate(WriteRequest request, PointRuleConfig config) {
        ValueRangeConfig range = config.getValueRange();
        if (range == null) return RuleResult.allow();

        double value = request.value();
        // Negated form so that NaN (which compares false everywhere) is rejected, not accepted.
        if (!(value >= range.getMin() && value <= range.getMax())) {
            return RuleResult.deny(
                    ViolationAction.parse(config.getOnViolation()),
                    "Value "
                            + format(value)
                            + " out of allowed range ["
                            + format(range.getMin())
                            + ", "
                            + format(range.getMax())
                            + "]"
                            + " for "
                            + request.target());
        }
        return RuleResult.allow();
    }

    /** Prints integral values without a fractional part so messages match the former int output. */
    private static String format(double v) {
        if (v == Math.rint(v) && Math.abs(v) < 1e15) {
            return Long.toString((long) v);
        }
        return Double.toString(v);
    }
}
