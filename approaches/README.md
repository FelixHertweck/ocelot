# Approaches

An approach defines how the agent is evaluated: its prompts, the MCP servers the agent gets, and any extra VMs. Scenarios only describe the target environment.

| `--approach` | Method | Runs in addition to OpenHands |
|---|---|---|
| [`cumulative-hinting`](cumulative-hinting/) | Each run adds one more pre-staged hint to the prompt | Neo4j (agent memory) |
| [`adaptive-hinting`](adaptive-hinting/) | The agent requests hints on demand from the [Hinter](../components/hinter/README.md) | Neo4j (agent memory), Hinter VM (`10.1.1.21`) |
| [`causal-failure-analysis`](causal-failure-analysis/) | Placeholder, no content yet | – |
| *(omitted)* | Scenario and agent only | – |

Use the prompts of the approach that is deployed: the cumulative and adaptive prompts describe the Neo4j memory, which the agent only has with the matching `--approach`. The eval-harness does not check this.

The prompts contain apostrophes, which break `OPENHANDS_TASK='...'` in the env file, and escaping them breaks Docker Compose. Leave `OPENHANDS_TASK` empty and paste the prompt into the OpenHands web UI, or use the eval-harness, which sends the prompts itself.

## Compose and Deploy

```bash
python3 scripts/compose.py \
  --scenario <phase> --agent openhands --approach <approach> \
  --agent-env /path/to/openhands.env \
  --out /path/to/cave-infrastructure-docker/backend/configs/<name>

cd /path/to/cave-infrastructure-docker
docker compose run --rm cave /cave/deploy-wrapper.sh <name>/<name> --lab-prefix <prefix>
```

Without arguments, `deploy-wrapper.sh` runs interactively. Append `--wg` for WireGuard instead of OpenVPN.

## Files

Every part is optional:

- `prompts/`, `results/`: not deployed
- `files/`: copied over the agent's files, e.g. `mcp-servers.json` (the complete list of MCP servers; Neo4j is started only if it is in there). Set `NEO4J_PASSWORD` in the agent env file to change its default password.
- `cave.json`: extra VMs
