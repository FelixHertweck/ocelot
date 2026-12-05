package de.felixhertweck.otproxy.core.pipeline;

import java.time.Instant;
import java.util.List;

import de.felixhertweck.otproxy.core.model.RuleResult;
import de.felixhertweck.otproxy.core.model.WriteRequest;
import de.felixhertweck.otproxy.core.rules.RuleEngine;

public class RequestPipeline {

    private final RuleEngine ruleEngine;
    private final List<RequestHandler> handlers;

    public RequestPipeline(RuleEngine ruleEngine, List<RequestHandler> handlers) {
        this.ruleEngine = ruleEngine;
        this.handlers = List.copyOf(handlers);
    }

    public RuleResult process(WriteRequest request) {
        return process(request, RuleEngine.Check.FULL);
    }

    /** Like {@link #process(WriteRequest)} but applies only the given subset of write rules. */
    public RuleResult process(WriteRequest request, RuleEngine.Check check) {
        RuleResult result = ruleEngine.evaluate(request, check);
        handlers.forEach(h -> h.handle(request, result));
        return result;
    }

    /**
     * Evaluates the given subset of write rules without notifying the handlers: for lookups that
     * only decide what a client may see (no request is judged, so no violation is reported). Use it
     * only with checks that keep no state, such as {@link RuleEngine.Check#WHITELIST_ONLY}.
     */
    public RuleResult check(WriteRequest request, RuleEngine.Check check) {
        return ruleEngine.evaluate(request, check);
    }

    /**
     * Applies only the write rate limit, as the second pass of a multi-item request whose items
     * already passed {@link RuleEngine.Check#NO_RATE_LIMIT}. Handlers are notified only of a
     * denial, so every request is still reported once as allowed.
     */
    public RuleResult processRateLimit(WriteRequest request) {
        RuleResult result = ruleEngine.evaluate(request, RuleEngine.Check.RATE_LIMIT_ONLY);
        if (!result.allowed()) {
            handlers.forEach(h -> h.handle(request, result));
        }
        return result;
    }

    /** Applies the read rate limit for a read of {@code target}. */
    public RuleResult processRead(String target, Instant now) {
        return ruleEngine.evaluateRead(target, now);
    }
}
