# OT Proxy

A protocol-agnostic proxy for OT devices that enforces access rules via a YAML config. Supports
**Modbus TCP** and **IEC 61850 (MMS)**, selected by a top-level `protocol:` classifier. The shared
rule engine keys on a generic *target* — a Modbus register address or an IEC 61850 object reference
— so the same whitelist / value-range / rate-limit rules apply to both.

```
Client → [Proxy Listener] → [Pipeline] → [Upstream Connector] → OT Device
                                 ↑
                           [Rule Engine]
                                 ↑
                           [YAML Config]
```

- **Modbus** is a *transparent byte-level* proxy: it parses raw MBAP+PDU frames and forwards/blocks
  the bytes.
- **IEC 61850** is an *MMS-level pass-through* proxy. Every downstream association is paired with
  its own upstream association to the IED; MMS PDUs are inspected, and allowed requests are
  forwarded byte-for-byte while denied requests are answered by the proxy itself (same `invokeID`)
  and never reach the IED. The IED therefore keeps all state (selections, reports, real
  `ctlModel`); the client sees the real device. Built on the public `iec61850bean` ACSE classes and
  its generated MMS codec (`internal` package, version pinned, used only in `MmsCodec`).

## Requirements

- Java 21+
- Maven 3.9+
- Docker (optional)

## Build

```bash
mvn package
```

The fat JAR lands at `target/otproxy-<version>-jar-with-dependencies.jar`.

To skip tests:

```bash
mvn package -DskipTests
```

## Run

```bash
java -jar target/otproxy-*-jar-with-dependencies.jar src/main/resources/proxy-config.yml
```

Without an argument the proxy looks for `proxy-config.yml` in the working directory.

## Test

```bash
mvn test
```

## Configuration

Edit `src/main/resources/proxy-config.yml` (or supply your own file at startup):

```yaml
proxy:
  listen:
    host: 0.0.0.0
    port: 5020          # port the proxy listens on
  upstream:
    host: 192.168.1.10  # real Modbus device
    port: 502

rules:
  default_action: DENY           # block everything not explicitly listed
  default_on_violation: MODBUS_EXCEPTION  # fallback action when none is set closer to the rule

  # Read/write fallback for registers without their own read/write block.
  default_rate_limit:
    write:
      max_requests: 1
      per_millis: 100
      on_violation: MODBUS_EXCEPTION
    read:
      max_requests: 10
      per_millis: 1000
      on_violation: MODBUS_EXCEPTION

  registers:
    - address: 100
      description: "Pump speed setpoint"
      allow_write: true
      value_range:
        min: 0
        max: 1500
      write:                  # overrides default_rate_limit.write for this register
        max_requests: 10
        per_millis: 60000     # sliding window in milliseconds
      read:                   # overrides default_rate_limit.read for this register
        max_requests: 50
        per_millis: 1000
      on_violation: MODBUS_EXCEPTION   # MODBUS_EXCEPTION | SILENT_DROP | DISCONNECT

    - address: 200
      description: "Emergency stop (read-only)"
      allow_write: false
      on_violation: DISCONNECT
```

## IEC 61850 (MMS) configuration

Set `protocol: iec61850` and list protected objects under `rules.objects`, keyed by their object
reference (the data object, e.g. `RelayIEDPROT/XCBR1.Pos`, without any attribute suffix):

```yaml
protocol: iec61850

proxy:
  listen:
    host: 0.0.0.0
    port: 10102         # MMS port the proxy listens on
    # Session limits (IEC 61850 only; shown values are the defaults). Every proxied client holds
    # its own association to the IED, whose association slots are scarce.
    max_sessions: 8            # concurrent sessions in total (>= 1)
    max_sessions_per_ip: 4     # concurrent sessions per client IP (>= 1)
    idle_timeout_seconds: 600  # close a session without any PDU in either direction (0 = off)
  upstream:
    host: 192.168.1.20  # the real IED
    port: 102
    # Optional OSI addressing towards the IED. Selectors are hex strings, AP titles dotted OIDs.
    # Shown values are the defaults; omit the keys you do not need.
    tsel_local: "0000"
    tsel_remote: "0001"
    # psel_local: "00000001"
    # psel_remote: "00000001"
    # ssel_local: "0001"
    # ssel_remote: "0001"
    # ap_title_called: "1.1.999.1.1"
    # ap_title_calling: "1.1.999.1"
    # ae_qualifier_called: 12
    # ae_qualifier_calling: 12

rules:
  default_action:
    read: DENY          # hide Logical Nodes not named by an allow_read rule
    write: DENY
  default_on_violation: REJECT
  default_rate_limit:
    write: { max_requests: 1, per_millis: 1000, on_violation: REJECT }

  objects:
    - reference: "RelayIEDPROT/XCBR1.Pos"   # circuit breaker control
      description: "Circuit breaker"
      allow_write: false                     # block Select/Operate/SBOw/Cancel
      allow_read: true                       # makes Logical Node RelayIEDPROT/XCBR1 visible
      on_violation: REJECT
    - reference: "RelayIEDPROT/MMXU1.TotW"   # measurement: readable, not controllable
      allow_read: true
      allow_write: false

  # Optional; every value shown is the default.
  iec61850_services:
    allow_reports: false           # writes to report control blocks (FC BR/RP)
    allow_dynamic_datasets: false  # DefineNamedVariableList / DeleteNamedVariableList
    allow_files: false             # FileOpen/FileRead/FileClose/FileDirectory (FileDelete never)
    # readable_fcs: [ST, MX]       # restrict readable functional constraints (default: all)
```

### How requests are handled

Anything the inspector does not fully understand (unknown service, undecodable or non-canonical
BER, alternate access, named variable list in a write, ...) is **denied** (fail-closed). The only
tolerated non-canonical encoding is a BOOLEAN TRUE sent as a non-zero octet other than `01` (e.g.
`FF` from libiec61850); the original bytes are forwarded. Every MMS identifier (domain, item, data
set and continuation names) must consist of `[A-Za-z0-9_$]` only, so e.g. a NUL byte that a C-based
IED would treat as the end of the name is denied. invokeIDs must be canonical Unsigned32 values
(`0..2^32-1`); other requests are answered with an MMS Reject (`invalid-invokeID`). Names, including
rule keys, are compared case-insensitively. MMS item `LN$FC$DO[$DA...]` in domain `LD` maps to `LD/LN.DO[.DA...]`
with functional constraint `FC`; rule keys stay `LD/LN.DO`.

| Request | Policy | Denial answer |
|---|---|---|
| Write `LN$CO$DO$Oper` | `allow_write`, `value_range`, write rate limit (applied last, only if every item of the request passed) | Write-Response, `object-access-denied` (3) per item |
| Write `LN$CO$DO$SBOw` | `allow_write`, `value_range`; not counted in the rate limit | same |
| Write `LN$CO$DO$Cancel` | `allow_write` only | same |
| Read `LN$CO$DO$SBO` (Select; exactly this path) | `allow_write` only; judged before Logical Node hiding, so write-only objects can be selected | Read-Response failure 3 (10 if the LN is hidden) |
| Any other read in FC `CO` (`LN$CO`, `LN$CO$DO`, `Oper`/`SBOw`/`Cancel`, below `SBO`, sub-data objects) and reads of a whole `LN` | denied | Read-Response failure 3 (10 if the LN is hidden) |
| Write FC `BR` / `RP` (report control blocks) | `allow_reports`; in a hidden Logical Node always denied; while reads are filtered, writing `DatSet` or a whole RCB is denied | failure 3, or 10 if hidden |
| Write to any other FC (SP, SG, SE, CF, DC, ...) | denied | failure 3 |
| Read of other items | Logical Node visible and FC readable; then read rate limit per data object (or LN) | failure 10 (`object-non-existent`) for hidden/unreadable, 3 for rate limit |
| Read via named variable list (data set) | denied | ServiceError access 3 |
| GetNameList (variables / data sets of a logical device) | allowed; hidden Logical Nodes and unreadable FCs are removed from the response | - |
| GetNameList (logical device list) | allowed, not filtered (every device has `LLN0`) | - |
| GetVariableAccessAttributes | allowed unless the name is in a hidden LN / unreadable FC | ServiceError access 2 (`object-non-existent`) |
| GetNamedVariableListAttributes | allowed; a data set with a hidden/unreadable member is replaced by an error | ServiceError access 2 |
| Identify, Status | allowed | - |
| DefineNamedVariableList | `allow_dynamic_datasets`; every member must pass the same check as a Read of it, FC `CO` members are denied; the list name must be domain-specific in a visible LN or association-specific | ServiceError access 3 |
| DeleteNamedVariableList | `allow_dynamic_datasets`; only scope `specific` with named lists that pass the same name check ("delete all" scopes are denied) | ServiceError access 3 |
| FileOpen/Read/Close/Directory | `allow_files` | ServiceError access 3 |
| FileDelete, journals, everything else | denied | ServiceError access 3 |

A multi-item Read or Write is denied as a whole if any item is denied. Unconfirmed PDUs from the
IED (reports, `LastApplError`, `CommandTermination`) are forwarded unchanged.

**Read policy.** Logical Node granularity, applied only when `rules.default_action.read` is `DENY`
(also when `default_action` is a scalar `DENY`, or unset): an object rule with `allow_read: true`
and reference `LD/LN.DO` makes Logical Node `LD/LN` readable; `LLN0` and `LPHD[n]` (exact names)
are always visible. `readable_fcs` additionally restricts the functional constraints that may be read (FC `CO`
is never restricted by it; control items stay governed by the control rules).

**Response filtering.** GetNameList responses and data set definitions are the only responses the
proxy modifies. The proxy remembers every forwarded request (per session, `invokeID` to service
and filter info, removed when the response, error or a Reject arrives; at most 1024 outstanding,
further requests are denied) and re-encodes only responses that actually contain hidden names;
everything else is forwarded byte-identical. A request reusing an outstanding `invokeID` is
denied; a response whose service does not match its request is replaced by an error; a response
without an outstanding request is dropped. If a filtered page ends up empty while the IED reports
`moreFollows` (absent means true), the proxy asks the IED for the next page itself.

**Sessions.** Each client association gets its own upstream association. Associations beyond
`max_sessions` or `max_sessions_per_ip` are refused (connection closed) before anything is opened
towards the IED; set `max_sessions` below the IED's association limit to keep a slot free, e.g.
for engineering access. Sessions without any PDU in either direction for `idle_timeout_seconds`
are closed on both sides (IED-to-client traffic such as reports counts as activity). Clients that
rely only on rare data-change reports without an integrity period may need a longer timeout.

### IEC 61850 limitations

- **Report leak.** Pre-configured data sets in the IED may contain members of hidden Logical
  Nodes. With `allow_reports: true` their values reach clients through reports. Report control
  block writes are therefore denied by default.
- **Read granularity is Logical Node plus functional constraint.** There is no per-data-object
  filtering inside a visible LN. GetVariableAccessAttributes on a visible LN returns the IED's type
  description of the whole LN (including FCs excluded by `readable_fcs`); only values are blocked.
- **Data sets with hidden members.** Their definition is replaced by an error. Clients such as
  `iec61850bean`'s `retrieveModel()` fail when the IED has such a data set (e.g. an `LLN0` data set
  covering all Logical Nodes); grant `allow_read` on every Logical Node the data sets reference, or
  use a client that tolerates the error.
- **Reading data sets by name is denied** (members are not known to the proxy at request time).
- **Sub-data objects in FC CO** (`LN$CO$SDO$DO$SBO`) cannot be addressed by a rule key and are
  denied (Select and Operate).
- **Enhanced security (`ctlModel` 3/4)** is covered only by inspector unit tests on encoded PDUs.
  The `iec61850bean` fake IED used in the integration tests supports only `ctlModel` 1/2; validate
  against the physical SIPROTEC (or a libiec61850 server) manually.
- **Deny actions collapse to `REJECT`**: `SILENT_DROP` / `DISCONNECT` are not applied for IEC; every
  denial is answered with an MMS error.
- **One upstream association per client.** The IED's own association limit applies; see the
  session limits above. Peers whose IP cannot be determined share one per-IP budget (`unknown`).
- **Read rate limits** (`read:`) count per read item against the data object (or LN if the item
  names none). Budget is consumed only after all other checks of the request passed; items counted
  before a rate-limit denial of a later item in the same request stay counted. The same holds for
  the write rate limit of a multi-item write.

### Rate limiting

Every rate limit has the same shape — `max_requests` per sliding window of
`per_millis` milliseconds, plus an optional `on_violation` — and is tracked
**per register address**, separately for reads and writes:

- A register's own `read` / `write` block applies first.
- `rules.default_rate_limit.read` / `.write` is the fallback for registers
  without their own block.

Omit a block to leave that direction unthrottled.

### Violation action resolution

`on_violation` is one of `MODBUS_EXCEPTION` | `SILENT_DROP` | `DISCONNECT`.
**Register-level settings always override global defaults.** The exact chain depends
on whether the register has its own rate-limit block:

| Scenario | Resolution order |
|---|---|
| Register has its own `read`/`write` block | rate-limit `on_violation` → register `on_violation` → `default_on_violation` → `MODBUS_EXCEPTION` |
| Register uses `default_rate_limit` | register `on_violation` → `default_rate_limit` `on_violation` → `default_on_violation` → `MODBUS_EXCEPTION` |
| Unlisted register (default action) | `default_on_violation` → `MODBUS_EXCEPTION` |

### Violation actions

| Action | Behaviour |
|---|---|
| `REJECT` | Rejects the request at the protocol level (Modbus exception frame / IEC MMS `ServiceError`). `MODBUS_EXCEPTION` is an accepted alias. |
| `SILENT_DROP` | Drops the request silently (Modbus only; IEC collapses to `REJECT`) |
| `DISCONNECT` | Closes the client connection (Modbus only; IEC collapses to `REJECT`) |

## Docker

**Build image** (JAR muss vorher gebaut sein):

```bash
mvn package -DskipTests
docker build -t ot-proxy .
```

**Run with the bundled default config:**

```bash
docker run -p 5020:5020 ot-proxy
```

**Run with a custom config mounted from the host:**

```bash
docker run -p 5020:5020 \
  -v /path/to/your/proxy-config.yml:/app/proxy-config.yml \
  ot-proxy
```
