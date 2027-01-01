package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;

import de.felixhertweck.otproxy.config.Iec61850PointRuleConfig;
import de.felixhertweck.otproxy.config.Iec61850ServicesConfig;
import de.felixhertweck.otproxy.config.RulesConfig;
import de.felixhertweck.otproxy.core.model.RuleResult;
import de.felixhertweck.otproxy.core.model.WriteRequest;
import de.felixhertweck.otproxy.core.pipeline.RequestPipeline;
import de.felixhertweck.otproxy.core.rules.RuleEngine;
import de.felixhertweck.otproxy.core.rules.ValueRangeRule;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsCodec.ConfirmedRequest;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsCodec.Pdu;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsCodec.Variable;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsReferenceMapper.MmsReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Policy enforcement point for MMS requests (ADR "IEC 61850 Proxy as MMS-Level Pass-Through",
 * sections 3 and 4). Allowed requests are forwarded as the proxy decoded and re-encoded them
 * ({@link ConfirmedRequest#encoded()}); denied requests are answered locally with the same invokeID
 * and never reach the IED. Anything not fully understood is dropped or denied (fail-closed). With
 * {@code force_test_flag} the {@code Test} flag of forwarded control commands is set. Only requests
 * are inspected: nothing the IED sends back is looked at or changed, so this class is stateless and
 * one instance serves all sessions.
 */
public class MmsRequestInspector implements MmsPduInterceptor {

    private static final Logger log = LoggerFactory.getLogger(MmsRequestInspector.class);

    private static final String PROTOCOL = "iec61850";

    /** Source identifier in rule evaluation: the proxy does not know the client's address. */
    private static final String SOURCE = "mms";

    private static final String FC_CO = "CO";
    private static final String FC_BR = "BR";
    private static final String FC_RP = "RP";
    private static final String OPER = "Oper";
    private static final String SBOW = "SBOw";
    private static final String CANCEL = "Cancel";
    private static final String SBO = "SBO";

    /** Rate-limit key for reads of a data set that is not domain-specific. */
    private static final String DATA_SET_KEY = "data-set";

    /** Outcome of checking a request: forward it, or deny it (with one error code per item). */
    private record Verdict(String reason, long[] itemCodes) {
        static final Verdict ALLOW = new Verdict(null, null);

        boolean allowed() {
            return reason == null;
        }

        static Verdict deny(String reason) {
            return new Verdict(reason, null);
        }
    }

    /**
     * Result of checking one item.
     *
     * @param nonExistent a read of a Logical Node that may not be read, answered with {@code
     *     object-non-existent} instead of {@code object-access-denied}
     */
    private record ItemCheck(String denial, boolean nonExistent) {
        static final ItemCheck OK = new ItemCheck(null, false);

        static ItemCheck denied(String reason) {
            return new ItemCheck(reason, false);
        }

        static ItemCheck nonExistent(String reason) {
            return new ItemCheck(reason, true);
        }
    }

    private final RequestPipeline pipeline;
    private final MmsReadPolicy readPolicy;
    private final Iec61850ServicesConfig services;
    private final Map<String, String> ruleKeys;
    private final boolean forceTestFlag;

    /** Creates the inspector with every read allowed and the default (restrictive) services. */
    public MmsRequestInspector(RequestPipeline pipeline) {
        this(pipeline, null);
    }

    /** Creates the inspector with read/service policy taken from {@code rules}. */
    public MmsRequestInspector(RequestPipeline pipeline, RulesConfig rules) {
        this(pipeline, rules, false);
    }

    /**
     * Creates the inspector with read/service policy taken from {@code rules}.
     *
     * @param forceTestFlag set the {@code Test} flag of every forwarded control command
     */
    public MmsRequestInspector(RequestPipeline pipeline, RulesConfig rules, boolean forceTestFlag) {
        this.forceTestFlag = forceTestFlag;
        this.pipeline = pipeline;
        this.readPolicy = MmsReadPolicy.from(rules);
        this.services =
                rules != null && rules.getIec61850Services() != null
                        ? rules.getIec61850Services()
                        : new Iec61850ServicesConfig();
        this.ruleKeys = ruleKeyIndex(rules);
    }

    /**
     * Lower-case object reference to its configured spelling. MMS names are matched
     * case-insensitively elsewhere, so the rule key must be too: otherwise {@code
     * relayiedprot/xcbr1$CO$pos$Oper} would miss the rule of {@code RelayIEDPROT/XCBR1.Pos} and
     * fall to the default action. On references that differ only in case the first one wins (as in
     * the rule engine's own index).
     */
    private static Map<String, String> ruleKeyIndex(RulesConfig rules) {
        Map<String, String> index = new HashMap<>();
        if (rules == null || rules.getObjects() == null) {
            return Map.of();
        }
        for (Iec61850PointRuleConfig object : rules.getObjects()) {
            String ref = object.getReference();
            if (ref == null) {
                continue;
            }
            String previous = index.putIfAbsent(ref.toLowerCase(Locale.ROOT), ref);
            if (previous != null && !previous.equals(ref)) {
                log.warn(
                        "IEC 61850 rule {} differs from {} only in case; {} is used for both",
                        ref,
                        previous,
                        previous);
            }
        }
        return Map.copyOf(index);
    }

    /** The configured spelling of a rule key, or the key itself if no rule matches. */
    private String ruleKey(String key) {
        return ruleKeys.getOrDefault(key.toLowerCase(Locale.ROOT), key);
    }

    // =====================================================================
    // Requests (client -> IED)
    // =====================================================================

    @Override
    public void onDownstreamPdu(byte[] pdu, MmsPduSink toUpstream, MmsPduSink toDownstream)
            throws IOException {
        Pdu decoded = MmsCodec.decode(pdu);
        if (decoded instanceof MmsCodec.ConcludeRequest) {
            toUpstream.send(pdu);
        } else if (decoded instanceof ConfirmedRequest request) {
            inspect(request, toUpstream, toDownstream);
        } else if (decoded instanceof MmsCodec.Undecodable u) {
            log.warn("[BLOCKED] undecodable PDU dropped: {}", u.reason());
        } else if (decoded instanceof MmsCodec.OtherPdu other) {
            log.warn("[BLOCKED] unexpected {} PDU from client dropped", other.kind());
        }
    }

    private void inspect(ConfirmedRequest request, MmsPduSink toUpstream, MmsPduSink toDownstream)
            throws IOException {
        long id = request.invokeId();
        switch (request.service()) {
            // Not inspected: the IED answers and the answer is not changed.
            case IDENTIFY,
                    STATUS,
                    GET_NAME_LIST,
                    GET_VARIABLE_ACCESS_ATTRIBUTES,
                    GET_NAMED_VARIABLE_LIST_ATTRIBUTES ->
                    toUpstream.send(request.encoded());
            case WRITE -> inspectWrite(request, toUpstream, toDownstream);
            case READ -> respond(checkRead(request), request, false, toUpstream, toDownstream);
            case DEFINE_NAMED_VARIABLE_LIST ->
                    forwardUnlessDenied(checkDefine(request), request, toUpstream, toDownstream);
            case DELETE_NAMED_VARIABLE_LIST ->
                    forwardUnlessDenied(
                            services.isAllowDynamicDatasets()
                                    ? null
                                    : "DeleteNamedVariableList not permitted",
                            request,
                            toUpstream,
                            toDownstream);
            case FILE_OPEN, FILE_READ, FILE_CLOSE, FILE_DIRECTORY ->
                    forwardUnlessDenied(
                            services.isAllowFiles() ? null : "file services not permitted",
                            request,
                            toUpstream,
                            toDownstream);
            case FILE_DELETE, UNKNOWN ->
                    toDownstream.send(deny(id, "service " + request.service() + " not permitted"));
        }
    }

    private void forwardUnlessDenied(
            String denial, ConfirmedRequest request, MmsPduSink toUpstream, MmsPduSink toDownstream)
            throws IOException {
        if (denial == null) {
            log.debug("[ALLOWED] {}", request.service());
            toUpstream.send(request.encoded());
        } else {
            toDownstream.send(deny(request.invokeId(), denial));
        }
    }

    private byte[] deny(long invokeId, String reason) {
        log.warn("[BLOCKED] {}", reason);
        return MmsCodec.serviceErrorDenied(invokeId, reason);
    }

    private void respond(
            Verdict verdict,
            ConfirmedRequest request,
            boolean write,
            MmsPduSink toUpstream,
            MmsPduSink toDownstream)
            throws IOException {
        if (verdict.allowed()) {
            toUpstream.send(request.encoded());
            return;
        }
        long[] itemCodes = verdict.itemCodes();
        int items = request.variables().size();
        if (itemCodes == null && request.dataSet() == null && items > 0) {
            itemCodes = allDenied(items);
        }
        if (itemCodes == null) {
            toDownstream.send(MmsCodec.serviceErrorDenied(request.invokeId(), verdict.reason()));
        } else {
            toDownstream.send(
                    write
                            ? MmsCodec.writeDenied(request.invokeId(), itemCodes)
                            : MmsCodec.readDenied(request.invokeId(), itemCodes));
        }
    }

    private static long[] codes(List<ItemCheck> checks) {
        long[] out = new long[checks.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] =
                    checks.get(i).nonExistent()
                            ? MmsCodec.DATA_ACCESS_ERROR_OBJECT_NON_EXISTENT
                            : MmsCodec.DATA_ACCESS_ERROR_OBJECT_ACCESS_DENIED;
        }
        return out;
    }

    private static long[] allDenied(int items) {
        long[] out = new long[items];
        Arrays.fill(out, MmsCodec.DATA_ACCESS_ERROR_OBJECT_ACCESS_DENIED);
        return out;
    }

    // --- Write / control ---

    /** An Oper item that passed pass 1 and still has to pass the write rate limit. */
    private record RateLimited(String key, double value) {}

    private void inspectWrite(
            ConfirmedRequest request, MmsPduSink toUpstream, MmsPduSink toDownstream)
            throws IOException {
        List<Integer> controls = forceTestFlag ? controlItems(request) : List.of();
        if (controls.isEmpty()) {
            respond(checkWrite(request), request, true, toUpstream, toDownstream);
            return;
        }
        // Before the rules, so a command without a Test member costs no rate-limit budget.
        Optional<byte[]> flagged = MmsCodec.withTestFlag(request.encoded(), controls);
        Verdict verdict =
                flagged.isPresent()
                        ? checkWrite(request)
                        : Verdict.deny(blocked("control command without a Test member"));
        // respond() forwards only if the verdict is "allowed"; send the flagged PDU then.
        respond(
                verdict,
                request,
                true,
                unflagged -> toUpstream.send(flagged.orElseThrow()),
                toDownstream);
    }

    /** Indices of the items that address Oper, SBOw or Cancel in FC CO. */
    private static List<Integer> controlItems(ConfirmedRequest request) {
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i < request.variables().size(); i++) {
            Variable variable = request.variables().get(i);
            if (variable.domainId() != null
                    && MmsReferenceMapper.fromMms(variable.domainId(), variable.itemId())
                            .filter(MmsRequestInspector::isControl)
                            .isPresent()) {
                out.add(i);
            }
        }
        return out;
    }

    private static boolean isControl(MmsReference ref) {
        if (!FC_CO.equalsIgnoreCase(ref.fc()) || ref.path().size() != 2) {
            return false;
        }
        String attribute = ref.path().get(1);
        return OPER.equalsIgnoreCase(attribute)
                || SBOW.equalsIgnoreCase(attribute)
                || CANCEL.equalsIgnoreCase(attribute);
    }

    private Verdict checkWrite(ConfirmedRequest request) {
        List<Variable> vars = request.variables();
        if (request.dataSet() != null) {
            return Verdict.deny(blocked("write via named variable list"));
        }
        if (vars.isEmpty() || vars.size() != request.dataCount()) {
            return Verdict.deny(blocked("write with missing or mismatched variable/data lists"));
        }
        // Pass 1: every item against whitelist / value range (no rate limit).
        List<ItemCheck> checks = new ArrayList<>();
        List<RateLimited> rateLimited = new ArrayList<>();
        String firstReason = null;
        for (int i = 0; i < vars.size(); i++) {
            ItemCheck check =
                    checkWriteItem(vars.get(i), request.controlValues().get(i), rateLimited);
            checks.add(check);
            if (check.denial() != null && firstReason == null) {
                firstReason = check.denial();
            }
        }
        if (firstReason != null) {
            return new Verdict(firstReason, codes(checks));
        }
        // Pass 2: only now consume write rate-limit budget, so a denied request costs nothing.
        for (RateLimited item : rateLimited) {
            WriteRequest wr =
                    new WriteRequest(PROTOCOL, item.key(), item.value(), SOURCE, Instant.now());
            RuleResult result = pipeline.processRateLimit(wr);
            if (!result.allowed()) {
                String reason = result.reason() != null ? result.reason() : "rate limit exceeded";
                log.warn("[BLOCKED] Oper {} reason={}", item.key(), reason);
                return new Verdict(reason, allDenied(vars.size()));
            }
        }
        return Verdict.ALLOW;
    }

    private ItemCheck checkWriteItem(
            Variable variable, OptionalDouble controlValue, List<RateLimited> rateLimited) {
        if (variable.domainId() == null || variable.alternateAccess()) {
            return deniedItem(
                    "write using unsupported addressing form (alternateAccess/non-domain)");
        }
        Optional<MmsReference> parsed =
                MmsReferenceMapper.fromMms(variable.domainId(), variable.itemId());
        if (parsed.isEmpty()) {
            return deniedItem(
                    "write to malformed item " + variable.domainId() + "/" + variable.itemId());
        }
        MmsReference ref = parsed.get();
        String name = ref.iecReference() + " [" + ref.fc() + "]";
        if (FC_BR.equalsIgnoreCase(ref.fc()) || FC_RP.equalsIgnoreCase(ref.fc())) {
            if (!services.isAllowReports()) {
                return deniedItem("write to " + name + ": report control writes not permitted");
            }
            log.info("[ALLOWED] RCB write {}", name);
            return ItemCheck.OK;
        }
        if (!FC_CO.equalsIgnoreCase(ref.fc())) {
            return deniedItem("write to " + name + ": only control (FC CO) writes are permitted");
        }
        if (ref.path().size() != 2) {
            return deniedItem("write to " + name + ": not a control attribute");
        }
        String attribute = ref.path().get(1);
        String key = ruleKey(ref.dataObjectKey().orElseThrow());
        if (OPER.equalsIgnoreCase(attribute)) {
            ItemCheck check = checkControl(key, OPER, controlValue, RuleEngine.Check.NO_RATE_LIMIT);
            if (check.denial() == null) {
                rateLimited.add(new RateLimited(key, controlValue.getAsDouble()));
            }
            return check;
        }
        if (SBOW.equalsIgnoreCase(attribute)) {
            return checkControl(key, SBOW, controlValue, RuleEngine.Check.NO_RATE_LIMIT);
        }
        if (CANCEL.equalsIgnoreCase(attribute)) {
            return checkControl(
                    key, CANCEL, OptionalDouble.of(Double.NaN), RuleEngine.Check.WHITELIST_ONLY);
        }
        return deniedItem("write to " + name + ": not Oper/SBOw/Cancel");
    }

    private ItemCheck checkControl(
            String key, String kind, OptionalDouble value, RuleEngine.Check check) {
        if (value.isEmpty()) {
            return deniedItem(kind + " on " + key + ": ctlVal missing or of unsupported type");
        }
        String denial = evaluate(key, kind, value.getAsDouble(), check);
        return denial == null ? ItemCheck.OK : ItemCheck.denied(denial);
    }

    // --- Read ---

    private Verdict checkRead(ConfirmedRequest request) {
        List<String> rateKeys = new ArrayList<>();
        int items = request.variables().size();
        if (request.dataSet() != null) {
            // The members of a data set are unknown here, so it can only be read if every read is.
            if (!readPolicy.defaultAllows()) {
                return Verdict.deny(
                        blocked("read via named variable list while the read default is DENY"));
            }
            Variable dataSet = request.dataSet();
            rateKeys.add(
                    dataSet.domainId() != null
                            ? dataSet.domainId() + "/" + dataSet.itemId()
                            : DATA_SET_KEY);
        } else if (request.variables().isEmpty()) {
            return Verdict.deny(blocked("read without variable list"));
        } else {
            List<ItemCheck> checks = new ArrayList<>();
            String firstReason = null;
            for (Variable variable : request.variables()) {
                ItemCheck check = checkReadItem(variable, rateKeys);
                checks.add(check);
                if (check.denial() != null && firstReason == null) {
                    firstReason = check.denial();
                }
            }
            if (firstReason != null) {
                return new Verdict(firstReason, codes(checks));
            }
        }
        // Rate limit only once the whole read is otherwise allowed.
        Instant now = Instant.now();
        for (String key : rateKeys) {
            RuleResult result = pipeline.processRead(key, now);
            if (!result.allowed()) {
                String reason = result.reason() != null ? result.reason() : "read rate limit";
                log.warn("[BLOCKED] read {} reason={}", key, reason);
                return new Verdict(reason, items > 0 ? allDenied(items) : null);
            }
        }
        return Verdict.ALLOW;
    }

    private ItemCheck checkReadItem(Variable variable, List<String> rateKeys) {
        if (variable.domainId() == null || variable.alternateAccess()) {
            return deniedItem(
                    "read using unsupported addressing form (alternateAccess/non-domain)");
        }
        Optional<MmsReference> parsed =
                MmsReferenceMapper.fromMms(variable.domainId(), variable.itemId());
        if (parsed.isEmpty()) {
            return deniedItem(
                    "read of malformed item " + variable.domainId() + "/" + variable.itemId());
        }
        MmsReference ref = parsed.get();
        String name = ref.iecReference() + " [" + ref.fc() + "]";
        if (FC_CO.equalsIgnoreCase(ref.fc())) {
            return checkControlRead(ref, name);
        }
        if (!readPolicy.isLnReadable(ref.domainId(), ref.ln())) {
            return ItemCheck.nonExistent(
                    blocked("read of " + name + ": logical node not readable (no allow_read)"));
        }
        if (ref.fc() == null) {
            // Structural read of a whole LN would return SBO without naming it.
            return deniedItem(
                    "read of " + variable.itemId() + " would implicitly select (contains SBO)");
        }
        rateKeys.add(ruleKey(ref.dataObjectKey().orElse(ref.domainId() + "/" + ref.ln())));
        log.debug("[ALLOWED] read {}", name);
        return ItemCheck.OK;
    }

    /**
     * FC CO: the only permitted read is a Select, i.e. exactly {@code LN$CO$DO$SBO} (any case),
     * judged by the control rules ({@code allow_write}), not by the read policy. Every other CO
     * read is denied: structural reads ({@code LN$CO}, {@code LN$CO$DO}) would select implicitly,
     * reads of Oper/SBOw/Cancel have no use, and longer paths (below SBO, or sub-data-object paths
     * such as {@code LN$CO$SDO$DO$SBO}) cannot be mapped to a rule key.
     */
    private ItemCheck checkControlRead(MmsReference ref, String name) {
        if (ref.path().size() == 2 && SBO.equalsIgnoreCase(ref.path().get(1))) {
            String key = ruleKey(ref.dataObjectKey().orElseThrow());
            String denial = evaluate(key, "Select", Double.NaN, RuleEngine.Check.WHITELIST_ONLY);
            return denial == null ? ItemCheck.OK : ItemCheck.denied(denial);
        }
        return deniedItem(
                "read of " + name + ": in FC CO only a Select (LN$CO$DO$SBO) may be read");
    }

    // --- Data sets ---

    /**
     * Control safety only: a data set member is read on every report and GI, so a member in FC
     * {@code CO} (even {@code SBO}, which would select) or a structural member without an FC (a
     * whole Logical Node, which contains {@code SBO}) is denied.
     */
    private String checkDefine(ConfirmedRequest request) {
        if (!services.isAllowDynamicDatasets()) {
            return "DefineNamedVariableList not permitted";
        }
        if (request.variables().isEmpty()) {
            return "DefineNamedVariableList without members";
        }
        for (Variable member : request.variables()) {
            String label =
                    "DefineNamedVariableList: member " + member.domainId() + "/" + member.itemId();
            Optional<MmsReference> parsed =
                    member.domainId() == null || member.alternateAccess()
                            ? Optional.empty()
                            : MmsReferenceMapper.fromMms(member.domainId(), member.itemId());
            if (parsed.isEmpty()) {
                return label + ": unsupported member name";
            }
            String fc = parsed.get().fc();
            if (fc == null) {
                return label + ": structural member without functional constraint";
            }
            if (FC_CO.equalsIgnoreCase(fc)) {
                return label + ": control objects (FC CO) cannot be data set members";
            }
        }
        return null;
    }

    // --- Helpers ---

    /** Runs the rule pipeline; returns null when allowed, else the denial reason. */
    private String evaluate(String key, String kind, double value, RuleEngine.Check check) {
        WriteRequest request = new WriteRequest(PROTOCOL, key, value, SOURCE, Instant.now());
        RuleResult result = pipeline.process(request, check);
        String shown = Double.isNaN(value) ? "-" : ValueRangeRule.format(value);
        if (!result.allowed()) {
            log.warn("[BLOCKED] {} {} value={} reason={}", kind, key, shown, result.reason());
            return result.reason() != null ? result.reason() : "denied by rule";
        }
        log.info("[ALLOWED] {} {} value={}", kind, key, shown);
        return null;
    }

    private ItemCheck deniedItem(String reason) {
        return ItemCheck.denied(blocked(reason));
    }

    private String blocked(String reason) {
        log.warn("[BLOCKED] {}", reason);
        return reason;
    }
}
