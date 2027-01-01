# ADR: IEC 61850 Proxy as MMS-Level Pass-Through

**Date:** December 5, 2026
**Status:** Accepted
**Context Area:** OT Proxy, IEC 61850, Control Security

## 1. Context and Problem Statement

The previous IEC 61850 proxy was a *terminating* proxy: it mirrored the upstream IED model once at
startup, served that copy with its own `iec61850bean` `ServerSap`, polled ST/MX values every second
and re-originated control commands upstream. Because `iec61850bean`'s `ServerEventListener` only
surfaces `write()`, almost nothing was actually proxied:

- **Select was terminated locally.** A downstream read of `SBO` reserved the object in the proxy's
  own server; the IED never saw it. The real Select (and, for `ctlModel` 4, SelectWithValue) was
  only issued back-to-back with Operate.
- **Enhanced security was faked.** `ctlModel` 4/3 was rewritten to 2/1, `SBOw` and `Oper.operTm`
  were removed and `SBO` injected through a split-package bridge
  (`com.beanit.iec61850bean.ProxyControlModelSupport`).
- **CommandTermination and `LastApplError` were lost**, control parameters (`ctlNum`, `T`, `origin`)
  were synthesised, and only a boolean `ctlVal` could be forwarded.
- **Values were polled**, CF/SP/SG frozen at startup, and reports re-generated from the mirror.

Requirement: the proxy must **really proxy** IEC 61850 traffic and keep the allow/deny policy
(`rules.objects[]` with `allow_read`, `allow_write`, `value_range`, rate limits, `default_action`).
Controlling writes is the purpose; the OCELOT setup is a testbed for AI attack agents, so the
implementation should stay simple and readable.

## 2. Decision

The IEC 61850 proxy is an **MMS-level pass-through** that checks **requests only**:

```
Client ──ACSE/MMS──► Proxy ──ACSE/MMS──► IED
                      │
           every confirmed request is decoded and checked:
             allowed → forwarded as decoded (re-encoded)
             denied  → answered by the proxy with an MMS error; the IED never sees it
           everything from the IED (responses, reports, CommandTermination,
           LastApplError) → forwarded unchanged
```

- **One upstream association per client association.** Selections, reports and all other state
  live in the IED and belong to the client that created them.
- **IED responses are never modified.** The proxy does not hide the IED's structure (Logical Nodes,
  types, data set definitions); it only decides whether a request may reach the IED. This keeps the
  proxy free of per-request state: no invokeID correlation and no response filtering.
- **Fail-closed parsing.** A request the proxy cannot decode completely is not forwarded. Allowed
  requests are forwarded as the proxy's own re-encoding of what it decoded, so the IED receives
  exactly what was checked. The one exception is opt-in: `proxy.upstream.force_test_flag` sets the
  `Test` flag of forwarded control commands, for a test bench whose IED is in test mode.
- Built on public classes of `iec61850bean` 1.9.0: `ServerAcseSap` / `ClientAcseSap` /
  `AcseAssociation` (josistack) for the associations, and the generated BER codec in
  `com.beanit.iec61850bean.internal.mms.asn1` for `MMSpdu`. The codec lives in an `internal`
  package, so the version is pinned and all use is wrapped in `MmsCodec`. No reflection.

## 3. Policy

MMS item names map to IEC references: domain `LD`, item `LN$FC$DO[$DA...]` → `LD/LN.DO[.DA...]`
with functional constraint `FC`. The rule key is the data object reference (`LD/LN.DO`, e.g.
`SIP1CB1/CSWI1.Pos`), matched case-insensitively.

### 3.1 Controls and writes

| MMS request | Meaning | Policy |
|---|---|---|
| Write `LN$CO$DO$Oper` | Operate | `allow_write`, `value_range`, write rate limit |
| Write `LN$CO$DO$SBOw` | SelectWithValue | `allow_write`, `value_range`; not counted in the rate limit |
| Read `LN$CO$DO$SBO` (exactly this path) | Select (normal security) | `allow_write` |
| Write `LN$CO$DO$Cancel` | Cancel | `allow_write` |
| Write FC `BR` / `RP` | Report control blocks | `allow_reports` (3.3) |
| Any other write, named variable list, alternate access, sub-data-object path | — | denied |

- `ctlVal` is decoded by its MMS type (boolean, integer, unsigned, float, bit string) and passed to
  the rule engine as a `double`; Modbus behaviour is unchanged.
- A multi-item write is denied as a whole if any item is denied; the write rate limit is applied
  last, so a denied request consumes nothing.
- A denied write is answered with a Write-Response carrying `object-access-denied` (3) per item.

### 3.2 Reads (Logical Node granularity)

- Read default `ALLOW`: every Logical Node is readable.
- Read default `DENY` (also when unset): `allow_read` on `LD/LN.DO` makes the Logical Node `LD/LN`
  readable; `LLN0` and `LPHD[0-9]*` always are. Other reads get `object-non-existent` (10).
- Allowed reads go through the read rate limit (per data object, or per LN).
- In FC `CO` only the Select of 3.1 may be read. Every other `CO` read and every structural read
  (`LN`, `LN$CO`, `LN$CO$DO`, which would return `SBO` and select implicitly) is denied.
- A data set read is allowed with read default `ALLOW` and denied with `DENY` (members unknown).
- A control object needs `allow_read: true` if its client reads `ctlModel` first (libiec61850
  `ControlObjectClient_create`); Select and Operate need only `allow_write`.

### 3.3 Other services

| Service | Policy |
|---|---|
| Identify, Status, GetNameList, GetVariableAccessAttributes, GetNamedVariableListAttributes | forwarded |
| RCB writes (FC `BR`/`RP`) | `allow_reports` (default false) |
| DefineNamedVariableList / DeleteNamedVariableList | `allow_dynamic_datasets` (default false); members in FC `CO` or without an FC are denied, because every read of such a data set would select implicitly |
| FileDirectory / FileOpen / FileRead / FileClose | `allow_files` (default false); FileDelete is always denied |
| Anything else | denied |

## 4. Consequences

- Clients see the **real** device: real `ctlModel`, SBOw, `operTm`, CommandTermination,
  `LastApplError`, reports, names, types and Identify (vendor, model, revision).
- The IED's structure is visible to every client, including Logical Nodes it may not read. With
  `allow_reports`, reports carry every data set member, readable or not; report writes are
  therefore denied by default.
- Requests that cannot be decoded get no answer; the client runs into its own timeout.
- `protection-relay-simulator` stays at `ctlModel` 2: its `iec61850bean` `ServerSap` cannot serve
  `ctlModel` 3/4. The proxy needs no setting for it; the IED's own `ctlModel` applies.
- The fake IED in the tests supports only `ctlModel` 1/2. `ctlModel` 3/4 is covered by unit tests
  on encoded PDUs and must be validated against the physical SIPROTEC or a libiec61850 server.

## 5. Implementation

Package `de.felixhertweck.otproxy.protocol.iec61850.mms`:

- **`MmsPassthroughProxy`** accepts client associations with `ServerAcseSap`, opens one upstream
  association with the client's Initiate-Request (so the negotiated parameters come from the IED)
  and starts an `MmsSession`. Upstream ACSE parameters (selectors, AP titles, AE qualifiers) are
  configurable under `proxy.upstream` (`UpstreamAcseParameters`).
- **`MmsSession`** runs two pump threads. Client PDUs pass through the `MmsPduInterceptor`, IED PDUs
  are forwarded unchanged; a Conclude response ends the session. Only the client-side pump sends to
  the IED; both pumps send to the client under one lock. `close()` never blocks: it frees the
  session slot and closes each association on its own daemon thread, because closing flushes
  buffered output and can block behind a send to a peer that stopped reading.
- **`MmsCodec`** is the only class that uses `internal.mms.asn1`. A request is decoded with the
  library and must consume all bytes; invokeIDs must be in `0..2^32-1`, identifiers must match
  `[A-Za-z0-9_$]+` (a C-based IED that stops at NUL cannot read a name differently), Data
  `unsigned` must be an Unsigned32 and `integer` at most 64 bit. Identify and Status are not in the
  generated codec; they are recognised by their fixed short byte shape and forwarded as received.
  The codec also encodes the proxy's denial responses.
- **`MmsRequestInspector`** is one stateless instance implementing section 3. Undecodable requests
  are logged and dropped; denied requests are answered with the same invokeID.
- **`MmsReadPolicy`** decides whether a Logical Node may be read; **`MmsReferenceMapper`** maps MMS
  names to IEC references.

Connection handling:

- `proxy.listen.max_sessions` (default 8) caps concurrent sessions; an over-cap client is closed
  before an upstream association is opened.
- josistack waits for the COTP connect and the association request without limit by default.
  Before listening the proxy sets the transport's message and message-fragment timeouts to 10 s and
  `maxConnections` to `max_sessions + 4`, so silent connections are closed; the message timeout is
  reset to 0 once a session is accepted.
- The proxy does not read the client's address; the rule engine's source is the fixed `"mms"` and
  logs identify sessions by id.
