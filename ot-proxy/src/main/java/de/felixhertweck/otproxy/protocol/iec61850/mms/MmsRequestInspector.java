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
import java.util.concurrent.ConcurrentHashMap;

import de.felixhertweck.otproxy.config.Iec61850PointRuleConfig;
import de.felixhertweck.otproxy.config.Iec61850ServicesConfig;
import de.felixhertweck.otproxy.config.RulesConfig;
import de.felixhertweck.otproxy.core.model.RuleResult;
import de.felixhertweck.otproxy.core.model.WriteRequest;
import de.felixhertweck.otproxy.core.pipeline.RequestPipeline;
import de.felixhertweck.otproxy.core.rules.RuleEngine;
import de.felixhertweck.otproxy.core.rules.ValueRangeRule;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsCodec.ConfirmedRequest;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsCodec.NameListQuery;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsCodec.NameListResponse;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsCodec.NamedObject;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsCodec.Pdu;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsCodec.Scope;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsCodec.Service;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsCodec.UpstreamHeader;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsCodec.UpstreamKind;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsCodec.Variable;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsReferenceMapper.MmsReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Policy enforcement point for MMS traffic (ADR "IEC 61850 Proxy as MMS-Level Pass-Through",
 * sections 3.1 to 3.3). Allowed requests are forwarded as the exact received bytes; denied requests
 * are answered locally with the same invokeID and never reach the IED. Anything not fully
 * understood is denied (fail-closed).
 *
 * <p>Responses from the IED are forwarded unchanged except for the two that would otherwise reveal
 * hidden Logical Nodes: GetNameList (hidden names are removed) and GetNamedVariableListAttributes
 * (a data set with hidden members is replaced by an error). Responses are correlated through a
 * per-session map invokeID to request info that holds <em>every</em> forwarded confirmed request
 * (filled by the downstream pump thread before the request is forwarded, drained by the upstream
 * pump thread). A request whose invokeID is still outstanding is refused, a response must carry the
 * service of its request, and a response without an outstanding request is dropped.
 *
 * <p>Instances returned by {@link #forSession(String)} hold that per-session state; the instance
 * created by the public constructors is only a template.
 */
public class MmsRequestInspector implements MmsPduInterceptor {

    private static final Logger log = LoggerFactory.getLogger(MmsRequestInspector.class);

    private static final String PROTOCOL = "iec61850";
    private static final String FC_CO = "CO";
    private static final String FC_BR = "BR";
    private static final String FC_RP = "RP";
    private static final String OPER = "Oper";
    private static final String SBOW = "SBOw";
    private static final String CANCEL = "Cancel";
    private static final String SBO = "SBO";
    private static final String DAT_SET = "DatSet";

    /** Upper bound on forwarded requests awaiting a response (all services). */
    static final int MAX_PENDING = 1024;

    /** How the response to a forwarded request must be treated. */
    private enum Filter {
        NONE,
        NAME_LIST,
        DATA_SET_ATTRIBUTES
    }

    /**
     * One forwarded request awaiting its response.
     *
     * @param service the request's service; the response must carry the same one
     * @param request the request bytes for filtered GetNameList (continuations), else null
     */
    private record Pending(
            Service service, Filter filter, byte[] request, String domainId, long objectClass) {}

    /** Outcome of checking a request: forward it, or deny it with one DataAccessError per item. */
    private record Verdict(String reason, long[] itemCodes) {
        static final Verdict ALLOW = new Verdict(null, null);

        boolean allowed() {
            return reason == null;
        }

        static Verdict deny(String reason) {
            return new Verdict(reason, null);
        }
    }

    /** Result of checking one item. */
    private record ItemCheck(String denial, boolean hidden) {
        static final ItemCheck OK = new ItemCheck(null, false);

        static ItemCheck denied(String reason) {
            return new ItemCheck(reason, false);
        }

        static ItemCheck hidden(String reason) {
            return new ItemCheck(reason, true);
        }
    }

    private final RequestPipeline pipeline;
    private final MmsReadPolicy readPolicy;
    private final Iec61850ServicesConfig services;
    private final Map<String, String> ruleKeys;
    private final String sourceIp;
    private final Map<Long, Pending> pending = new ConcurrentHashMap<>();

    /**
     * Creates the session-independent template without read hiding and with default (restrictive)
     * service policy; use {@link #forSession(String)} per client.
     */
    public MmsRequestInspector(RequestPipeline pipeline) {
        this(pipeline, null);
    }

    /** Creates the template with read/service policy taken from {@code rules}. */
    public MmsRequestInspector(RequestPipeline pipeline, RulesConfig rules) {
        this(
                pipeline,
                MmsReadPolicy.from(rules),
                rules != null && rules.getIec61850Services() != null
                        ? rules.getIec61850Services()
                        : new Iec61850ServicesConfig(),
                ruleKeyIndex(rules),
                "unknown");
    }

    private MmsRequestInspector(
            RequestPipeline pipeline,
            MmsReadPolicy readPolicy,
            Iec61850ServicesConfig services,
            Map<String, String> ruleKeys,
            String sourceIp) {
        this.pipeline = pipeline;
        this.readPolicy = readPolicy;
        this.services = services;
        this.ruleKeys = ruleKeys;
        this.sourceIp = sourceIp;
    }

    @Override
    public MmsPduInterceptor forSession(String peerAddress) {
        return new MmsRequestInspector(pipeline, readPolicy, services, ruleKeys, peerAddress);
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
    // Downstream (client -> IED)
    // =====================================================================

    @Override
    public void onDownstreamPdu(byte[] pdu, MmsPduSink toUpstream, MmsPduSink toDownstream)
            throws IOException {
        Pdu decoded = MmsCodec.decode(pdu);
        if (decoded instanceof MmsCodec.ConcludeRequest) {
            toUpstream.send(pdu);
        } else if (decoded instanceof ConfirmedRequest request) {
            // Every forwarded request stays registered until its response; reusing such an
            // invokeID would make two responses compete for one entry, so it is refused outright.
            if (pending.containsKey(request.invokeId())) {
                toDownstream.send(
                        deny(request.invokeId(), "invokeID reused while request outstanding"));
                return;
            }
            inspect(request, pdu, toUpstream, toDownstream);
        } else if (decoded instanceof MmsCodec.Undecodable u) {
            if (u.confirmedRequestInvokeId().isPresent()) {
                log.warn("[BLOCKED] ip={} undecodable request: {}", sourceIp, u.reason());
                toDownstream.send(
                        MmsCodec.serviceErrorDenied(
                                u.confirmedRequestInvokeId().getAsLong(),
                                "request not supported by proxy"));
            } else if (u.invalidInvokeId()) {
                log.warn("[BLOCKED] ip={} request rejected: {}", sourceIp, u.reason());
                toDownstream.send(MmsCodec.rejectInvalidInvokeId());
            } else {
                log.warn("[BLOCKED] ip={} undecodable PDU dropped: {}", sourceIp, u.reason());
            }
        } else if (decoded instanceof MmsCodec.OtherPdu other) {
            log.warn(
                    "[BLOCKED] ip={} unexpected {} PDU from client dropped",
                    sourceIp,
                    other.kind());
        }
    }

    private void inspect(
            ConfirmedRequest request, byte[] pdu, MmsPduSink toUpstream, MmsPduSink toDownstream)
            throws IOException {
        long id = request.invokeId();
        switch (request.service()) {
            case IDENTIFY, STATUS -> forward(request, Filter.NONE, pdu, toUpstream, toDownstream);
            case WRITE ->
                    respond(checkWrite(request), request, true, pdu, toUpstream, toDownstream);
            case READ -> respond(checkRead(request), request, false, pdu, toUpstream, toDownstream);
            case GET_NAME_LIST -> nameList(request, pdu, toUpstream, toDownstream);
            case GET_VARIABLE_ACCESS_ATTRIBUTES -> {
                Variable name = request.name();
                if (name == null || name.domainId() == null) {
                    toDownstream.send(deny(id, "GetVariableAccessAttributes: unsupported name"));
                } else if (readPolicy.isHidden(name.domainId(), name.itemId())) {
                    log.warn(
                            "[BLOCKED] ip={} hidden item {}/{}",
                            sourceIp,
                            name.domainId(),
                            name.itemId());
                    toDownstream.send(MmsCodec.serviceErrorNonExistent(id, "object non-existent"));
                } else {
                    forward(request, Filter.NONE, pdu, toUpstream, toDownstream);
                }
            }
            case GET_NAMED_VARIABLE_LIST_ATTRIBUTES ->
                    dataSetAttributes(request, pdu, toUpstream, toDownstream);
            case DEFINE_NAMED_VARIABLE_LIST ->
                    forwardUnlessDenied(
                            checkDefine(request), request, pdu, toUpstream, toDownstream);
            case DELETE_NAMED_VARIABLE_LIST ->
                    forwardUnlessDenied(
                            checkDelete(request), request, pdu, toUpstream, toDownstream);
            case FILE_OPEN, FILE_READ, FILE_CLOSE, FILE_DIRECTORY -> {
                if (services.isAllowFiles()) {
                    log.info("[ALLOWED] ip={} {}", sourceIp, request.service());
                    forward(request, Filter.NONE, pdu, toUpstream, toDownstream);
                } else {
                    toDownstream.send(deny(id, "file services not permitted"));
                }
            }
            case FILE_DELETE, UNKNOWN ->
                    toDownstream.send(deny(id, "service " + request.service() + " not permitted"));
        }
    }

    private void forwardUnlessDenied(
            String denial,
            ConfirmedRequest request,
            byte[] pdu,
            MmsPduSink toUpstream,
            MmsPduSink toDownstream)
            throws IOException {
        if (denial == null) {
            forward(request, Filter.NONE, pdu, toUpstream, toDownstream);
        } else {
            toDownstream.send(deny(request.invokeId(), denial));
        }
    }

    /**
     * Registers the request as outstanding and sends it to the IED; denies it instead if {@link
     * #MAX_PENDING} requests are already outstanding.
     */
    private void forward(
            ConfirmedRequest request,
            Filter filter,
            byte[] pdu,
            MmsPduSink toUpstream,
            MmsPduSink toDownstream)
            throws IOException {
        NameListQuery q = request.nameList();
        Pending entry =
                new Pending(
                        request.service(),
                        filter,
                        filter == Filter.NAME_LIST ? pdu : null, // kept only for continuations
                        q != null ? q.domainId() : null,
                        q != null ? q.objectClass() : -1);
        if (pending.size() >= MAX_PENDING
                || pending.putIfAbsent(request.invokeId(), entry) != null) {
            toDownstream.send(deny(request.invokeId(), "too many outstanding requests"));
            return;
        }
        toUpstream.send(pdu);
    }

    private byte[] deny(long invokeId, String reason) {
        log.warn("[BLOCKED] ip={} {}", sourceIp, reason);
        return MmsCodec.serviceErrorDenied(invokeId, reason);
    }

    private void respond(
            Verdict verdict,
            ConfirmedRequest request,
            boolean write,
            byte[] pdu,
            MmsPduSink toUpstream,
            MmsPduSink toDownstream)
            throws IOException {
        if (verdict.allowed()) {
            forward(request, Filter.NONE, pdu, toUpstream, toDownstream);
            return;
        }
        long[] itemCodes = verdict.itemCodes();
        int items = request.variables().size();
        if (itemCodes == null && !request.variableListName() && items > 0) {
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
                    checks.get(i).hidden()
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

    private Verdict checkWrite(ConfirmedRequest request) {
        List<Variable> vars = request.variables();
        if (request.variableListName()) {
            return Verdict.deny(blocked("write via named variable list"));
        }
        if (vars.isEmpty() || vars.size() != request.dataCount()) {
            return Verdict.deny(blocked("write with missing or mismatched variable/data lists"));
        }
        // Pass 1: every item against whitelist / value range (no rate limit).
        List<ItemCheck> checks = new ArrayList<>();
        List<RateLimited> rateLimited = new ArrayList<>();
        boolean denied = false;
        String firstReason = null;
        for (int i = 0; i < vars.size(); i++) {
            ItemCheck check =
                    checkWriteItem(vars.get(i), request.controlValues().get(i), rateLimited);
            checks.add(check);
            if (check.denial() != null) {
                denied = true;
                if (firstReason == null) {
                    firstReason = check.denial();
                }
            }
        }
        if (denied) {
            return new Verdict(firstReason, codes(checks));
        }
        // Pass 2: only now consume write rate-limit budget, so a denied request costs nothing.
        for (RateLimited item : rateLimited) {
            WriteRequest wr =
                    new WriteRequest(PROTOCOL, item.key(), item.value(), sourceIp, Instant.now());
            RuleResult result = pipeline.processRateLimit(wr);
            if (!result.allowed()) {
                String reason = result.reason() != null ? result.reason() : "rate limit exceeded";
                log.warn("[BLOCKED] ip={} Oper {} reason={}", sourceIp, item.key(), reason);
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
            return checkReportControlWrite(ref, name);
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

    private ItemCheck checkReportControlWrite(MmsReference ref, String name) {
        if (readPolicy.isLnHidden(ref.domainId(), ref.ln())) {
            return hiddenItem("write to " + name + ": object non-existent");
        }
        if (!services.isAllowReports()) {
            return deniedItem("write to " + name + ": report control writes not permitted");
        }
        if (ref.path().isEmpty()) {
            return deniedItem("write to " + name + ": not a report control block attribute");
        }
        // Pointing an RCB at another data set (DatSet, or the whole RCB structure which contains
        // DatSet) could select one with hidden members and leak their values through reports.
        if (readPolicy.filters()
                && (ref.path().size() == 1 || DAT_SET.equalsIgnoreCase(ref.path().get(1)))) {
            return deniedItem(
                    "write to "
                            + name
                            + ": changing an RCB's data set is not permitted while"
                            + " reads are filtered");
        }
        log.info("[ALLOWED] ip={} RCB write {}", sourceIp, name);
        return ItemCheck.OK;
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
        if (request.variableListName()) {
            return Verdict.deny(blocked("read via named variable list"));
        }
        List<Variable> vars = request.variables();
        if (vars.isEmpty()) {
            return Verdict.deny(blocked("read without variable list"));
        }
        List<ItemCheck> checks = new ArrayList<>();
        List<String> rateKeys = new ArrayList<>();
        String firstReason = null;
        for (Variable variable : vars) {
            ItemCheck check = checkReadItem(variable, rateKeys);
            checks.add(check);
            if (check.denial() != null && firstReason == null) {
                firstReason = check.denial();
            }
        }
        if (firstReason != null) {
            return new Verdict(firstReason, codes(checks));
        }
        // Rate limit only once the whole read is otherwise allowed.
        Instant now = Instant.now();
        for (String key : rateKeys) {
            RuleResult result = pipeline.processRead(key, now);
            if (!result.allowed()) {
                String reason = result.reason() != null ? result.reason() : "read rate limit";
                log.warn("[BLOCKED] ip={} read {} reason={}", sourceIp, key, reason);
                return new Verdict(reason, allDenied(vars.size()));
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
        boolean lnHidden = readPolicy.isLnHidden(ref.domainId(), ref.ln());
        if (FC_CO.equalsIgnoreCase(ref.fc())) {
            return checkControlRead(ref, name, lnHidden);
        }
        if (lnHidden) {
            return hiddenItem("read of " + name + ": object non-existent (hidden logical node)");
        }
        if (!readPolicy.isFcReadable(ref.fc())) {
            return hiddenItem("read of " + name + ": functional constraint not readable");
        }
        if (ref.fc() == null) {
            // Structural read of a whole LN would return SBO without naming it.
            return deniedItem(
                    "read of " + variable.itemId() + " would implicitly select (contains SBO)");
        }
        rateKeys.add(ruleKey(ref.dataObjectKey().orElse(ref.domainId() + "/" + ref.ln())));
        log.debug("[ALLOWED] ip={} read {}", sourceIp, name);
        return ItemCheck.OK;
    }

    /**
     * FC CO: the only permitted read is a Select, i.e. exactly {@code LN$CO$DO$SBO} (any case),
     * judged by the control rules ({@code allow_write}). It is judged before Logical Node hiding,
     * so a write-only object (allow_write without allow_read) can still be selected. Every other CO
     * read is denied: structural reads ({@code LN$CO}, {@code LN$CO$DO}) would select implicitly,
     * reads of Oper/SBOw/Cancel have no use, and longer paths (below SBO, or sub-data-object paths
     * such as {@code LN$CO$SDO$DO$SBO}) cannot be mapped to a rule key.
     */
    private ItemCheck checkControlRead(MmsReference ref, String name, boolean lnHidden) {
        if (ref.path().size() == 2 && SBO.equalsIgnoreCase(ref.path().get(1))) {
            String key = ruleKey(ref.dataObjectKey().orElseThrow());
            String denial = evaluate(key, "Select", Double.NaN, RuleEngine.Check.WHITELIST_ONLY);
            if (denial == null) {
                return ItemCheck.OK;
            }
            // A denied Select must not reveal that a hidden Logical Node exists.
            return lnHidden ? ItemCheck.hidden(denial) : ItemCheck.denied(denial);
        }
        if (lnHidden) {
            return hiddenItem("read of " + name + ": object non-existent (hidden logical node)");
        }
        return deniedItem(
                "read of " + name + ": in FC CO only a Select (LN$CO$DO$SBO) may be read");
    }

    // --- Name lists and data sets ---

    private void nameList(
            ConfirmedRequest request, byte[] pdu, MmsPduSink toUpstream, MmsPduSink toDownstream)
            throws IOException {
        NameListQuery q = request.nameList();
        if (!readPolicy.filters()) {
            forward(request, Filter.NONE, pdu, toUpstream, toDownstream);
            return;
        }
        boolean variables =
                q.objectClass() == MmsCodec.OBJECT_CLASS_NAMED_VARIABLE
                        || q.objectClass() == MmsCodec.OBJECT_CLASS_NAMED_VARIABLE_LIST;
        if (q.objectClass() == MmsCodec.OBJECT_CLASS_DOMAIN && q.scope() == Scope.VMD) {
            // logical device list: every device has LLN0, never filtered
            forward(request, Filter.NONE, pdu, toUpstream, toDownstream);
        } else if (variables && q.scope() == Scope.DOMAIN && q.domainId() != null) {
            forward(request, Filter.NAME_LIST, pdu, toUpstream, toDownstream);
        } else {
            toDownstream.send(deny(request.invokeId(), "GetNameList form not supported"));
        }
    }

    private void dataSetAttributes(
            ConfirmedRequest request, byte[] pdu, MmsPduSink toUpstream, MmsPduSink toDownstream)
            throws IOException {
        long id = request.invokeId();
        Variable name = request.name();
        if (name == null) {
            toDownstream.send(deny(id, "GetNamedVariableListAttributes: unsupported name"));
            return;
        }
        if (name.domainId() != null) {
            if (readPolicy.isHidden(name.domainId(), name.itemId(), false)) {
                log.warn(
                        "[BLOCKED] ip={} hidden data set {}/{}",
                        sourceIp,
                        name.domainId(),
                        name.itemId());
                toDownstream.send(MmsCodec.serviceErrorNonExistent(id, "object non-existent"));
                return;
            }
        } else if (!services.isAllowDynamicDatasets()) {
            // association-/VMD-specific lists only exist if clients may define them
            toDownstream.send(deny(id, "GetNamedVariableListAttributes: unsupported name"));
            return;
        }
        forward(
                request,
                readPolicy.filters() ? Filter.DATA_SET_ATTRIBUTES : Filter.NONE,
                pdu,
                toUpstream,
                toDownstream);
    }

    /**
     * Every member must pass exactly the check a Read of that item would pass (no whole-LN or other
     * structural member, visible Logical Node, readable FC), except that FC CO members are denied
     * altogether: a data set member is read on every report and GI, so even a Select ({@code SBO})
     * member would be selected outside the control rules.
     */
    private String checkDefine(ConfirmedRequest request) {
        if (!services.isAllowDynamicDatasets()) {
            return "DefineNamedVariableList not permitted";
        }
        String nameDenial = checkDataSetName(request.listName(), "DefineNamedVariableList");
        if (nameDenial != null) {
            return nameDenial;
        }
        if (request.variables().isEmpty()) {
            return "DefineNamedVariableList without members";
        }
        for (Variable member : request.variables()) {
            String label =
                    "DefineNamedVariableList: member " + member.domainId() + "/" + member.itemId();
            if (member.domainId() != null) {
                Optional<MmsReference> parsed =
                        MmsReferenceMapper.fromMms(member.domainId(), member.itemId());
                if (parsed.isPresent() && FC_CO.equalsIgnoreCase(parsed.get().fc())) {
                    return label + ": control objects (FC CO) cannot be data set members";
                }
            }
            ItemCheck check = checkReadItem(member, new ArrayList<>());
            if (check.denial() != null) {
                return label + ": " + check.denial();
            }
        }
        log.info("[ALLOWED] ip={} DefineNamedVariableList", sourceIp);
        return null;
    }

    /**
     * Only deletion of named data sets (scope {@code specific}) is permitted, each name subject to
     * the same visibility check as GetNamedVariableListAttributes. The non-specific scopes
     * (aa-specific / domain / vmd: "all lists in ...") are denied: they would delete lists the
     * client cannot see or name.
     */
    private String checkDelete(ConfirmedRequest request) {
        if (!services.isAllowDynamicDatasets()) {
            return "DeleteNamedVariableList not permitted";
        }
        MmsCodec.DeleteQuery q = request.delete();
        if (q == null || q.scope() != MmsCodec.DELETE_SCOPE_SPECIFIC) {
            return "DeleteNamedVariableList: only scope 'specific' is permitted";
        }
        if (q.domainName() || q.names().isEmpty()) {
            return "DeleteNamedVariableList: unsupported form (domainName or no names)";
        }
        for (NamedObject name : q.names()) {
            String denial = checkDataSetName(name, "DeleteNamedVariableList");
            if (denial != null) {
                return denial;
            }
        }
        log.info("[ALLOWED] ip={} DeleteNamedVariableList", sourceIp);
        return null;
    }

    /** Domain-specific names in visible Logical Nodes and association-specific names only. */
    private String checkDataSetName(NamedObject name, String service) {
        if (name != null && name.scope() == Scope.AA) {
            return null;
        }
        if (name == null || name.scope() != Scope.DOMAIN) {
            return service + ": only domain- or association-specific data set names supported";
        }
        if (readPolicy.isHidden(name.domainId(), name.itemId(), false)) {
            return service
                    + ": data set "
                    + name.domainId()
                    + "/"
                    + name.itemId()
                    + " is in a hidden logical node";
        }
        return null;
    }

    // =====================================================================
    // Upstream (IED -> client)
    // =====================================================================

    @Override
    public void onUpstreamPdu(byte[] pdu, MmsPduSink toDownstream, MmsPduSink toUpstream)
            throws IOException {
        UpstreamHeader header = MmsCodec.peekUpstream(pdu);
        switch (header.kind()) {
            case OTHER -> {
                // InformationReports, LastApplError, CommandTermination, ...: unchanged.
                toDownstream.send(pdu);
                return;
            }
            case REJECT -> {
                // The IED will not answer the rejected request: free its invokeID.
                header.invokeId().ifPresent(pending::remove);
                toDownstream.send(pdu);
                return;
            }
            default -> {
                // confirmed response or error, handled below
            }
        }
        if (header.invokeId().isEmpty()) {
            log.warn("[BLOCKED] ip={} upstream response without valid invokeID dropped", sourceIp);
            return;
        }
        long id = header.invokeId().getAsLong();
        // The entry stays registered until the final answer is sent, so the invokeID cannot be
        // reused by the client in between (see onDownstreamPdu); a GetNameList continuation
        // replaces it atomically instead of removing and re-adding it.
        Pending p = pending.get(id);
        if (p == null) {
            log.warn(
                    "[BLOCKED] ip={} upstream response for invokeID {} without outstanding"
                            + " request dropped",
                    sourceIp,
                    id);
            return;
        }
        if (header.kind() == UpstreamKind.CONFIRMED_ERROR) {
            pending.remove(id, p);
            toDownstream.send(pdu);
            return;
        }
        if (header.serviceTag().isEmpty()
                || header.serviceTag().getAsInt() != p.service().responseTag()) {
            // Never forward data that might have needed filtering under another service: the
            // request is answered with an error instead and its entry is consumed.
            pending.remove(id, p);
            log.warn(
                    "[BLOCKED] ip={} response to {} (invokeID {}) carries another service;"
                            + " replaced by error",
                    sourceIp,
                    p.service(),
                    id);
            toDownstream.send(MmsCodec.serviceErrorDenied(id, "response did not match request"));
            return;
        }
        switch (p.filter()) {
            case NONE -> {
                pending.remove(id, p);
                toDownstream.send(pdu);
            }
            case NAME_LIST -> filterNameList(id, p, pdu, toDownstream, toUpstream);
            case DATA_SET_ATTRIBUTES -> {
                pending.remove(id, p);
                filterDataSet(id, pdu, toDownstream);
            }
        }
    }

    private void filterNameList(
            long id, Pending p, byte[] pdu, MmsPduSink toDownstream, MmsPduSink toUpstream)
            throws IOException {
        Optional<NameListResponse> decoded = MmsCodec.decodeNameListResponse(pdu);
        Optional<byte[]> continuation = Optional.empty();
        if (decoded.isPresent()) {
            continuation = nameListContinuation(p, decoded.get());
        }
        if (continuation.isPresent()) {
            // An empty page with moreFollows would leave the client without a continueAfter name.
            // Continue upstream ourselves, behind the last name the IED returned.
            Pending next =
                    new Pending(
                            p.service(),
                            p.filter(),
                            continuation.get(),
                            p.domainId(),
                            p.objectClass());
            if (pending.replace(id, p, next)) {
                toUpstream.send(continuation.get());
            }
            return;
        }
        pending.remove(id, p);
        if (decoded.isEmpty()) {
            log.warn(
                    "[BLOCKED] ip={} GetNameList response could not be decoded for filtering",
                    sourceIp);
            toDownstream.send(MmsCodec.serviceErrorDenied(id, "response could not be filtered"));
            return;
        }
        NameListResponse response = decoded.get();
        List<String> kept = visibleNames(p, response);
        if (kept.size() == response.names().size()) {
            toDownstream.send(pdu); // nothing hidden: byte-identical
            return;
        }
        log.debug(
                "[FILTERED] ip={} GetNameList {}: {} of {} names hidden",
                sourceIp,
                p.domainId(),
                response.names().size() - kept.size(),
                response.names().size());
        if (kept.isEmpty() && response.moreFollows() && !response.names().isEmpty()) {
            // Continuation could not be built (see nameListContinuation): fail closed.
            toDownstream.send(MmsCodec.serviceErrorDenied(id, "response could not be filtered"));
            return;
        }
        toDownstream.send(MmsCodec.nameListResponse(id, kept, response.moreFollows()));
    }

    private List<String> visibleNames(Pending p, NameListResponse response) {
        boolean checkFc = p.objectClass() == MmsCodec.OBJECT_CLASS_NAMED_VARIABLE;
        List<String> kept = new ArrayList<>();
        for (String name : response.names()) {
            if (!readPolicy.isHidden(p.domainId(), name, checkFc)) {
                kept.add(name);
            }
        }
        return kept;
    }

    /** A follow-up request if this page filters down to nothing but more names follow. */
    private Optional<byte[]> nameListContinuation(Pending p, NameListResponse response) {
        if (!response.moreFollows()
                || response.names().isEmpty()
                || !visibleNames(p, response).isEmpty()) {
            return Optional.empty();
        }
        String last = response.names().get(response.names().size() - 1);
        return MmsCodec.nameListContinuation(p.request(), last);
    }

    private void filterDataSet(long id, byte[] pdu, MmsPduSink toDownstream) throws IOException {
        Optional<List<Variable>> members = MmsCodec.decodeDataSetMembers(pdu);
        if (members.isEmpty()) {
            log.warn(
                    "[BLOCKED] ip={} data set response could not be decoded for filtering",
                    sourceIp);
            toDownstream.send(MmsCodec.serviceErrorDenied(id, "response could not be filtered"));
            return;
        }
        for (Variable member : members.get()) {
            if (member.domainId() == null
                    || readPolicy.isHidden(member.domainId(), member.itemId())) {
                log.warn(
                        "[FILTERED] ip={} data set with hidden member replaced by error", sourceIp);
                toDownstream.send(MmsCodec.serviceErrorNonExistent(id, "object non-existent"));
                return;
            }
        }
        toDownstream.send(pdu);
    }

    // --- Helpers ---

    /** Runs the rule pipeline; returns null when allowed, else the denial reason. */
    private String evaluate(String key, String kind, double value, RuleEngine.Check check) {
        WriteRequest request = new WriteRequest(PROTOCOL, key, value, sourceIp, Instant.now());
        RuleResult result = pipeline.process(request, check);
        String shown = Double.isNaN(value) ? "-" : ValueRangeRule.format(value);
        if (!result.allowed()) {
            log.warn(
                    "[BLOCKED] ip={} {} {} value={} reason={}",
                    sourceIp,
                    kind,
                    key,
                    shown,
                    result.reason());
            return result.reason() != null ? result.reason() : "denied by rule";
        }
        log.info("[ALLOWED] ip={} {} {} value={}", sourceIp, kind, key, shown);
        return null;
    }

    private ItemCheck deniedItem(String reason) {
        return ItemCheck.denied(blocked(reason));
    }

    private ItemCheck hiddenItem(String reason) {
        return ItemCheck.hidden(blocked(reason));
    }

    private String blocked(String reason) {
        log.warn("[BLOCKED] ip={} {}", sourceIp, reason);
        return reason;
    }
}
