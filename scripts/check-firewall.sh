#!/usr/bin/env bash
# Legal firewall from AGENTS.md: fails when shipped code mentions a platform ripper.
# Every pattern has a bracket in it, so this file does not match itself.
set -euo pipefail

cd "$(dirname "$0")/.."

PATTERN='yt[-_]dl[p]|ytmusicap[i]|[.]ytim[g][.]|youtub[e]|youtu[.]b[e]'
SCAN=(crates web android docker site scripts Cargo.toml Cargo.lock)

if git grep --untracked -nIiE "$PATTERN" -- "${SCAN[@]}"; then
    echo "ERROR: prohibited platform reference found (see AGENTS.md, rule 1)" >&2
    exit 1
elif [ $? -gt 1 ]; then
    echo "ERROR: firewall check could not run" >&2
    exit 2
fi
echo "Firewall check passed"
