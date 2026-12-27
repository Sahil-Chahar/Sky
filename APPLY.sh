#!/bin/sh
set -eu
# Run from the repository root after extracting an update archive over it.
if [ ! -f "settings.gradle.kts" ] || [ ! -d "app/src/main" ]; then
  echo "Error: run APPLY.sh from the Sky repository root." >&2
  exit 1
fi
echo "Sky repository root verified. Review changes with 'git status' and 'git diff' before committing."
