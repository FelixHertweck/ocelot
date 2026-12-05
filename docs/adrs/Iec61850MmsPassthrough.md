# ADR: IEC 61850 Proxy as MMS-Level Pass-Through

**Date:** December 4, 2026
**Status:** Proposed
**Context Area:** OT Proxy, IEC 61850, Control Security

## 1. Context and Problem Statement

The current IEC 61850 proxy (`ot-proxy/src/main/java/de/felixhertweck/otproxy/protocol/iec61850/`)
is a *terminating* proxy: it mirrors the upstream IED model once at startup, serves that copy with
its own `iec61850bean` `ServerSap`, polls ST/MX values every second, and re-originates control
commands upstream. Because `iec61850bean`'s `ServerEventListener` only surfaces `write()`, almost
nothing is actually proxied:

- **Select is terminated locally.** A downstream read of `SBO` reserves the object in the proxy's
  own server; the IED never sees it. The real Select (and, for `ctlModel` 4, SelectWithValue) is
  only issued back-to-back with Operate after the downstream Operate arrives.
- **Enhanced security is faked.** `Iec61850ControlModelNormalizer` rewrites `ctlModel` 4→2 / 3→1,
  removes `SBOw` / `Oper.operTm` and injects `SBO` via a split-package bridge
  (`com.beanit.iec61850bean.ProxyControlModelSupport`).
- **CommandTermination and `LastApplError` are lost**; downstream success only means "IED accepted".
- **Control parameters are synthesised** (`ctlNum`, `T`, `origin`) instead of the client's.
- **Only boolean `ctlVal`** can be forwarded.
- **Values are polled** (1 s, ST/MX only); CF/SP/SG are frozen at startup; reports are re-generated
  from the mirror, not the IED's own.
- **Source IP** in rule evaluation is hard-coded to `"mms"`.

Requirement: the proxy must **really proxy** IEC 61850 traffic, while keeping the existing
allow/deny policy (`rules.objects[]` with `allow_read`, `allow_write`, `value_range`, rate limits,
`default_action`). The write/control path is the priority and must be clean.

## 2. Decision

Re-implement the IEC 61850 proxy as an **MMS-level pass-through** with an inline policy
enforcement point:

```
Client ──ACSE/MMS──► Proxy ──ACSE/MMS──► IED
                      │
           inspect every confirmed request:
             allowed → forwarded unchanged
             denied  → proxy answers itself with an MMS error; IED never sees it
           responses + unconfirmed PDUs (reports, CommandTermination,
           LastApplError) from the IED → forwarded (subject to read policy)
```

- **One upstream association per downstream association** (1:1 pairing). Selection state lives in
  the IED and belongs to the client that selected.
- Built on public classes already shipped in `iec61850bean` 1.9.0:
  - `com.beanit.josistack.ServerAcseSap` / `AcseAssociationListener` (downstream accept),
  - `com.beanit.josistack.ClientAcseSap` / `AcseAssociation` (upstream associate; `send`/`receive`
    raw MMS PDUs),
  - `com.beanit.iec61850bean.internal.mms.asn1.*` (generated, public BER codec for `MMSpdu`).
    These live in an `internal` package: pin the version and wrap all use behind one codec class.
- **Fail-closed parser:** any request form the inspector does not fully understand is denied.
  Unknown is a missing feature, never a bypass.

## 3. Policy Semantics

### 3.1 Writes / controls (priority)

MMS item names map to IEC references: domain `LD`, item `LN$FC$DO[$DA...]` →
`LD/LN.DO[.DA...]` with functional constraint `FC`. The rule key stays the data object reference
(`LD/LN.DO`), e.g. `SIP1CB1/CSWI1.Pos`, so existing configs keep working.

| MMS request | Meaning | Policy |
|---|---|---|
| Write `LN$CO$DO$Oper` | Operate | `allow_write`, `value_range`, write rate limit |
| Write `LN$CO$DO$SBOw` | SelectWithValue | `allow_write`, `value_range` (ctlVal is in SBOw); **not** counted in the rate limit |
| Read `LN$CO$DO$SBO` | Select (normal security) | `allow_write` |
| Write `LN$CO$DO$Cancel` | Cancel | allowed whenever `allow_write` is true (blocking a cancel never adds safety) |
| Write to any other FC (SP, SG, SE, CF, DC, BR, RP, …) | Settings / RCB config | denied unless explicitly enabled (see 3.3) |
| Write via named variable list, alternateAccess, or any unparsed form | — | **denied** |
| Write with several items | — | denied as a whole if any item is denied |

- `ctlVal` is decoded by its MMS data type (boolean, integer, unsigned, float, bit-string for Dbpos
  where applicable) and passed to the rule engine; `WriteRequest.value` is widened from `int` to a
  type that carries these (e.g. `double` or `Number`); Modbus behaviour must stay identical.
- The real downstream client IP is used as `sourceIp`.
- A denied write is answered locally with a `Write-Response` carrying
  `DataAccessError object-access-denied` per item, same `invokeID`. Optionally (nice-to-have) the
  proxy additionally emits a `LastApplError` InformationReport like an IED would.

### 3.2 Reads (Logical Node + FC granularity)

Granularity stays at Logical Node level, as today in `Iec61850ModelFilter`, extended by functional
constraint (FC is part of the MMS item name, so this is cheap):

- `allow_read` on `LD/LN.DO` grants read on that **Logical Node** (`LD/LN`), as today.
  LLN0 and LPHD are always readable (as today).
- Read / GetVariableAccessAttributes on a hidden LN → denied locally.
- GetNameList responses are filtered so hidden LNs are not enumerable (keep `moreFollows` paging
  consistent).
- Read rate limit (`RuleEngine.evaluateRead`) keeps working per target.
- Per-DO filtering inside an LN is **out of scope** (would require response rewriting with type
  knowledge).
- When `default_action.read` is not `DENY`, reads are not filtered (as today).

### 3.3 Other services (default deny, configurable)

New optional config block `rules.iec61850_services` (names may be refined during implementation):

| Service | Default |
|---|---|
| Identify, Status, GetNameList, GetVariableAccessAttributes, Read (subject to 3.2), GetNamedVariableListAttributes | allow |
| Write to RCB attributes (FC BR/RP), i.e. enabling reports | deny unless `allow_reports: true` |
| DefineNamedVariableList / DeleteNamedVariableList | deny unless `allow_dynamic_datasets: true` |
| File services (FileDirectory/Open/Read/Close/Delete) | deny unless `allow_files: true` |
| ReadJournal / journal services | deny |
| Anything else / unknown | deny |

**Known leak channel:** pre-configured data sets in the IED may contain members of hidden LNs;
with reports allowed, their values reach the client. Documented limitation; RCB writes are
therefore deny-by-default.

## 4. Consequences

- Removed: model mirror, 1 s polling, `Iec61850ControlModelNormalizer`,
  `com.beanit.iec61850bean.ProxyControlModelSupport` (split package), `Iec61850ModelFilter`,
  `RuleEnforcingServerListener`, the `ServerSap`-based `Iec61850ProxyServer`.
- Downstream clients see the **real** device: real `ctlModel`, SBOw, `operTm`, CommandTermination,
  `LastApplError`, real reports.
- The parity assumption "simulator (`ctlModel` 2) looks the same as the physical IED through the
  proxy" no longer holds. Decided: `protection-relay-simulator` stays at `ctlModel` 2. Its
  `iec61850bean` `ServerSap` cannot serve `ctlModel` 3/4 (no SBOw, Cancel or CommandTermination),
  and the proxy needs no setting for it: the IED's own `ctlModel` applies.
- Identify is forwarded unchanged, so clients see the real vendor, model and revision of the IED.
  This is accepted (decided): the proxy is transparent, not a disguise.
- Test limitation: the fake IED in tests is an `iec61850bean` `ServerSap`, which supports only
  `ctlModel` 1/2. Enhanced-security (`ctlModel` 4) pass-through is covered by inspector unit tests
  on encoded PDUs and must be validated manually against the physical SIPROTEC (or a libiec61850
  server, e.g. via `pyiec61850` already used in `config/phase-3a`).

## 5. Implementation Plan

Branch: `feat/iec61850-mms-passthrough`. Build/test: `cd ot-proxy && mvn -q verify`
(Spotless is part of the build; run `mvn spotless:apply` before verifying).

### Phase 1 — Spike: transparent pass-through, no inspection
- New package `de.felixhertweck.otproxy.protocol.iec61850.mms` (or similar).
- `MmsPassthroughProxy`: listens with `ServerAcseSap`; on `connectionIndication(assoc, psdu)`
  opens an upstream association with `ClientAcseSap.associate(..., psdu)` (forwarding the client's
  MMS Initiate-Request), then `assoc.accept(upstream.getAssociateResponseAPdu())`.
- Per pair: two pump threads (down→up, up→down), one shared lock for writes towards the client.
  Clean teardown on Conclude/Abort/IOException on either side.
- Old implementation stays untouched in this phase; `Main` is not switched yet.
- Integration test against the fake IED (`test-relay.icd`): `retrieveModel`, `getAllDataValues`,
  direct Operate on `XCBR1.Pos` reaches the IED through the proxy, and the iec61850bean client
  observes no difference vs. a direct connection.
- Exit criterion: green test proving the association/PDU pass-through works.

### Phase 2 — Codec + write/control inspection
- `MmsCodec` wrapping `internal.mms.asn1` (decode/encode `MMSpdu`).
- `MmsReferenceMapper`: (domain, item) ↔ (`LD/LN.DO[.DA]`, FC).
- `MmsRequestInspector`: implements 3.1 (fail-closed), builds local error responses.
- Widen `WriteRequest.value`; adapt rules (`ValueRangeRule` etc.) without changing Modbus behaviour.
- Wire into `Main` (`protocol: iec61850`) replacing the old server.
- Tests: unit tests per table row of 3.1 on hand-built PDUs (incl. SBOw, Cancel, multi-item,
  alternateAccess, named variable list → denied); integration tests: allowed Operate reaches fake
  IED, denied Operate never reaches it, Select (`ctlModel` 2) round trip through proxy with the
  selection held by the IED.

### Phase 3 — Read and service policy + config
- Implement 3.2 and 3.3, config block, `ConfigLoader` + tests.
- Integration tests: hidden LN not in `retrieveModel`/GetNameList, read on hidden LN denied, file
  and dataset services denied by default.

### Phase 4 — Cleanup + docs
- Delete the classes listed in section 4 and their tests; remove `src/main/java/com/beanit`.
- Update `ot-proxy/README.md` (replace "Enhanced-security control normalization" and IEC
  limitations), `config/phase-2a/proxy-config.yml` comments, `config/phase-2a/README.md`
  ("terminating proxy" wording). Do **not** change the simulator's `ctlModel`; list it as open.

### Review
- Final review by the main agent: security of the fail-closed parser (bypass via alternate
  addressing forms), concurrency/teardown, test coverage, docs.

## 6. Implementation notes (Phases 1-4)

Status stays **Proposed**. Deviations and decisions taken while implementing the plan above:

**Structure**
- `MmsCodec` is the only class that imports `internal.mms.asn1`. It decodes strictly: a PDU only
  counts as decoded if re-encoding the object tree yields the received bytes; everything else is
  `Undecodable` and denied. The pom declares `asn1bean` 1.12.0 explicitly (iec61850bean pulls it in
  runtime-only).
- Single tolerated difference (review fix, interop with libiec61850/DER encoders): the content
  octet of a BOOLEAN that is `FF` on the wire and `01` in the re-encoding (`BerBoolean` decodes
  any non-zero octet as true). The tolerated encodings of TRUE are exactly `01` (canonical) and
  `FF` (DER); other non-zero octets (`80`, `02`, ...) are undecodable (second review: a receiver
  might not read them as TRUE). The original is walked as a BER TLV tree; a difference is
  accepted only at the content octet of a primitive, one-octet-length TLV with one of the MMS
  BOOLEAN tags (`80`, `81`, `83`, `8C`); every other octet must be equal. The other types using
  those tags re-encode one-octet content unchanged, so nothing else can hide behind it. The
  original bytes are forwarded.
- Every MMS Identifier in a request (domain, item, data set names, `continueAfter`,
  DeleteNamedVariableList `domainName`) must match `[A-Za-z0-9_$]+` (ISO 9506 character set);
  otherwise the request is undecodable and denied. `MmsReferenceMapper.fromMms` applies the same
  check, so IED names outside the set are treated as hidden. Reason: a C-based IED stops at NUL,
  so `XCBR1$CO$Pos$SBO\0` or `LLN0\0$ST$Mod` would be judged differently by proxy and IED.
- invokeIDs are Unsigned32 in one canonical representation in both directions: a request is only
  decoded if its invokeID is in `0..2^32-1` (minimal BER; `02 01 FF` is -1, not 255); otherwise
  it is answered with a Reject (`confirmed-requestPDU invalid-invokeID`, no originalInvokeID) and
  never forwarded. Upstream invokeIDs are read with the same rule; a non-canonical one matches no
  request. Unsigned values that reach the policy are checked the same way: Data `unsigned` must be
  in `0..2^32-1` (`86 01 FF` is -1 in BER but 255 for the IED) and Data `integer` at most 64 bit,
  else the ctlVal counts as undecodable; GetNameList objectClass and DeleteNamedVariableList scope
  outside `0..2^31-1` become "unknown" and are denied.
- `WriteRequest.value` is a `double`; Modbus behaviour is unchanged. Rate limiting for multi-item
  writes needed a new `RuleEngine.Check.RATE_LIMIT_ONLY` and `RequestPipeline.processRateLimit`.
  `FULL` and `RATE_LIMIT_ONLY` share one `RateLimitRule` instance (review fix: two instances had
  independent windows, so mixing the modes doubled the limit). The VIOLATION log prints integral
  values without `.0` and omits `value=` for valueless requests (NaN: Select, Cancel).
- Downstream peer IP is read reflectively from the private `tConnection.socket` of
  `AcseAssociation` (pinned 1.9.0); `"unknown"` if that fails.
- `MmsPduInterceptor.forSession(peer)` gives per-session state; `onUpstreamPdu` got a three-argument
  variant with a sink towards the IED (needed for the proxy's own GetNameList continuation and
  RCB `DatSet` check).

**Control policy (3.1)**
- FC and control attribute names (`CO`, `SBO`, `Oper`, `SBOw`, `Cancel`, `BR`, `RP`, `DatSet`)
  and Logical Node/Logical Device names in the read policy are compared case-insensitively. Rule
  keys are resolved case-insensitively to the configured spelling before the rule engine is called
  (review fix: under `default_action.write: ALLOW`, `xcbr1$CO$pos$Oper` used to miss the rule of
  `XCBR1.Pos`); on references that differ only in case the first one wins. Modbus is unaffected.
- The only permitted read in FC `CO` is exactly `LN$CO$DO$SBO` (a Select, judged by
  `allow_write`). Every other CO read is denied: structural reads (`LN$CO`, `LN$CO$DO`), reads of
  `Oper`/`SBOw`/`Cancel`, anything below `SBO`, and sub-data-object paths
  (`LN$CO$SDO$DO$SBO`, which would select on the IED but have no rule key). The CO check runs
  before Logical Node hiding, so a write-only object (`allow_write` without `allow_read`, LN
  hidden) can be selected; a denied Select in a hidden LN answers `object-non-existent` so that it
  does not reveal the LN. Writes never reach a control through an SDO path either (only
  `LN$CO$DO$Oper|SBOw|Cancel` are control writes).
- Control-object setup for write-only objects (second review): libiec61850's
  `ControlObjectClient_create` (checked in `client_control.c`, v1.5 and master) reads
  `LN$CF$DO$ctlModel` and calls GetVariableAccessAttributes on `LN$CO$DO` before it selects; it
  reads nothing else (`sboTimeout`/`sboClass` are not read, so they stay hidden). Where the read
  policy hides these (hidden LN, or FC `CF` not in `readable_fcs`), exactly the two are allowed if
  the control rule of `LD/LN.DO` allows writing (judged like a Select: `WHITELIST_ONLY`, rule key
  resolved case-insensitively, same Identifier rules): a Read of exactly `LN$CF$DO$ctlModel` (read
  rate limit of the object applies) and GetVariableAccessAttributes of `LN$CO$DO` or a path below
  it. GetVariableAccessAttributes returns the type only; in `iec61850bean`'s server it has no side
  effect (a Select only happens in the Read handler for `SBO`), confirmed by an integration test in
  which another client can still select after the lookup. If the rule denies, the request gets the
  usual hidden-object answer. Everything else of the LN stays hidden, and `ctlModel` of a hidden LN
  cannot become a data set member.
- Multi-item writes are evaluated in two passes: whitelist/value range for every item first, the
  write rate limit for the Oper items only if all passed. Items counted in the second pass before a
  later one is rate-limited stay counted (no rollback).
- Identify and Status are not in the generated codec; they are recognised structurally (exact
  `A0 len 02 n invokeID 82 00` / `80 01 xx` shape) and forwarded unchanged.
- Denied items get `object-access-denied` (3); items in hidden Logical Nodes get
  `object-non-existent` (10). Service errors use class `access` with 3 (denied) and 2
  (non-existent), the numbering `iec61850bean`'s client interprets that way.
- Upstream ACSE parameters (transport/presentation/session selectors, AP titles, AE qualifiers) are
  configurable under `proxy.upstream` (hex strings / dotted OIDs); defaults are the former
  hard-coded values.

**Read and service policy (3.2, 3.3)**
- Single config block `rules.iec61850_services` holds `allow_reports`, `allow_dynamic_datasets`,
  `allow_files` and `readable_fcs` (instead of a separate `rules.iec61850` block).
  `readable_fcs` applies regardless of `default_action.read`; Logical Node hiding only for `DENY`
  (semantics of the removed `Iec61850ModelFilter`, minus its fail-open fallback).
- GetNameList (variables and data sets of a domain) is filtered; the logical device list is not.
  A client's `continueAfter` must itself be visible by the rule applied to listed names (LN
  hiding plus `readable_fcs` for named variables, LN only for data set names); a hidden one is
  answered with `object-non-existent` without asking the IED (second review: the IED answers
  existing and non-existing names differently, so forwarding it was an existence oracle for
  hidden names; the answer now depends only on the policy). A legitimate client only continues
  after names it was shown. Page sizes still reflect how many names the IED returned per page
  (hidden names included); that count is not hidden.
  Other GetNameList forms (VMD/AA scope for variables, journals, other classes) are denied when any
  filtering is configured. `moreFollows` is `DEFAULT TRUE`: an absent field counts as true, and a
  re-encoded page always carries it explicitly.
- Always-visible system Logical Nodes are exactly `LLN0` and `LPHD` + optional digits (review fix:
  a prefix match made e.g. `LLN0MMXU1` visible). A filtered page that becomes empty while `moreFollows` is set is
  continued by the proxy itself (same invokeID, `continueAfter` = last IED name, which may be
  hidden; the proxy's own continuation is not subject to the `continueAfter` check); otherwise
  `continueAfter` of the client stays valid because it is a name the client saw. Names are
  decoded and re-encoded as ISO-8859-1 (one char per octet) in both directions, so the
  continuation carries exactly the octets the IED sent (it used to re-encode as UTF-8).
- Data sets with hidden or unreadable members are answered with an `object-non-existent` error
  instead of being filtered: a silently shortened member list would misalign report values.
  Consequence: `iec61850bean`'s `retrieveModel()` fails against an IED with such a data set.
- Reading a data set by name (Read via `variableListName`) stays denied.
- DefineNamedVariableList (with `allow_dynamic_datasets`): every member must pass exactly the
  check of a Read of that item (no whole-LN/structural member, visible LN, readable FC), and FC
  `CO` members are denied altogether (stricter than Read: a member is read on every report/GI, so
  even an `SBO` member would select outside the control rules). The list name must be
  domain-specific in a visible LN or association-specific. DeleteNamedVariableList: only scope
  `specific` (or absent) with at least one name, each domain-specific in a visible LN or
  association-specific; the "delete all" scopes (aa-specific, domain, vmd) and `domainName` are
  denied, as they would delete lists the client cannot see or name.
- With `allow_reports` and active read filtering (`MmsReadPolicy.filters()`), a write of the
  whole RCB structure (which contains `DatSet`) is denied, and `…$BR|RP$<rcb>$DatSet` only passes
  if it leaves the data set unchanged. Otherwise a client could point an RCB at a data set with
  hidden members. Other RCB attributes (`RptEna`, `TrgOps`, `IntgPd`, `GI`, …) stay allowed.
- Unchanged `DatSet` (second review: libiec61850 `setRCBValues` with `RCB_ELEMENT_DATSET` sends a
  multi-item Write including the current `DatSet`, which made enabling reports impossible while
  filtering): a Write whose items all pass and that contains `DatSet` items (VisibleString values
  only) is held back as `DatSetCheck` under the client's invokeID; the proxy sends the IED a Read
  of exactly those `DatSet` variables (as the client named them) with the same invokeID. On a Read
  response with one VisibleString per item that equals the written value, the original Write
  bytes are forwarded unchanged and the entry is replaced atomically by a plain Write entry. The
  comparison is on octets (ISO-8859-1), case-sensitive; the only tolerated difference is `.`
  instead of `$` behind the `LD/` prefix (neither can occur inside an LN or data set name). A
  different or missing LD prefix counts as a change (fail-closed; a case-sensitive IED could hold
  both spellings). Any error, Reject, other service, undecodable response, failed or non-string
  result, or a different value denies the whole Write with the same `object-access-denied` per
  item as before; the IED's PDU is not forwarded. The other items are checked as before; the
  write rate limit of `Oper` items in the same Write is applied once, after a successful check
  (a denied Write consumes nothing). The proxy's own Read does not count against read rate
  limits. Time-of-check/time-of-use: the value written was the current one an instant earlier, so
  at worst an RCB is set back to its own previous data set. Changing `DatSet` to a data set with
  only visible members (possible via a GetNamedVariableListAttributes preflight) is not
  implemented; changed values stay denied.
- Correlation state lives in a `ConcurrentHashMap` per session and holds **every** forwarded
  confirmed request (invokeID to service, filter kind, request bytes), filled by the downstream
  pump thread before the request is forwarded, removed by the upstream pump thread on response,
  error or an upstream Reject carrying the originalInvokeID (the Reject is still forwarded). At
  most 1024 requests may be outstanding; further requests are denied. A request reusing an
  outstanding invokeID is refused (review fix: formerly only GetNameList/data set requests were
  tracked, so a Read with invokeID 7 followed by GetNameList 7 let the Read response consume the
  name-list entry and the real name list reach the client unfiltered). A response must carry the
  service of its request (context tag of ConfirmedServiceResponse); on a mismatch the entry is
  consumed and the client gets a ConfirmedError instead (chosen over closing the session: the
  correlation stays sound because duplicates are impossible, and no data is forwarded). A
  response without an outstanding request, or without a valid invokeID, is dropped. A GetNameList
  continuation replaces the entry atomically instead of removing and re-adding it.
- Known leak (unchanged from section 3.3): pre-configured data sets with hidden members reach the
  client through reports when `allow_reports` is on. GetVariableAccessAttributes on a visible LN
  returns the IED's full type description (also of unreadable FCs); only values are blocked.

**Sessions (review fix)**
- Each session holds an IED association slot, so `proxy.listen` got `max_sessions` (default 8),
  `max_sessions_per_ip` (default 4) and `idle_timeout_seconds` (default 0 = off). A slot is
  reserved for the peer IP before the upstream association is opened; over-cap associations are
  closed without touching the IED. Peers whose IP cannot be read share the key `unknown`.
- If `idle_timeout_seconds` is set, a watchdog closes sessions without any PDU received from
  either side for that long (reports flow IED to client only and count as activity). Second
  review: the default was 600 s, which cut quiet report subscriptions (change-triggered reports
  only, nothing to report); it is now off. Enable it only if every client polls or uses an
  `IntgPd` below the timeout. Negative values and caps below 1 are rejected when the limits are
  built from the configuration (`MmsSessionLimits.from`, at startup), not clamped.
- Pre-association DoS (second review): josistack's `ServerTSap` defaults are `messageTimeout = 0`
  and `maxConnections = 100`; a client that completes COTP CR/CC and never sends the AARQ blocked
  a josistack thread in `listenForCn` forever, never reached `handleConnection` (so neither the
  session caps nor the idle watchdog saw it), and 100 of them locked out every client (josistack
  then accepts sockets but neither serves nor closes them); `stop()` did not close them. Now:
  - `HandshakeGate` is passed to `ServerAcseSap` as its `ServerSocketFactory` (public API). Its
    server socket registers every accepted socket as a pending handshake and closes it at once if
    `max_handshakes` (default 16) or `max_handshakes_per_ip` (default 4) is reached. A pending
    handshake has an absolute deadline of `handshake_timeout_seconds` (default 10) from accept;
    when it expires the socket is closed, which makes josistack's blocked read fail and release
    its slot. This also covers the CR phase (`listenForCR` waits up to the 60 s fragment timeout)
    and clients that trickle bytes. The handshake ends in `handleConnection` (the socket is found
    via the same reflective `tConnection.socket` access; a connection the gate does not know any
    more, e.g. timed out, is dropped) or when the socket is closed.
  - Additionally `serverTSap.setMessageTimeout(handshake timeout)` before listening, so
    `listenForCn` gives up on its own; `handleConnection` still sets 0 on both associations after
    `accept()`. The upstream association is unaffected: it uses its own `ClientAcseSap` with the
    20 s response / 10 s fragment timeouts during `associate`, then 0.
  - josistack `maxConnections` = `max_sessions + 2 × max_handshakes` (sessions, handshakes, and
    the handshake budget again as slack for the window in which a closing connection is released
    by the gate before josistack counts it down). The gate keeps the count below it; it is a
    backstop, and even a socket josistack ignored at its cap is closed by the gate's deadline.
  - `stop()` closes every connection still in the handshake (`HandshakeGate.close()`); josistack's
    `stopListening` only closes the server socket.
- `MmsSession.close()` never interleaves bytes and never blocks indefinitely: per side, the
  transport disconnect (COTP DR) is sent only if the send lock can be taken (`tryLock`, so an
  in-flight send is never waited for), bounded by a guard that closes the raw socket after 1 s;
  then the socket is closed hard (reflection on the pinned `tConnection.socket`, which also makes
  a blocked write fail) and `AcseAssociation.close()` releases the transport. Pump threads are
  published safely; `start()` after `close()` (stop racing with setup) spawns nothing.

**Tests and cleanup (Phase 4)**
- Removed: `Iec61850ProxyServer`, `RuleEnforcingServerListener`, `Iec61850ControlModelNormalizer`,
  `Iec61850ModelFilter`, `Iec61850Upstream`, `Iec61850RequestAdapter`, their tests,
  `Iec61850ProxyIntegrationTest` and `src/main/java/com/beanit` (split-package bridge).
  `NoOpClientEventListener` moved to test sources.
- `ctlModel` 3/4 pass-through, BRCB writes and file/data set responses of a real IED are covered
  by unit tests on encoded PDUs only (the fake IED has no enhanced security, rejects BRCB writes
  and has no file system). The unchanged-`DatSet` check runs against an `iec61850bean` URCB
  (`test-relay-rcb.icd`); libiec61850's multi-item `setRCBValues` Write is covered by unit tests.
  Manual validation against the physical SIPROTEC (and a libiec61850 client) remains open.
- Open: whether `protection-relay-simulator` moves to `ctlModel` 4 (not changed here).
