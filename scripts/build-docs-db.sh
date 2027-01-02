#!/bin/bash
# Index a folder of documents (Markdown, HTML, PDF, Office, ...) into one SQLite file.
# The result is passed to `compose.py --docs-db` and served to the agent by docs-mcp-server.
# Indexing runs in Docker without network access and without an embedding model.
#
# Usage: build-docs-db.sh <folder> [output-file]   (default output: out/docs.db)
set -euo pipefail

# Keep in step with images/openhands/assets/docker-compose.yml
IMAGE="ghcr.io/arabold/docs-mcp-server:3.9.0"
MAX_DOCUMENT_BYTES=$((200 * 1024 * 1024))

if [ $# -lt 1 ] || [ $# -gt 2 ]; then
  echo "Usage: $0 <folder> [output-file]" >&2
  exit 1
fi
if [ ! -d "$1" ]; then
  echo "Error: not a folder: $1" >&2
  exit 1
fi

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
FOLDER="$(cd "$1" && pwd -P)"
OUT="${2:-$REPO_ROOT/out/docs.db}"
mkdir -p "$(dirname "$OUT")"
OUT="$(cd "$(dirname "$OUT")" && pwd -P)/$(basename "$OUT")"
if [ -d "$OUT" ]; then
  echo "Error: output is a folder: $OUT" >&2
  exit 1
fi

STORE="$(mktemp -d "$(dirname "$OUT")/.docs-db-XXXXXX")"
trap 'rm -rf "$STORE"' EXIT

run() {
  docker run --rm --network none --user "$(id -u):$(id -g)" \
    --mount "type=bind,source=$STORE,target=/data" "$@"
}

# Any --exclude-pattern replaces the defaults, which silently skip changelogs, tests, etc.
run --mount "type=bind,source=$FOLDER,target=/docs,readonly" \
  -e XDG_CONFIG_HOME=/tmp \
  -e DOCS_MCP_TELEMETRY=false \
  -e DOCS_MCP_SCRAPER_SECURITY_FILE_ACCESS_ALLOWED_ROOTS=/docs \
  -e DOCS_MCP_SCRAPER_DOCUMENT_MAX_SIZE="$MAX_DOCUMENT_BYTES" \
  "$IMAGE" scrape docs file:///docs \
  --no-logo --no-respect-gitignore --max-depth 1000 --max-pages 1000000 \
  --exclude-pattern '**/.DS_Store'

# Fold the WAL into the single file so it can be mounted read-only, and list the indexed paths
indexed="$(run --entrypoint node "$IMAGE" -e '
  const db = require("better-sqlite3")("/data/documents.db");
  db.pragma("journal_mode = DELETE");
  db.exec("VACUUM");
  for (const { url } of db.prepare("SELECT url FROM pages WHERE chunk_count > 0").all())
    console.log(decodeURIComponent(url).replace("file:///docs/", ""));
  db.close();
')"
if [ -z "$indexed" ]; then
  echo "Error: no document was indexed" >&2
  exit 1
fi
mv -f "$STORE/documents.db" "$OUT"

declare -A known
while IFS= read -r path; do
  known["$path"]=1
  # Archives are indexed by entry (<archive>/<entry>), so the parents count as indexed too
  while [[ "$path" == */* ]]; do
    path="${path%/*}"
    known["$path"]=1
  done
done <<< "$indexed"

skipped=0
while IFS= read -r -d '' file; do
  if [ -z "${known["$file"]:-}" ]; then
    echo "Warning: not indexed: $file" >&2
    skipped=$((skipped + 1))
  fi
done < <(cd "$FOLDER" && find . -type f -printf '%P\0' | sort -z)

echo "$OUT: $(wc -l <<< "$indexed") pages indexed, $skipped files skipped"
