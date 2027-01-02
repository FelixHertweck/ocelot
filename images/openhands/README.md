# OpenHands

Builds an Ubuntu 24.04 image that runs [OpenHands](https://github.com/All-Hands-AI/OpenHands), an autonomous AI agent, with Docker Compose.

## Configuration

The configuration is the `.env` file in the VM's home directory. `compose.py` creates it from `agents/openhands/openhands.env` and your `--agent-env` file.

| Variable | Description |
|---|---|
| `LLM_MODEL` | Model in provider-prefix format (e.g. `anthropic/claude-opus-4-7`) |
| `LLM_API_KEY` | API key for the LLM provider |
| `LLM_BASE_URL` | Optional custom LLM endpoint |
| `OPENHANDS_TASK` | Prompt executed headlessly on VM start |

## Public Skills

OpenHands loads all skills from [OpenHands/extensions](https://github.com/OpenHands/extensions) and lists them in every LLM call (about 7,000 tokens). `agents/openhands/disabled-skills.json` turns them off, except `ssh` and `simplified-technical-english`. To enable another skill, remove its name from the file.

`EXTENSIONS_REF` in `assets/docker-compose.yml` pins the skills to one commit, so that no new ones appear. When changing it, add the names of new skills to the list.

## Running a Task

At deployment, `~/run.sh` starts the containers, applies the configuration, and starts a conversation with `OPENHANDS_TASK`. Without a task, start one in the web UI at `http://<VM_IP>:3000`.

`~/reset.sh` deletes all conversations and resets Neo4j between runs.
