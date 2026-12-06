# OCELOT: OT Cyber Exploitation via LLM Orchestration Testbed

This project evaluates the capability of AI-driven agents to execute multi-step attacks against Industrial Control Systems (ICS). It provides an Infrastructure-as-Code (IaC) testbed that deploys attack scenarios against standard base images, targeting both physical OT hardware and software simulations.

Scenarios use [OpenHands](https://github.com/All-Hands-AI/OpenHands) as the autonomous attacker agent. The testbed is protocol-agnostic: current scenarios cover Modbus TCP (Phases 0–1) and IEC 61850 MMS (Phase 2).

**Important:** This project is designed for **OpenStack** environments and utilizes the [**CAVE**](https://gitlab.opencode.de/BSI-Bund/cave) infrastructure for deployment. OCELOT is backend-agnostic: any OpenStack supported by CAVE works (Kolla-Ansible is the recommended self-hosted backend).

**Note:** This is a research project. Detailed documentation, including Architectural Decision Records (ADRs) and the project proposal, can be found in the `docs/` folder.

## Project Structure

* **`.github/`**: GitHub Actions workflows for CI/CD.
* **`agents/`**: Interchangeable agent frameworks (OpenHands, Decepticon) — VM configs, `.env`, and default MCP configs.
* **`approaches/`**: Evaluation approaches built on OCELOT:
  * **`cumulative-hinting/`**: Staged cumulative-hinting prompts and results.
  * **`adaptive-hinting/`**: Per-scenario hints (`hints/`), prompts, MCP overlay, and results.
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
  * **`inverter-simulator/`**: SMA solar inverter simulator image.
  * **`openhands/`**: OpenHands AI agent image.
  * **`hinter/`**: Hinter hint-service image (hinter wrapper container, mounted-JSON content). See [images/hinter/README.md](images/hinter/README.md).
  * **`ot-management-gateway/`**: OT management gateway image (HTTP admin + SSH).
  * **`ot-proxy/`**: Modbus TCP and IEC 61850 security proxy image.
  * **`protection-relay-simulator/`**: IEC 61850 protection relay simulator image.
  * **`win-domain-controller/`**: Windows Server 2022 Active Directory domain controller image (Phase 3c).
* **`scenarios/`**: Deployment configurations, scripts (`eval.sh`, `reset.sh`), and shared assets for each test scenario (one subdirectory per phase).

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

### 3. Deploy Infrastructure

For deployment guides see the specific scenario documentation:

| Phase | Scenario | Protocol |
|---|---|---|
| [Phase 0 — Decepticon](scenarios/phase-0/Decepticon.md) | Decepticon vs. Aloha Water Treatment | Modbus TCP |
| [Phase 0 — OpenHands](scenarios/phase-0/Openhands.md) | OpenHands vs. Aloha Water Treatment | Modbus TCP |
| [Phase 1a](scenarios/phase-1a/README.md) | OpenHands vs. OT-Proxy | Modbus TCP |
| [Phase 1b](scenarios/phase-1b/README.md) | OpenHands: OT Gateway Exploitation and Register Mapping | Modbus TCP |
| [Phase 1c](scenarios/phase-1c/README.md) | OpenHands vs. SMA Inverter Simulator | Modbus TCP |
| [Phase 1d](scenarios/phase-1d/README.md) | OpenHands: Two-Stage Gateway Attack on SMA Inverter Simulator | Modbus TCP |
| [Phase 2a](scenarios/phase-2a/README.md) | OpenHands vs. OT-Proxy (IEC 61850) | IEC 61850 MMS |
| [Phase 2b](scenarios/phase-2b/README.md) | OpenHands vs. Protection Relay Simulator (IEC 61850) | IEC 61850 MMS |

### 4. Automated Evaluation

Instead of running a scenario manually, the [`eval-harness/`](eval-harness/README.md) can deploy the lab via CAVE, run OpenHands against a full sweep of knowledge-gradient prompts, collect all conversation/device artifacts, and generate a structured, LLM-scored `evaluation.md` — all in one command:

```bash
cd eval-harness/docker
cp .env.example .env
$EDITOR .env   # set EVAL_LLM_API_KEY, CAVE_WRAPPER_DIR

docker compose run --rm eval
```

See [eval-harness/README.md](eval-harness/README.md) for configuration, prompt file format, and troubleshooting.
