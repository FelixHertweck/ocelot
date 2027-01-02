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
  its own upstream association to the IED; MMS requests are inspected, and allowed requests are
  forwarded as the proxy decoded them while denied requests are answered by the proxy itself (same `invokeID`)
  and never reach the IED. IED answers are never modified. The IED therefore keeps all state (selections, reports, real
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

**How it works.** Each client association gets its own association to the IED and MMS PDUs are
passed through. The proxy checks **requests only**: an allowed request is forwarded (re-encoded
as checked), a denied one is answered by the proxy itself with the same `invokeID` and never reaches the IED.
Everything the IED sends (answers, reports, `CommandTermination`) is forwarded unchanged, so the
IED keeps all state and the client sees the real device. A request the proxy cannot decode is dropped,
and unsupported services are denied. Details: [ADR](../../docs/adrs/Iec61850MmsPassthrough.md).

Minimal config (rule keys are data objects, `LD/LN.DO`, without attribute suffix):

```yaml
protocol: iec61850
proxy:
  listen:
    port: 10102
  upstream:
    host: 192.168.1.20
    port: 102
rules:
  default_action:
    read: DENY
    write: DENY
  objects:
    - reference: "RelayIEDPROT/XCBR1.Pos"
      allow_read: true
      allow_write: false
```

| Optional key | Default | Meaning |
|---|---|---|
| `proxy.listen.host` | `0.0.0.0` | Bind address |
| `proxy.listen.max_sessions` | `8` | Concurrent clients; each holds one IED association. More are refused. |
| `proxy.upstream.tsel_local` / `tsel_remote` | `0000` / `0001` | OSI transport selectors (hex) |
| `proxy.upstream.psel_*`, `ssel_*`, `ap_title_*`, `ae_qualifier_*` | unset | Other OSI addressing towards the IED |
| `proxy.upstream.force_test_flag` | `false` | Sets the `Test` flag of every forwarded control command (see below) |
| `rules.iec61850_services.allow_reports` | `false` | Writes to report control blocks (FC `BR`/`RP`) |
| `rules.iec61850_services.allow_dynamic_datasets` | `false` | DefineNamedVariableList / DeleteNamedVariableList |
| `rules.iec61850_services.allow_files` | `false` | File open/read/close/directory (delete is never allowed) |

| Request | Policy |
|---|---|
| Control: Write `LN$CO$DO$Oper` / `SBOw` / `Cancel` | `allow_write`, `value_range`; the write rate limit is applied last, only if the whole request passed |
| Select: Read `LN$CO$DO$SBO` | `allow_write` (not `allow_read`) |
| Other writes | Denied |
| Reads | With read default `DENY`, only Logical Nodes with an `allow_read: true` rule (plus `LLN0`, `LPHD`); with `ALLOW`, all. Then the read rate limit. Other `CO` reads and whole-LN reads are denied. A data set read needs read default `ALLOW`. |
| Structure: GetNameList, GetVariableAccessAttributes, data set attributes, Identify, Status | Always forwarded |
| Reports | Writes to RCBs (FC `BR`/`RP`) follow `allow_reports` |
| Data sets | Define/Delete follow `allow_dynamic_datasets`; members in FC `CO` or without an FC are denied |
| Files, everything else | Files follow `allow_files`; unknown services are denied |

A multi-item request is denied as a whole if any item is denied.

**`force_test_flag`** is for a test bench whose IED is in test mode (`Beh` = `test`), e.g. because
the breaker is only simulated. Such an IED rejects commands without the `Test` flag
(`Blocked-by-mode`), which a normal client does not set. Rules apply as usual, and nothing else in
the command changes, so the client still has to send a valid `orCat`. Leave it off for an IED in
normal operation (`Beh` = `on`): it does not execute test commands.

**Limitations**

- Nothing is hidden: names, types and data sets of every Logical Node stay visible, and reports
  (with `allow_reports`) carry whatever the IED's data sets contain.
- Read control is per Logical Node, not per data object.
- A control object needs `allow_read: true` if its client reads `ctlModel` first (libiec61850
  `ControlObjectClient_create`); Select and Operate only need `allow_write`.
- Deny actions collapse to `REJECT` for IEC 61850; every denial is an MMS error.
- `ctlModel` 3/4 (enhanced security) is covered by unit tests on encoded PDUs only; validate against
  a real device.

Connections that never complete the association are closed after 10 s.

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
