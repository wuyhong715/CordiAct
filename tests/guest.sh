#!/usr/bin/env bash
set -euo pipefail
python3 /volumes/install.py
export CORDIACT_BIN="$HOME/.local/bin"
export CORDIACT_NODE="$HOME/.local/opt/cordiact/current/lib/cordiact/node"
"$CORDIACT_BIN/cordiact" --version
"$CORDIACT_BIN/cordiact" plugins --json
cd /suite/tests
python3 -m unittest -v integration.Client.test_resume_and_fork integration.CodeMode.test_yield_wait_and_store
python3 /volumes/install.py --remove
