#!/usr/bin/env bash
# Exports the community scores from Supabase as static files into <site>/scores/v1, replacing
# what is there. Used by every workflow that deploys the site, as a deploy replaces all of it.
#
# Usage: SUPABASE_ACCESS_TOKEN=... export_scores.sh <site directory>
set -euo pipefail

site="${1:?usage: export_scores.sh <site directory>}"
# Not a secret (it is in the app's API URL).
project_id="aahwoixjjlopftjqnner"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

curl --fail-with-body --silent --show-error --retry 3 \
  -X POST "https://api.supabase.com/v1/projects/$project_id/database/query" \
  -H "Authorization: Bearer $SUPABASE_ACCESS_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"query": "select path, body from private.score_files() order by path"}' \
  -o "$work/files.json" || { cat "$work/files.json" >&2 || true; exit 1; }

# Never publish a broken export over good files.
jq -e 'type == "array" and any(.[]; .path == "all.json" and (.body | fromjson | length > 0))
       and all(.[]; .path | test("^(all|rom/[a-z0-9_]+/-?[0-9]+)\\.json$"))
       and all(.[]; .body | fromjson | type == "array")' "$work/files.json" > /dev/null \
  || { echo "The score export is empty or malformed; not publishing it." >&2; exit 1; }

rm -rf "$site/scores"
mkdir -p "$site/scores/v1"
jq -r '.[].path' "$work/files.json" | while read -r file; do
  mkdir -p "$site/scores/v1/$(dirname "$file")"
  jq -r --arg p "$file" '.[] | select(.path == $p) | .body' "$work/files.json" > "$site/scores/v1/$file"
done
echo "Exported $(jq length "$work/files.json") score files"
