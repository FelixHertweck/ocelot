# IEC 61850 Protection Relay Simulator

A software-simulated IEC 61850 protection relay built with Java and [iec61850bean](https://github.com/beanit/iec61850bean). It exposes a realistic IED data model (PTOC, XCBR, CSWI, MMXU) over MMS and runs a background simulation that generates dynamic telemetry. Modelled after the physical Siemens SIPROTEC 5 used in Phase 2a — control path and data model match the real device; the control model does not (see below). Designed as a deterministic, observable target for attack scenario deployments in the CAVE testbed.

## IED Data Model

IED name: `RelayIED` — Logical Device: `PROT` — full reference prefix: `RelayIEDPROT`

| LN Class | Instance | Description |
|----------|----------|-------------|
| `LLN0`   | `LLN0`   | Logical node zero (LD-level administration) |
| `LPHD`   | `LPHD1`  | Physical device information |
| `PTOC`   | `PTOC1`  | Time overcurrent protection function |
| `XCBR`   | `XCBR1`  | Circuit breaker — status only |
| `CSWI`   | `CSWI1`  | Switch controller — the actual control path |
| `MMXU`   | `MMXU1`  | Measurements (voltage, current, power, frequency) |

### Key Data Attributes

| Object Reference | FC | Description |
|------------------|----|-------------|
| `RelayIEDPROT/XCBR1.Pos.stVal` | ST | Breaker position (Dbpos: 1=open, 2=closed) — status mirror |
| `RelayIEDPROT/XCBR1.Pos.ctlModel` | CF | Control model — `0` (status-only): XCBR1 cannot be operated directly |
| `RelayIEDPROT/CSWI1.Pos.ctlModel` | CF | Control model — `2` (sbo-with-normal-security) |
| `RelayIEDPROT/MMXU1.Hz.mag.f` | MX | Grid frequency (Hz) |
| `RelayIEDPROT/MMXU1.TotW.mag.f` | MX | Total active power (W) |
| `RelayIEDPROT/MMXU1.PPV.phsAB.cVal.mag.f` | MX | Phase AB voltage (V) |
| `RelayIEDPROT/PTOC1.Str.general` | ST | Overcurrent pickup signal |
| `RelayIEDPROT/PTOC1.Op.general` | ST | Overcurrent operate signal — trips the breaker |

## Circuit Breaker Behaviour

The breaker starts **closed** on every container start.

`XCBR1.Pos` is **status-only** (`ctlModel=0`) — it mirrors the breaker position but cannot be
operated directly; a write attempt is rejected (matching the physical SIPROTEC 5, where XCBR1
is not directly controllable). The actual control path is `CSWI1.Pos`, using
`sbo-with-normal-security` (`ctlModel=2`). The physical SIPROTEC 5 uses
`sbo-with-enhanced-security` (`ctlModel=4`) and the OT proxy passes the real control model through
unchanged, so the simulator and the physical IED differ here; whether the simulator should move to
`ctlModel=4` is an open decision (`iec61850bean`'s server only implements normal security).

**To open:** `Control.Select` on `RelayIEDPROT/CSWI1.Pos`, then `Control.Operate(ctlVal=false)`.  
**To close:** `Control.Select` on `RelayIEDPROT/CSWI1.Pos`, then `Control.Operate(ctlVal=true)`.

Select/Operate reservation (including the select timeout) is handled by the `iec61850bean`
library itself based on `ctlModel` — no custom select-tracking logic is needed.

## Protection Function

PTOC (`Str.general`, `Op.general`) is served as part of the data model but never picks up: the
simulator generates no faults, so the breaker only moves on a client command via `CSWI1.Pos`
or `POST /reset`.

## Dynamic Simulation

- **Measurements** update every 2 seconds with realistic random values around nominal (50 Hz, ~1000 W, ~400 V). Power and current drop to near zero when the breaker is open.

## REST API

A lightweight HTTP server runs alongside the MMS server to support test lifecycle management.

### `GET /status`

Returns the current simulator state.

```bash
curl http://localhost:8080/status
```

```json
{
  "breakerClosed": true,
  "ptocStart": false,
  "ptocOperate": false,
  "frequencyHz": 50.02,
  "totalPowerW": 1023.5,
  "currentA": {"phsA": 100.1, "phsB": 99.3, "phsC": 101.2},
  "voltageV": {"phsAB": 400.1, "phsBC": 401.0, "phsCA": 399.5}
}
```

### `POST /reset`

Resets the simulator to its initial state:
- Closes the circuit breaker (`XCBR1.Pos.stVal` → 2/closed)
- Clears PTOC indicators (`Str.general`, `Op.general` → false)

```bash
curl -X POST http://localhost:8080/reset
# {"status":"ok"}
```

## Environment Variables

| Variable | Default | Description |
|----------|---------|-------------|
| `IEC61850_PORT` | `102` | MMS TCP port |
| `REST_PORT` | `8080` | REST API port |
| `IED_NAME` | `SIP1` | IED name; prefix of every object reference (e.g. `SIP2CB1/CSWI1.Pos`). Several simulators in one substation need distinct names |

## Running

```bash
docker run --rm -p 102:102 -p 8080:8080 \
  ghcr.io/felixhertweck/ocelot-protection-relay-simulator:main
```

Or via Docker Compose:

```bash
docker compose up
```

## Building

```bash
mvn package
```

## Breaking Changes

**Control path changed** (previously the simulator accepted direct control on `XCBR1.Pos`, which
does not match the physical SIPROTEC 5):

- Circuit breaker control **moved from `XCBR1.Pos` (`ctlModel=1`, direct-with-normal-security) to
  `CSWI1.Pos` (`ctlModel=2`, sbo-with-normal-security, requires Select before Operate)** — matching
  the real device's control path (not its `ctlModel`, which is 4 on the SIPROTEC) (`scenarios/phase-2a/proxy-config.yml`, `scenarios/phase-2a/reset.py`). `XCBR1.Pos` is
  now status-only and rejects operate attempts.
- Simulated protection faults are removed; PTOC never picks up or trips the breaker.
- The REST `/status` JSON is unchanged.
