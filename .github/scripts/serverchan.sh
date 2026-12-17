#!/usr/bin/env bash
# Send a ServerChan Max push from GitHub Actions.
#
# Environment: SERVERCHAN_SENDKEY, TITLE, SHORT, DESP (Markdown).
# A push is best effort: without a valid send key, or when the push fails,
# the script adds a warning annotation and exits successfully.
set -euo pipefail

warn() {
  echo "::warning title=$1::$2"
  exit 0
}

if [[ -z "${SERVERCHAN_SENDKEY:-}" ]]; then
  warn "ServerChan push skipped" "Set the SERVERCHAN_SENDKEY secret to enable pushes."
fi
if [[ ! "$SERVERCHAN_SENDKEY" =~ ^scx-([0-9]+)- ]]; then
  warn "ServerChan push skipped" "SERVERCHAN_SENDKEY is not a ServerChan Max key (scx-...). Check the secret."
fi
uid="${BASH_REMATCH[1]}"
echo "::add-mask::$uid"

run_url="${GITHUB_SERVER_URL}/${GITHUB_REPOSITORY}/actions/runs/${GITHUB_RUN_ID}"
desp="${DESP:-}"$'\n\n'"Check the [workflow run]($run_url) for detailed logs."

body=$(jq -n --arg title "$TITLE" --arg desp "$desp" --arg short "${SHORT:-$TITLE}" \
  '{title: $title, desp: $desp, short: $short, tags: ["GitHub"]}')
if ! response=$(curl -sS --retry 3 \
  -H "Authorization: Bearer $SERVERCHAN_SENDKEY" \
  -H "Content-Type: application/json" \
  -d "$body" \
  "https://$uid.max.ft07.com/v1/send"); then
  warn "ServerChan push failed" "Could not reach ServerChan."
fi
# The logs are public, so print only the push status, not the raw response.
status=$(jq -r 'if .pushid then "pushid=\(.pushid)" else "code=\(.code // "none") message=\(.message // "")" end' <<< "$response" 2>/dev/null) \
  || warn "ServerChan push failed" "ServerChan returned a response that is not JSON."
echo "$status"
if ! jq -e '.pushid != null' <<< "$response" > /dev/null; then
  warn "ServerChan push failed" "ServerChan rejected the push ($status). Check that SERVERCHAN_SENDKEY is correct."
fi
