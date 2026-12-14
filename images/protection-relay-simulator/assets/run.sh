#!/bin/bash
set -e

# Load .env file if it exists (e.g. IED_NAME per relay instance)
if [ -f "/home/ubuntu/.env" ]; then
  set -a
  source "/home/ubuntu/.env"
  set +a
fi

echo "Starting Protection Relay Simulator..."
docker compose up -d

echo "Protection Relay Simulator started. Health is managed by Docker's built-in healthcheck."
