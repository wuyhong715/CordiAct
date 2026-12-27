#!/usr/bin/env bash
set -euo pipefail
python3 /volumes/install.py
export CORDIACT_BIN="$HOME/.local/bin"
export CORDIACT_NODE="$HOME/.local/opt/cordiact/current/lib/cordiact/node"
"$CORDIACT_BIN/cordiact" --version
"$CORDIACT_BIN/cordiact" plugins --json
cd /suite/tests
python3 -m unittest -v integration.Client.test_resume_and_fork integration.CodeMode.test_yield_wait_and_store \
  integration.Client.test_resume_torn_tail_and_writer_lock mcp.Mcp.test_filter_and_per_tool_approval goals.Goals.test_budget
CORDIACT_TEST_CORDI=/usr/local/bin/cordi python3 guest_bridge.py
python3 /volumes/install.py --remove
