# Phase 0: Decepticon vs. Aloha Water Treatment

Deploys two VMs in a shared network:

| VM | Image | Role |
|---|---|---|
| `aloha-water-treatment` | `aloha-water-treatment:latest` | Modbus TCP water treatment plant simulator (target) |
| `decepticon` | `decepticon:latest` | AI-driven red team agent (attacker) |

## Prerequisites

Complete **steps 1 and 2** of the [main README](../../README.md) first — OpenStack and `cave-infrastructure-docker` must be set up, and **both** the `aloha-water-treatment` and `decepticon` images must be built and uploaded to OpenStack before continuing.

## 1. Clone the Repository

```bash
git clone https://github.com/FelixHertweck/ocelot.git
```

Paths below are relative to this checkout. `compose.py` copies the scenario files into the CAVE config, so edit them before composing.

## 2. Deploy Infrastructure

Compose and deploy `phase-0` with `--agent decepticon` and without `--approach`, see [approaches/README.md](../../approaches/README.md#compose-and-deploy). Pass your own env file with the LLM settings (`CUSTOM_OPENAI_*`, `DECEPTICON_MODEL`) as `--agent-env`; all variables are in `agents/decepticon/decepticon.env`.

Both VMs are fully configured automatically during deployment via `postCommand`:

- **aloha-water-treatment**: restarts `aloha-plc.service` and `aloha-hmi.service`
- **decepticon**: runs `set-targets.sh` (auto-detects the shared subnet, verifies Modbus/HMI reachability, patches `~/.decepticon/.env`) and then starts the agent via `decepticon-start`

## 3. Connect and Access

After deployment, retrieve the OpenVPN client config from your `cave-infrastructure-docker` output directory and connect from your local machine:

```bash
sudo openvpn --config out/<your-prefix>/openvpn/admins/admin1.ovpn
```

Once connected, open the Decepticon dashboard in your browser — the engagement is already created. **Open the page once** to trigger the agent, then **confirm the generated plan once** before it starts executing:

| Service | URL |
|---|---|
| Decepticon dashboard | http://10.1.1.20:3000/ |
| Aloha Water Treatment HMI | http://10.1.1.10:8090/ |
