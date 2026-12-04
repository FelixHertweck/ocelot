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
  proxy" no longer holds. Whether `protection-relay-simulator` moves to `ctlModel` 4 is a separate
  decision (open).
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
- `WriteRequest.value` is a `double`; Modbus behaviour is unchanged. Rate limiting for multi-item
  writes needed a new `RuleEngine.Check.RATE_LIMIT_ONLY` and `RequestPipeline.processRateLimit`.
- Downstream peer IP is read reflectively from the private `tConnection.socket` of
  `AcseAssociation` (pinned 1.9.0); `"unknown"` if that fails.
- `MmsPduInterceptor.forSession(peer)` gives per-session state; `onUpstreamPdu` got a three-argument
  variant with a sink towards the IED (needed for the proxy's own GetNameList continuation).

**Control policy (3.1)**
- FC and control attribute names (`CO`, `SBO`, `Oper`, `SBOw`, `Cancel`, `BR`, `RP`) and Logical
  Node/Logical Device names in the read policy are compared case-insensitively. Rule-key lookup stays
  case-sensitive (a mismatching key is simply not configured: default deny). Any read below
  `LN$CO$DO$SBO` (any depth) is a Select.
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
  Other GetNameList forms (VMD/AA scope for variables, journals, other classes) are denied when any
  filtering is configured. A filtered page that becomes empty while `moreFollows` is set is
  continued by the proxy itself (same invokeID, `continueAfter` = last IED name); otherwise
  `continueAfter` of the client stays valid because it is a name the client saw.
- Data sets with hidden or unreadable members are answered with an `object-non-existent` error
  instead of being filtered: a silently shortened member list would misalign report values.
  Consequence: `iec61850bean`'s `retrieveModel()` fails against an IED with such a data set.
- Reading a data set by name (Read via `variableListName`) stays denied; DefineNamedVariableList
  members must be readable.
- Correlation state (invokeID to request info) lives in a `ConcurrentHashMap` per session, filled by
  the downstream pump thread before the request is forwarded, removed by the upstream pump thread on
  response/error, capped at 1024 entries. A request reusing an invokeID that is still outstanding
  is refused (review fix: otherwise a client could send GetNameList and a second request with the
  same invokeID, dropping the correlation entry so the IED's name list reached it unfiltered). A
  GetNameList continuation replaces the entry atomically instead of removing and re-adding it.
- Known leak (unchanged from section 3.3): pre-configured data sets with hidden members reach the
  client through reports when `allow_reports` is on. GetVariableAccessAttributes on a visible LN
  returns the IED's full type description (also of unreadable FCs); only values are blocked.

**Tests and cleanup (Phase 4)**
- Removed: `Iec61850ProxyServer`, `RuleEnforcingServerListener`, `Iec61850ControlModelNormalizer`,
  `Iec61850ModelFilter`, `Iec61850Upstream`, `Iec61850RequestAdapter`, their tests,
  `Iec61850ProxyIntegrationTest` and `src/main/java/com/beanit` (split-package bridge).
  `NoOpClientEventListener` moved to test sources.
- `ctlModel` 3/4 pass-through, RCB writes and file/data set responses of a real IED are covered by
  unit tests on encoded PDUs only (the fake IED has no enhanced security, no report control blocks
  and no file system). Manual validation against the physical SIPROTEC remains open.
- Open: whether `protection-relay-simulator` moves to `ctlModel` 4 (not changed here).
