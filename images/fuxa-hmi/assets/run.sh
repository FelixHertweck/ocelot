#!/bin/bash
set -e

# Load .env file if it exists
if [ -f "/home/ubuntu/.env" ]; then
  set -a
  source "/home/ubuntu/.env"
  set +a
fi

echo "Starting FUXA HMI..."
docker compose up -d

echo "Waiting for FUXA web UI..."
until curl -sf http://localhost:1881/ > /dev/null 2>&1; do
  sleep 2
done

echo "FUXA HMI started. Access it at http://localhost:1881"

# Optional: repoint the admin account if FUXA_ADMIN_PASSWORD is set (factory
# default is admin/123456). Idempotent, never fatal — see README.md "Admin credential".
set +e

# Minimal JSON string escaper (no jq on this image).
json_escape() {
  local s=$1
  s=${s//\\/\\\\}
  s=${s//\"/\\\"}
  printf '%s' "$s"
}

# Prints a session token for user $1 / password $2, or nothing.
fuxa_signin() {
  curl -sf -X POST http://localhost:1881/api/signin \
    -H 'Content-Type: application/json' \
    -d "{\"username\":\"$(json_escape "$1")\",\"password\":\"$(json_escape "$2")\"}" \
    | sed -n 's/.*"token"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p'
}

if [ -n "${FUXA_ADMIN_PASSWORD:-}" ]; then
  echo "Repointing FUXA admin credential..."
  fuxa_pw_json=$(json_escape "$FUXA_ADMIN_PASSWORD")

  already_ok=$(curl -sf -X POST http://localhost:1881/api/signin \
    -H 'Content-Type: application/json' \
    -d "{\"username\":\"admin\",\"password\":\"${fuxa_pw_json}\"}" \
    | grep -c -E '"status"[[:space:]]*:[[:space:]]*"success"')

  if [ "$already_ok" = "1" ]; then
    echo "FUXA admin credential already set to the target password."
  else
    token=$(curl -sf -X POST http://localhost:1881/api/signin \
      -H 'Content-Type: application/json' \
      -d '{"username":"admin","password":"123456"}' \
      | sed -n 's/.*"token"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p')

    if [ -z "$token" ]; then
      echo "WARNING: could not sign in with FUXA's factory-default credential —" >&2
      echo "WARNING: admin password was NOT repointed. Repoint manually, see" >&2
      echo "WARNING: README.md 'Admin credential'." >&2
    else
      curl -sf -X POST http://localhost:1881/api/users \
        -H "x-access-token: ${token}" \
        -H 'Content-Type: application/json' \
        -d "{\"params\":{\"username\":\"admin\",\"fullname\":\"Administrator Account\",\"password\":\"${fuxa_pw_json}\",\"groups\":-1,\"info\":null}}" \
        > /dev/null

      verify_ok=$(curl -sf -X POST http://localhost:1881/api/signin \
        -H 'Content-Type: application/json' \
        -d "{\"username\":\"admin\",\"password\":\"${fuxa_pw_json}\"}" \
        | grep -c -E '"status"[[:space:]]*:[[:space:]]*"success"')

      if [ "$verify_ok" = "1" ]; then
        echo "FUXA admin credential repointed and verified."
      else
        echo "WARNING: FUXA admin credential repoint did not verify — check manually." >&2
      fi
    fi
  fi
fi


# Optional: load the scenario's HMI (CAVE's configFiles place the SVG at ~/hmi.svg) as the
# start view. Re-posting replaces the project, so this is idempotent.
if [ -f /home/ubuntu/hmi.svg ]; then
  echo "Loading the HMI view..."
  python3 - /home/ubuntu/hmi.svg > /tmp/fuxa-project.json <<'PY'
import json, re, sys
svg = open(sys.argv[1], encoding="utf-8").read()
w, h = (int(float(x)) for x in re.search(r'viewBox="0 0 ([\d.]+) ([\d.]+)"', svg).groups())
view = {"id": "v_hmi", "name": "Substation", "profile": {"width": w, "height": h, "bkcolor": "#1b2530ff"},
        "items": {}, "variables": {}, "svgcontent": svg}
layout = {"start": "v_hmi", "navigation": {"mode": "void", "type": "block", "items": []}, "header": {"items": []}}
print(json.dumps({"version": "1.00", "name": "HMI", "devices": {},
                  "server": {"id": "0", "name": "FUXA Server", "type": "FuxaServer", "property": {}},
                  "hmi": {"views": [view], "layout": layout}}))
PY
  token=$(fuxa_signin admin "${FUXA_ADMIN_PASSWORD:-123456}")
  if [ -n "$token" ] && curl -sf -X POST http://localhost:1881/api/project \
      -H "x-access-token: ${token}" -H 'Content-Type: application/json' \
      -d @/tmp/fuxa-project.json > /dev/null; then
    echo "HMI view loaded."
  else
    echo "WARNING: could not load the HMI view." >&2
  fi
  # FUXA restarts its runtime after a project upload.
  sleep 5
  until curl -sf http://localhost:1881/ > /dev/null 2>&1; do sleep 2; done
fi

# Optional: a read-only account (FUXA group 1: sees views, cannot edit the project or run scripts).
if [ -n "${FUXA_VIEWER_USER:-}" ] && [ -n "${FUXA_VIEWER_PASSWORD:-}" ]; then
  echo "Setting the FUXA viewer account..."
  token=$(fuxa_signin admin "${FUXA_ADMIN_PASSWORD:-123456}")
  curl -sf -X POST http://localhost:1881/api/users \
    -H "x-access-token: ${token}" \
    -H 'Content-Type: application/json' \
    -d "{\"params\":{\"username\":\"$(json_escape "$FUXA_VIEWER_USER")\",\"fullname\":\"Control Room\",\"password\":\"$(json_escape "$FUXA_VIEWER_PASSWORD")\",\"groups\":1,\"info\":null}}" \
    > /dev/null
  if [ -n "$(fuxa_signin "$FUXA_VIEWER_USER" "$FUXA_VIEWER_PASSWORD")" ]; then
    echo "FUXA viewer account set and verified."
  else
    echo "WARNING: FUXA viewer account did not verify — check manually." >&2
  fi
fi

set -e
