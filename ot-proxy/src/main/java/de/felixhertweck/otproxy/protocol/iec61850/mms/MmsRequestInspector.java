package de.felixhertweck.otproxy.protocol.iec61850.mms;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.concurrent.ConcurrentHashMap;

import de.felixhertweck.otproxy.config.Iec61850ServicesConfig;
import de.felixhertweck.otproxy.config.RulesConfig;
import de.felixhertweck.otproxy.core.model.RuleResult;
import de.felixhertweck.otproxy.core.model.WriteRequest;
import de.felixhertweck.otproxy.core.pipeline.RequestPipeline;
import de.felixhertweck.otproxy.core.rules.RuleEngine;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsCodec.ConfirmedRequest;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsCodec.NameListQuery;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsCodec.NameListResponse;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsCodec.Pdu;
import de.felixhertweck.otproxy.protocol.iec61850.mms.MmsCodec.Scope;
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
 * (a data set with hidden members is replaced by an error). These are recognised through a
 * per-session map invokeID to request info, filled by the downstream pump thread before the request
 * is forwarded and drained by the upstream pump thread.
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

    /** Upper bound on requests awaiting a response that needs filtering. */
    private static final int MAX_PENDING = 1024;

    private enum PendingKind {
        NAME_LIST,
        DATA_SET_ATTRIBUTES
    }

    /** What the upstream pump needs to know to filter the response to one request. */
    private record Pending(PendingKind kind, byte[] request, String domainId, long objectClass) {}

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
                "unknown");
    }

    private MmsRequestInspector(
            RequestPipeline pipeline,
            MmsReadPolicy readPolicy,
            Iec61850ServicesConfig services,
            String sourceIp) {
        this.pipeline = pipeline;
        this.readPolicy = readPolicy;
        this.services = services;
        this.sourceIp = sourceIp;
    }

    @Override
    public MmsPduInterceptor forSession(String peerAddress) {
        return new MmsRequestInspector(pipeline, readPolicy, services, peerAddress);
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
            // Reusing an invokeID whose response is still awaited would let that response bypass
            // filtering (it is correlated by invokeID), so such a request is refused outright.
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
            case IDENTIFY, STATUS -> toUpstream.send(pdu);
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
                    toUpstream.send(pdu);
                }
            }
            case GET_NAMED_VARIABLE_LIST_ATTRIBUTES ->
                    dataSetAttributes(request, pdu, toUpstream, toDownstream);
            case DEFINE_NAMED_VARIABLE_LIST -> {
                String denial = checkDefine(request);
                if (denial == null) {
                    toUpstream.send(pdu);
                } else {
                    toDownstream.send(deny(id, denial));
                }
            }
            case DELETE_NAMED_VARIABLE_LIST -> {
                if (services.isAllowDynamicDatasets()) {
                    log.info("[ALLOWED] ip={} DeleteNamedVariableList", sourceIp);
                    toUpstream.send(pdu);
                } else {
                    toDownstream.send(deny(id, "DeleteNamedVariableList not permitted"));
                }
            }
            case FILE_OPEN, FILE_READ, FILE_CLOSE, FILE_DIRECTORY -> {
                if (services.isAllowFiles()) {
                    log.info("[ALLOWED] ip={} {}", sourceIp, request.service());
                    toUpstream.send(pdu);
                } else {
                    toDownstream.send(deny(id, "file services not permitted"));
                }
            }
            case FILE_DELETE, UNKNOWN ->
                    toDownstream.send(deny(id, "service " + request.service() + " not permitted"));
        }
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
            toUpstream.send(pdu);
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
        String key = ref.dataObjectKey().orElseThrow();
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
        if (readPolicy.isLnHidden(ref.domainId(), ref.ln())) {
            return hiddenItem("read of " + name + ": object non-existent (hidden logical node)");
        }
        if (!readPolicy.isFcReadable(ref.fc())) {
            return hiddenItem("read of " + name + ": functional constraint not readable");
        }
        boolean co = FC_CO.equalsIgnoreCase(ref.fc());
        if (ref.fc() == null || (co && ref.path().size() <= 1)) {
            // Structural read (LN, LN$CO, LN$CO$DO) would return SBO without naming it.
            return deniedItem(
                    "read of " + variable.itemId() + " would implicitly select (contains SBO)");
        }
        if (co && ref.path().size() >= 2 && SBO.equalsIgnoreCase(ref.path().get(1))) {
            String key = ref.dataObjectKey().orElseThrow();
            String denial = evaluate(key, "Select", Double.NaN, RuleEngine.Check.WHITELIST_ONLY);
            return denial == null ? ItemCheck.OK : ItemCheck.denied(denial);
        }
        rateKeys.add(ref.dataObjectKey().orElse(ref.domainId() + "/" + ref.ln()));
        log.debug("[ALLOWED] ip={} read {}", sourceIp, name);
        return ItemCheck.OK;
    }

    // --- Name lists and data sets ---

    private void nameList(
            ConfirmedRequest request, byte[] pdu, MmsPduSink toUpstream, MmsPduSink toDownstream)
            throws IOException {
        NameListQuery q = request.nameList();
        if (!readPolicy.filters()) {
            toUpstream.send(pdu);
            return;
        }
        boolean variables =
                q.objectClass() == MmsCodec.OBJECT_CLASS_NAMED_VARIABLE
                        || q.objectClass() == MmsCodec.OBJECT_CLASS_NAMED_VARIABLE_LIST;
        if (q.objectClass() == MmsCodec.OBJECT_CLASS_DOMAIN && q.scope() == Scope.VMD) {
            toUpstream.send(pdu); // logical device list: every device has LLN0, never filtered
        } else if (variables && q.scope() == Scope.DOMAIN && q.domainId() != null) {
            if (!register(request.invokeId(), PendingKind.NAME_LIST, pdu, q)) {
                toDownstream.send(deny(request.invokeId(), "too many outstanding requests"));
                return;
            }
            toUpstream.send(pdu);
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
        if (readPolicy.filters() && !register(id, PendingKind.DATA_SET_ATTRIBUTES, pdu, null)) {
            toDownstream.send(deny(id, "too many outstanding requests"));
            return;
        }
        toUpstream.send(pdu);
    }

    private String checkDefine(ConfirmedRequest request) {
        if (!services.isAllowDynamicDatasets()) {
            return "DefineNamedVariableList not permitted";
        }
        if (request.variables().isEmpty()) {
            return "DefineNamedVariableList without members";
        }
        for (Variable member : request.variables()) {
            if (member.domainId() == null || member.alternateAccess()) {
                return "DefineNamedVariableList: unsupported member addressing form";
            }
            if (readPolicy.isHidden(member.domainId(), member.itemId())) {
                return "DefineNamedVariableList: member "
                        + member.domainId()
                        + "/"
                        + member.itemId()
                        + " is not readable";
            }
        }
        log.info("[ALLOWED] ip={} DefineNamedVariableList", sourceIp);
        return null;
    }

    private boolean register(long invokeId, PendingKind kind, byte[] request, NameListQuery q) {
        if (pending.size() >= MAX_PENDING) {
            return false;
        }
        Pending entry =
                new Pending(
                        kind,
                        request,
                        q != null ? q.domainId() : null,
                        q != null ? q.objectClass() : -1);
        return pending.putIfAbsent(invokeId, entry) == null;
    }

    // =====================================================================
    // Upstream (IED -> client)
    // =====================================================================

    @Override
    public void onUpstreamPdu(byte[] pdu, MmsPduSink toDownstream, MmsPduSink toUpstream)
            throws IOException {
        UpstreamHeader header = MmsCodec.peekUpstream(pdu);
        if (header.kind() == UpstreamKind.OTHER) {
            // InformationReports, LastApplError, CommandTermination, Reject, ...: unchanged.
            toDownstream.send(pdu);
            return;
        }
        if (header.invokeId().isEmpty()) {
            if (pending.isEmpty()) {
                toDownstream.send(pdu);
            } else {
                log.warn(
                        "[BLOCKED] ip={} upstream response without readable invokeID dropped",
                        sourceIp);
            }
            return;
        }
        long id = header.invokeId().getAsLong();
        // The entry stays registered until the final answer is sent, so the invokeID cannot be
        // reused by the client in between (see onDownstreamPdu); a GetNameList continuation
        // replaces it atomically instead of removing and re-adding it.
        Pending p = pending.get(id);
        if (p == null) {
            toDownstream.send(pdu);
            return;
        }
        if (header.kind() == UpstreamKind.CONFIRMED_ERROR) {
            pending.remove(id, p);
            toDownstream.send(pdu);
            return;
        }
        switch (p.kind()) {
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
            Pending next = new Pending(p.kind(), continuation.get(), p.domainId(), p.objectClass());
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
        if (!result.allowed()) {
            log.warn(
                    "[BLOCKED] ip={} {} {} value={} reason={}",
                    sourceIp,
                    kind,
                    key,
                    value,
                    result.reason());
            return result.reason() != null ? result.reason() : "denied by rule";
        }
        log.info("[ALLOWED] ip={} {} {} value={}", sourceIp, kind, key, value);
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
