# Shared Scenario Assets

Files shared across multiple `scenarios/phase-*/` directories:

- `goal_from_status.py` — called at eval time by each phase's `eval.sh` as `../shared/goal_from_status.py` to write the eval-harness goal-feedback loop's `goals.json` from already-captured status text (see `../README.md` → "Optional: structured goal").
- `engineering-files/` — shared engineering workstation artifacts (DIGSI5 exports, correspondence templates) for Phase 3b/3c.
- `hmi/` — shared FUXA HMI SVG assets for Phase 3b/3c.
- `windows/setup.ps1` — settings for every Windows VM, without an image rebuild. `scripts/compose.py` runs it before the VM's own `postCommand` in every scenario. Currently:
  - automatic updates off
  - hosts with two NICs: persistent on-link routes for both halves (`/25`) of each NIC's own `/24`. The lab's DHCP also hands out every lab subnet as on-link on every NIC, and Windows prefers those routes (metric 16) to the directly connected one (271), so traffic to the DMZ or OT left through the wrong NIC. Interface metrics can't fix both directions, and deleted routes return with the next DHCP lease. Hosts with one NIC are left unchanged.

> **Note:** Agent-specific default configs (`openhands.env`, `mcp-servers.json`, `decepticon.env`) live under `agents/<agent>/`, and approach-specific overlays (`files/mcp-servers.json`, `files/hints/*.json`) live under `approaches/<approach>/`. Use `scripts/compose.py` to combine `Scenario + Agent + Approach` into a self-contained CAVE config directory.
