# ADR: IEC 61850 Proxy as MMS-Level Pass-Through

**Date:** December 4, 2026
**Status:** Proposed
**Context Area:** OT Proxy, IEC 61850, Control Security

> **Revision (December 5, 2026).** The proxy checks **requests only and never modifies IED
> responses.** Hiding the IED's structure (Logical Nodes and functional constraints in name lists,
> data set definitions) is dropped. It needed response correlation, re-encoding, proxy-side paging
> and an RCB `DatSet` read-then-write check, and caused most of the complexity and review findings.
> No scenario uses it: the phase 3a/3b/3c configs use read default `ALLOW`, and phase 2a names every
> data-carrying Logical Node with `allow_read`. Reads are now allowed or denied on the request
> alone; sections 3.2, 3.3, 4 and 6 describe the result.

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
           everything from the IED (responses, reports, CommandTermination,
           LastApplError) → forwarded unchanged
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

### 3.2 Reads (Logical Node granularity, request side only)

A Read of an item is allowed if its Logical Node is readable, then it goes through the read rate
limit (`RuleEngine.evaluateRead`, per data object, or per LN if the item names none).

- Read default `ALLOW`: every Logical Node is readable.
- Read default `DENY` (also when unset): `allow_read` on `LD/LN.DO` makes the **Logical Node**
  `LD/LN` readable; `LLN0` and `LPHD[0-9]*` always are.
- A read of any other Logical Node is denied with `DataAccessError object-non-existent` (10).
- Reads in FC `CO` are judged by the control rules, not the read policy: exactly `LN$CO$DO$SBO` is a
  Select (3.1); every other `CO` read and every structural read (`LN`, `LN$CO`, `LN$CO$DO`, which
  would return `SBO` and select implicitly) is denied with `object-access-denied` (3).
- Read via a named variable list (data set): allowed if the read default is `ALLOW`, denied
  (ServiceError access 3) if it is `DENY`, because the members are unknown to the proxy.
- A multi-item read is denied as a whole if any item is denied; the read rate limit is applied last.
- Per-DO filtering inside a Logical Node is out of scope.

Because nothing in a response is changed, a control object needs `allow_read: true` if its client
reads `ctlModel` first (libiec61850 `ControlObjectClient_create` reads `LN$CF$DO$ctlModel`); Select
and Operate need only `allow_write`.

### 3.3 Other services (plain switches)

| Service | Policy |
|---|---|
| Identify, Status, GetNameList (incl. `continueAfter`), GetVariableAccessAttributes, GetNamedVariableListAttributes | always forwarded, requests and answers unchanged |
| Write to RCB attributes (FC BR/RP), i.e. enabling reports | `allow_reports` (default false), the whole RCB, no `DatSet` special case |
| DefineNamedVariableList / DeleteNamedVariableList | `allow_dynamic_datasets` (default false); a Define with a member in FC `CO` or a structural member without an FC is denied, because every read of that data set would select implicitly |
| File services (FileDirectory/Open/Read/Close) | `allow_files` (default false); FileDelete is always denied |
| ReadJournal / journal services, anything else / unknown | denied |

**Known leak:** structure is not hidden, and with `allow_reports` the values of every data set member
reach the client, readable or not. Report writes are therefore denied by default.

## 4. Consequences

- Removed: model mirror, 1 s polling, `Iec61850ControlModelNormalizer`,
  `com.beanit.iec61850bean.ProxyControlModelSupport` (split package), `Iec61850ModelFilter`,
  `RuleEnforcingServerListener`, the `ServerSap`-based `Iec61850ProxyServer`.
- Downstream clients see the **real** device: real `ctlModel`, SBOw, `operTm`, CommandTermination,
  `LastApplError`, real reports, real names and types.
- The proxy holds no per-request state: no invokeID correlation, no response handling.
- The parity assumption "simulator (`ctlModel` 2) looks the same as the physical IED through the
  proxy" no longer holds. Decided: `protection-relay-simulator` stays at `ctlModel` 2. Its
  `iec61850bean` `ServerSap` cannot serve `ctlModel` 3/4 (no SBOw, Cancel or CommandTermination),
  and the proxy needs no setting for it: the IED's own `ctlModel` applies.
- Identify is forwarded unchanged, so clients see the real vendor, model and revision of the IED.
  This is accepted (decided): the proxy is transparent, not a disguise.
- The IED's structure is visible to every client, including Logical Nodes it may not read.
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
- Integration tests: read of a non-readable LN denied, file and dataset services denied by default.

### Phase 4 — Cleanup + docs
- Delete the classes listed in section 4 and their tests; remove `src/main/java/com/beanit`.
- Update `ot-proxy/README.md` (replace "Enhanced-security control normalization" and IEC
  limitations), `config/phase-2a/proxy-config.yml` comments, `config/phase-2a/README.md`
  ("terminating proxy" wording). Do **not** change the simulator's `ctlModel`; list it as open.

### Review
- Final review by the main agent: security of the fail-closed parser (bypass via alternate
  addressing forms), concurrency/teardown, test coverage, docs.

## 6. Implementation notes

Status stays **Proposed**. How the policy above is implemented:

**Structure**
- `MmsPassthroughProxy` accepts associations, opens one upstream association per client (using the
  client's Initiate-Request, so negotiated parameters come from the IED) and starts an `MmsSession`.
  `MmsSession` runs two pump threads: client PDUs pass through the `MmsPduInterceptor`
  (`MmsRequestInspector`), IED PDUs are forwarded unchanged. A Conclude response ends the session.
- `MmsCodec` is the only class that imports `internal.mms.asn1`. It decodes requests strictly and
  encodes the few PDUs the proxy generates (denial responses, Reject). The pom declares `asn1bean`
  1.12.0 explicitly (iec61850bean pulls it in runtime-only).
- Upstream ACSE parameters (selectors, AP titles, AE qualifiers) are configurable under
  `proxy.upstream`; defaults are the former hard-coded values.
- `MmsReadPolicy` answers one question: may this Logical Node be read (3.2).
- Rule keys are `LD/LN.DO`, resolved case-insensitively to the configured spelling before the rule
  engine is called (otherwise `xcbr1$CO$pos$Oper` would miss the rule of `XCBR1.Pos` under
  `default_action.write: ALLOW`); on references that differ only in case the first one wins.
  `WriteRequest.value` is a `double`; Modbus is unchanged.

**Strict request decoding (fail-closed)**
- A request only counts as decoded if re-encoding the object tree yields the received bytes;
  anything else (unknown fields, trailing bytes, indefinite or non-minimal lengths) is
  `Undecodable` and denied. The single tolerated difference is a BOOLEAN TRUE sent as `FF` (DER, as
  libiec61850 sends it) instead of `01`, accepted only at the content octet of a one-octet
  primitive with a BOOLEAN tag (`80`, `81`, `83`, `8C`); the original bytes are forwarded.
- Every MMS Identifier in a request must match `[A-Za-z0-9_$]+` (also in forwarded services, e.g.
  `continueAfter`), so a C-based IED that stops at NUL cannot judge a name differently than the
  proxy.
- invokeIDs must be canonical Unsigned32 (`0..2^32-1`, minimal BER; `02 01 FF` is -1, not 255);
  otherwise the request is answered with a Reject (`invalid-invokeID`, no originalInvokeID) and not
  forwarded. Data `unsigned` ctlVal must be in `0..2^32-1`, `integer` at most 64 bit; otherwise the
  ctlVal counts as undecodable and the control is denied.
- Identify and Status are not in the generated codec; they are recognised by their exact minimal
  shape. Unknown services are denied. A denied request is answered with the same invokeID: a
  Write/Read response with a `DataAccessError` per item (3, or 10 for a non-readable LN), or a
  Confirmed-Error (class `access`, 3) where there is no item list.

**Control policy (3.1)**
- FC and control attribute names are compared case-insensitively. The only permitted read in FC
  `CO` is exactly `LN$CO$DO$SBO`; writes reach a control only through `LN$CO$DO$Oper|SBOw|Cancel`
  (sub-data-object paths have no rule key and are denied).
- Multi-item writes run in two passes: whitelist and value range for every item first, the write
  rate limit for the `Oper` items only if all passed (a denied request consumes nothing).
- Data sets: `DefineNamedVariableList` members must be domain-specific, parseable, without
  alternate access, with an FC other than `CO`. Nothing else is checked.

**Sessions and connection handling**
- `proxy.listen.max_sessions` (default 8) caps concurrent sessions; an over-cap client is closed
  before an upstream association is opened. The downstream peer IP is read reflectively from the
  private `tConnection.socket` of `AcseAssociation` (pinned 1.9.0, `AcseSockets`); it is `unknown`
  if that fails, and the connection is then served anyway.
- Pre-association connections: josistack's `ServerTSap` defaults are `messageTimeout = 0` and
  `maxConnections = 100`, so a client that completes COTP and never sends the AARQ would hold a
  transport slot forever. Before listening the proxy sets the message timeout and the message
  fragment timeout (which bounds the wait for the COTP CR, default 60 s) to 10 s (constant) and
  `maxConnections` to `max_sessions + 4`; `handleConnection` resets the message timeout to 0
  after `accept()`.
- There is no idle timeout and no per-IP limit: sessions may be quiet (report subscriptions), and
  the testbed's clients share one IP.
- `MmsSession.close()` never interleaves bytes and never blocks indefinitely: per side, the
  transport disconnect is sent only if the send lock can be taken (`tryLock`), bounded by a guard
  that closes the raw socket after 1 s; then the socket is closed hard and the association
  released. `start()` after `close()` spawns nothing.

**Tests**
- Unit tests on hand-built PDUs cover every row of 3.1 to 3.3; integration tests run an
  `iec61850bean` client through the proxy against a fake IED (operate, select, denied control,
  read policy, data sets, reports, session cap, silent transport connection).
- `ctlModel` 3/4 pass-through, BRCB writes and file/data set answers of a real IED are covered by
  unit tests on encoded PDUs only. Manual validation against the physical SIPROTEC (and a
  libiec61850 client) remains open, as does whether `protection-relay-simulator` moves to
  `ctlModel` 4.
