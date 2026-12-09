#!/usr/bin/env bash
# Run the off-tick tests against the working-tree app, or against a git ref.
#   ./run-tests.sh            # working tree
#   ./run-tests.sh main       # the version on main (for before/after comparison)
# Needs `groovy` on PATH (and JAVA_HOME set if Java isn't installed system-wide).
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
app="$here/../Vacation Lighting Simulator.groovy"

if [[ $# -gt 0 ]]; then
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' EXIT
  git -C "$here" show "$1:Vacation Lighting Simulator/Vacation Lighting Simulator.groovy" > "$tmp/app.groovy"
  app="$tmp/app.groovy"
fi

groovy "$here/OffTickTest.groovy" "$app"
