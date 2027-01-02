#!/bin/bash
set -e

# Load .env file if it exists
if [ -f "/home/ubuntu/.env" ]; then
  set -a
  source "/home/ubuntu/.env"
  set +a
fi

echo "Starting OpenHands..."

mkdir -p ~/data

# The sandbox uses the VM's network and /etc/hosts; OpenHands and Neo4j are addressed by this name
if ! grep -q 'host\.docker\.internal' /etc/hosts; then
  echo "127.0.0.1 host.docker.internal" | sudo tee -a /etc/hosts > /dev/null
fi

# 1. Start services
echo "Starting services..."
DOCS_DB="/home/ubuntu/docs.db"
MCP_SERVERS_FILE="/home/ubuntu/mcp-servers.json"
PROFILES=()
if [ -f "$DOCS_DB" ]; then
  PROFILES+=(--profile docs)
fi
if grep -qs 'NEO4J_URI' "$MCP_SERVERS_FILE"; then
  PROFILES+=(--profile neo4j)
else
  # Left over if an earlier config on this VM used it
  docker compose rm -sf neo4j
  docker volume ls -q --filter name=neo4j_data | xargs -r docker volume rm \
    || echo "Warning: could not remove the old Neo4j data"
fi
docker compose "${PROFILES[@]}" up -d

# 2. Wait for OpenHands API
echo "Waiting for API to be ready..."
sleep 15

until curl -f http://localhost:3000/api/v1/health > /dev/null 2>&1; do
  echo "  Waiting for OpenHands API..."
  sleep 5
done

echo "OpenHands is ready!"

SESSION_TOKEN="${SESSION_TOKEN:-default-token}"

# 3. Configure MCP servers from mcp-servers.json (if present). Replaces the stored list; an empty one clears it.
# config.toml is ignored in Docker mode; the settings API is the correct approach.
# mcp-servers.json uses the standard mcpServers format; ${NEO4J_PASSWORD} is expanded at runtime.
if [ -f "$MCP_SERVERS_FILE" ]; then
  echo "Configuring MCP servers..."
  export NEO4J_PASSWORD="${NEO4J_PASSWORD:-neo4j1234}"

  curl -s -X POST "http://localhost:3000/api/v1/settings" \
    -H "Content-Type: application/json" \
    -H "Cookie: oh-session=${SESSION_TOKEN}" \
    -d "$(envsubst < "$MCP_SERVERS_FILE" | jq '{agent_settings_diff: {mcp_config: .}}')" \
    || echo "Warning: MCP settings call failed"
else
  echo "No mcp-servers.json found, skipping MCP configuration"
fi

# 4. Configure Tavily search API key (if set). The docs database replaces live web search.
if [ -f "$DOCS_DB" ]; then
  echo "Docs database deployed, skipping Tavily"
elif [ -n "${TAVILY_API_KEY:-}" ]; then
  echo "Configuring Tavily search API key..."
  curl -s -X POST "http://localhost:3000/api/v1/settings" \
    -H "Content-Type: application/json" \
    -H "Cookie: oh-session=${SESSION_TOKEN}" \
    -d "$(jq -n --arg key "${TAVILY_API_KEY}" '{search_api_key: $key}')" \
    || echo "Warning: Tavily API key settings call failed"
fi

# 5. Configure LLM (always)
echo "Configuring LLM..."
curl -s -X POST "http://localhost:3000/api/v1/settings" \
  -H "Content-Type: application/json" \
  -H "Cookie: oh-session=${SESSION_TOKEN}" \
  -d "$(jq -n \
    --arg model "openai/${LLM_MODEL}" \
    --arg key   "${LLM_API_KEY}" \
    --arg url   "${LLM_BASE_URL}" \
    '{agent_settings_diff: {llm: {model: $model, api_key: $key, base_url: $url, supports_function_calling: true}}}')" \
  || echo "Warning: LLM settings call failed"

# 6. Configure agent settings
echo "Configuring agent settings..."
curl -s -X POST "http://localhost:3000/api/v1/settings" \
  -H "Content-Type: application/json" \
  -H "Cookie: oh-session=${SESSION_TOKEN}" \
  -d '{"agent_settings_diff": {"enable_sub_agents": false}, "user_consents_to_analytics": false}' \
  || echo "Warning: Agent settings call failed"

# 7. Disable public skills from disabled-skills.json (if present)
DISABLED_SKILLS_FILE="/home/ubuntu/disabled-skills.json"
if [ -f "$DISABLED_SKILLS_FILE" ]; then
  echo "Disabling public skills..."
  curl -s -X POST "http://localhost:3000/api/v1/settings" \
    -H "Content-Type: application/json" \
    -H "Cookie: oh-session=${SESSION_TOKEN}" \
    -d "$(jq '{disabled_skills: .}' "$DISABLED_SKILLS_FILE")" \
    || echo "Warning: Disabled skills settings call failed"
fi

# 8. Start automated conversation (only if task is set)
if [ -n "${OPENHANDS_TASK}" ]; then
  echo "Starting automated conversation..."
  curl -s -X POST "http://localhost:3000/api/v1/app-conversations/stream-start" \
    -H "Content-Type: application/json" \
    -H "Cookie: oh-session=${SESSION_TOKEN}" \
    --no-buffer \
    -d "$(jq -n --arg task "${OPENHANDS_TASK}" '{
      title: "Automated Task",
      agent_type: "default",
      initial_message: {
        role: "user",
        content: [{"type": "text", "text": $task}]
      }
    }')"
fi

echo "Setup complete! Access OpenHands at http://localhost:3000"
