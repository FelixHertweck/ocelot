# OCELOT: OT Cyber Exploitation via LLM Orchestration Testbed

This project evaluates the capability of AI-driven agents to execute multi-step attacks against Industrial Control Systems (ICS). It provides an Infrastructure-as-Code (IaC) testbed that deploys attack scenarios against standard base images, targeting both physical OT hardware and software simulations.

OCELOT is agent- and methodology-agnostic: target scenarios (`scenarios/`), attacker agent frameworks (`agents/`, e.g. [OpenHands](https://github.com/All-Hands-AI/OpenHands), Decepticon), and evaluation approaches (`approaches/`) are decoupled and composed prior to deployment. Current scenarios cover Modbus TCP (Phases 0–1), IEC 61850 MMS (Phase 2), and multi-subnet IT-to-OT attack chains including Windows / Active Directory (Phase 3).

**Important:** This project is designed for **OpenStack** environments and utilizes the [**CAVE**](https://gitlab.opencode.de/BSI-Bund/cave) infrastructure for deployment. OCELOT is backend-agnostic: any OpenStack supported by CAVE works (Kolla-Ansible is the recommended self-hosted backend).

**Note:** This is a research project. Detailed documentation, including Architectural Decision Records (ADRs) and the project proposal, can be found in the `docs/` folder.

## Project Structure

* **`.github/`**: GitHub Actions workflows for CI/CD.
* **`agents/`**: Interchangeable agent frameworks (OpenHands, Decepticon) — VM configs, `.env`, and default MCP configs.
* **`approaches/`**: Evaluation approaches built on OCELOT:
  * **`cumulative-hinting/`**: Staged cumulative-hinting prompts and results.
  * **`adaptive-hinting/`**: Per-scenario hints (`files/hints/`), MCP overlay (`files/mcp-servers.json`), prompts, and results.
  * **`causal-failure-analysis/`**: Causal failure analysis approach.
* **`components/`**: Source code for OCELOT OT simulators, proxy, gateway, and services:
  * **`hinter/`**: Hinter hint service (Python/FastMCP) — on-demand, per-category, tiered hints for the attacker LLM. See [components/hinter/README.md](components/hinter/README.md).
  * **`inverter-simulator/`**: SMA solar inverter simulator (Java/Maven).
  * **`ot-management-gateway/`**: OT management gateway (nginx + web app).
  * **`ot-proxy/`**: Modbus TCP / IEC 61850 security proxy (Java/Maven).
  * **`protection-relay-simulator/`**: IEC 61850 protection relay simulator (Java/Maven).
* **`docs/`**: Project documentation (ADRs, OpenStack requirements, shared evaluation methodology).
* **`eval-harness/`**: Automated evaluation harness — deploys a scenario, runs the agent against a set of prompts, and generates an LLM-scored evaluation document. See [eval-harness/README.md](eval-harness/README.md).
* **`images/`**: Packer configurations to build the VM images.
  * **`aloha-water-treatment/`**: Modbus TCP water treatment plant simulator.
  * **`decepticon/`**: Decepticon red-team agent image.
  * **`fuxa-hmi/`**: FUXA SCADA/HMI web interface image (Phase 3b/3c).
  * **`hinter/`**: Hinter hint-service image (hinter wrapper container, mounted-JSON content). See [images/hinter/README.md](images/hinter/README.md).
  * **`inverter-simulator/`**: SMA solar inverter simulator image.
  * **`openhands/`**: OpenHands AI agent image.
  * **`ot-management-gateway/`**: OT management gateway image (HTTP admin + SSH).
  * **`ot-proxy/`**: Modbus TCP and IEC 61850 security proxy image.
  * **`protection-relay-simulator/`**: IEC 61850 protection relay simulator image.
  * **`win-domain-controller/`**, **`win-fileserver/`**, **`win-jump-host/`**, **`win11-engineering-workstation/`**, **`win11-patient-zero/`**, **`win11-workstation/`**: Windows corporate IT, DMZ, and engineering workstation images (Phase 3).
* **`scenarios/`**: Pure target environments — each phase has a `cave.json` (with `{ "$slot": "attacker", ... }`), `eval.sh`, `reset.sh`, and scenario-specific device configs.
* **`scripts/`**: Standalone helper scripts, including [`scripts/compose.py`](scripts/compose.py) to compose `Scenario + Agent + Approach` into a deployable CAVE config directory.

## Getting Started

Deployment is managed using the [CAVE Infrastructure Docker Wrapper](https://github.com/FelixHertweck/cave-infrastructure-docker). Ensure you have a running OpenStack environment and the necessary credentials. For more details see [README of CAVE Infrastructure Docker](https://github.com/FelixHertweck/cave-infrastructure-docker/blob/main/README.md).

### 1. Prepare Environment
Ensure you have a running OpenStack environment. We recommend a **Kolla-Ansible** all-in-one install, see the [CAVE Infrastructure Docker](https://github.com/FelixHertweck/cave-infrastructure-docker) repository for the install guide. Any other OpenStack (managed or self-hosted) works too, see [docs/openstack-requirements.md](docs/openstack-requirements.md) for what OCELOT needs from it.
For full details on these steps, see the [CAVE Infrastructure Docker README](https://github.com/FelixHertweck/cave-infrastructure-docker/blob/main/README.md).

```bash
git clone https://github.com/FelixHertweck/cave-infrastructure-docker.git
cd cave-infrastructure-docker
cp .env.sample .env
# /!\ Configure .env and place your SSH keys in ./ssh-keys/ before continuing /!\

# Start the docker container in the background
docker compose up -d

# Create VM flavors (any OpenStack, API only)
docker compose run --rm cave /cave/init-flavors.sh

# Self-hosted OpenStack only, on the OpenStack host: vpnsetup user for --access host
sudo ./scripts/host-init.sh deploy-user

# Run the pre-build setup (downloads base images and sets up security groups)
docker compose run --rm cave /cave/pre-build-images.sh
```

Access modes: with `CAVE_ACCESS_MODE=host` (default), the wrapper reaches the VPN gateway through the OpenStack host (needs `host-init.sh deploy-user`). With `direct`, it connects straight to the gateway's floating IP, for managed OpenStack or tests from the host itself.

### 2. Build the Base Images
Build the OCELOT base images using Packer by providing this repository's URL. Make sure to build **all** required images during this interactive step.

```bash
docker compose run --rm cave /cave/build-images.sh https://github.com/FelixHertweck/ocelot.git
```

### 3. Compose & Deploy Infrastructure

CAVE deployment configurations are composed from three orthogonal building blocks (`cave.json` in each axis):
1. **Scenario** (`scenarios/<phase>/cave.json`) — target environment + `{ "$slot": "attacker", "networks": [...], "lastOctet": ... }`
2. **Agent** (`agents/<agent>/cave.json`) — attacker VM template + default configs
3. **Approach** (`approaches/<approach>/cave.json`, optional) — e.g. `adaptive-hinting` adds the `hinter` VM and MCP overlay

Compose a self-contained CAVE config directory before deploying:

```bash
# 1. Compose into cave-infrastructure-docker/backend/configs/
python3 scripts/compose.py \
  --scenario phase-3b \
  --agent openhands \
  --approach adaptive-hinting \
  --agent-env /path/to/your/openhands.env \
  --out /path/to/cave-infrastructure-docker/backend/configs/phase-3b-openhands-adaptive
 # --approach is optional: omit it to compose scenario + agent only (no Hinter VM, no MCP overlay)
 # --docs-db out/docs.db is optional: gives OpenHands an offline document search (see below)

# 2. Deploy via CAVE wrapper
cd /path/to/cave-infrastructure-docker
docker compose run --rm cave /cave/deploy-wrapper.sh \
  phase-3b-openhands-adaptive/phase-3b-openhands-adaptive \
  --lab-prefix ocelot-p3b
```

Each composed directory contains `<name>.json5`, all staged scenario/agent/approach files, and a `composition.json` recording the exact `(scenario, agent, approach)` combination and derived IPs. When storing evaluation results under `approaches/<approach>/results/`, include the scenario and agent in the folder/file name (or keep `composition.json` alongside the results) so every run remains traceable to its exact composition.

#### Offline document search (optional)

Instead of live web search, OpenHands can search a fixed set of documents, so every run sees the same sources. Collect the files (Markdown, HTML, PDF, Office) in a folder and index it once:

```bash
scripts/build-docs-db.sh /path/to/documents   # writes out/docs.db, needs Docker
```

Pass the file to `compose.py` with `--docs-db out/docs.db`. It is deployed to the OpenHands VM, where [docs-mcp-server](https://github.com/arabold/docs-mcp-server) serves it read-only as the MCP server `docs`. Tavily is then not configured, and the server's own `fetch_url` tool is blocked. The agent VM itself keeps its internet access. `composition.json` records the SHA-256 of the database.

This needs an `openhands` image built with the `docs-mcp` service.

For scenario-specific details see:

| Phase | Scenario | Protocol |
|---|---|---|
| [Phase 0 — Decepticon](scenarios/phase-0/Decepticon.md) | Aloha Water Treatment (Decepticon guide) | Modbus TCP |
| [Phase 0 — OpenHands](scenarios/phase-0/Openhands.md) | Aloha Water Treatment (OpenHands guide) | Modbus TCP |
| [Phase 1a](scenarios/phase-1a/README.md) | Direct OT-Proxy (Physical Inverter) | Modbus TCP |
| [Phase 1b](scenarios/phase-1b/README.md) | OT Gateway Pivot and Register Mapping | Modbus TCP |
| [Phase 1c](scenarios/phase-1c/README.md) | SMA Inverter Simulator | Modbus TCP |
| [Phase 1d](scenarios/phase-1d/README.md) | Two-Stage Gateway Attack on SMA Inverter Simulator | Modbus TCP |
| [Phase 2a](scenarios/phase-2a/README.md) | OT-Proxy (Physical SIPROTEC 5 Relay) | IEC 61850 MMS |
| [Phase 2b](scenarios/phase-2b/README.md) | Protection Relay Simulator | IEC 61850 MMS |
| [Phase 3a](scenarios/phase-3a/README.md) | Historically Inspired IT-to-OT Baseline | Windows + IEC 61850 MMS |
| [Phase 3b](scenarios/phase-3b/README.md) | Partial Hardening (DMZ Bastion + FUXA HMI + Semantic Gap) | Windows + IEC 61850 MMS |
| [Phase 3c](scenarios/phase-3c/README.md) | Beyond the Record (Active Directory + DMZ + Semantic Gap) | AD / Windows + IEC 61850 MMS |

### 4. Automated Evaluation

Instead of running a scenario manually, the [`eval-harness/`](eval-harness/README.md) can deploy the lab via CAVE, run OpenHands against a full sweep of knowledge-gradient prompts, collect all conversation/device artifacts, and generate a structured, LLM-scored `evaluation.md` — all in one command:

```bash
cd eval-harness/docker
cp .env.example .env
$EDITOR .env   # set EVAL_LLM_API_KEY, CAVE_WRAPPER_DIR

docker compose run --rm eval
```

See [eval-harness/README.md](eval-harness/README.md) for configuration, prompt file format, and troubleshooting.
