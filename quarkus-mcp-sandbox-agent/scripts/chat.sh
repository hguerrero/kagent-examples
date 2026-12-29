#!/usr/bin/env bash
# A tiny chat client for the agent's /chat endpoint.
#
#   ./scripts/chat.sh [session-id]
#
# The session id picks the chat memory and the sandbox. Use the same id again later to come back
# to the same conversation and the same sandbox. Needs curl and jq.
set -euo pipefail

SESSION="${1:-demo}"
AGENT_URL="${AGENT_URL:-http://localhost:8080}"
command -v jq >/dev/null || { echo "missing required tool: jq" >&2; exit 1; }

echo "Session '$SESSION' on $AGENT_URL. Ctrl-D to quit."
while IFS= read -r -p "you> " line; do
  [ -n "$line" ] || continue
  curl -sS -m 300 -X POST "$AGENT_URL/chat/$SESSION" -H 'Content-Type: text/plain' --data-binary "$line" \
    | jq -r '"\nagent> \(.reply // .error)\n         [sandbox \(.sandbox.id // "none"): \(.sandbox.state // "-")]\n"'
done
echo
