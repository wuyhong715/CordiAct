#!/usr/bin/env bash
set -euo pipefail
test "$(uname -m)" = aarch64
test "$(id -u)" = 1000
. /etc/os-release
test "$VERSION_ID" = 13
echo "$PRETTY_NAME, $(uname -m)"
if command -v node || command -v npm; then
  echo 'Guest fixture must not have a system Node installation.'
  exit 1
fi
# Only the xdotool wrapper can see the extra test dependency.
test "$(command -v xdotool)" = /usr/local/bin/xdotool
test -e /opt/xdotool/lib/libxkbcommon.so.0
test -z "${LD_LIBRARY_PATH:-}"
for soname in libxkbcommon.so.0 libxkbcommon-x11.so.0 libxcb-xkb.so.1; do
  if test -e "/usr/lib/aarch64-linux-gnu/$soname"; then
    echo "Unexpected system keyboard library $soname"
    exit 1
  fi
done
cd /volumes
sha256sum --check SHA256SUMS
python3 install.py --check
python3 install.py
export CORDIACT_BIN="$HOME/.local/bin"
export PATH="$CORDIACT_BIN:$PATH"
export CORDIACT_TEST_PLUGIN="$HOME/.local/opt/cordiact/current/examples/cordiact-example-test-first-0.1.0.tgz"
export CORDIACT_SHOTS=/evidence
test -f "$CORDIACT_TEST_PLUGIN"
cd "$HOME/Share"
cordiact --version
cordiact-gui --version
cordiactd --version
cordiact doctor --json | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["ok"] and d["cordi"] and not d["x11"]; print(d)'
python3 /suite/tests/guest_bridge.py
python3 /suite/tests/permissions.py Permissions.test_kernel_isolation_and_restricted_publication \
  Permissions.test_cli_permissions_noninteractive_rejection_and_one_shot \
  IndependentReviewer.test_low_risk_command_and_deny_have_no_human_ticket
python3 /suite/tests/terminal.py
python3 /suite/tests/collaboration.py
CORDIACT_MEASURE_GUEST=1 xvfb-run -a -s '-screen 0 1024x640x24' \
  python3 /suite/tests/native.py Handoff.test_doctor_finds_display_and_skips_user_state \
  Handoff.test_first_client_keeps_display_until_window_opens \
  Handoff.test_type_while_waiting_for_acknowledgement \
  Handoff.test_terminal_window_review_and_results Handoff.test_official_terminal_initiates \
  Handoff.test_theme_sidebar_and_command_search Handoff.test_welcome_title_repaints_when_takeover_notice_moves_it \
  Handoff.test_compact_review_requires_last_page_and_allows_denial \
  Handoff.test_memory_and_team_panels Handoff.test_permission_controls_draft_and_connection_scope
xvfb-run -a -s '-screen 0 1024x640x24' python3 /suite/tests/desktop.py
if test -r /sys/fs/cgroup/memory.peak; then
  echo "Debian test container peak bytes $(cat /sys/fs/cgroup/memory.peak)"
fi
du -shL "$HOME/.local/opt/cordiact/current"
python3 /volumes/install.py --remove
test ! -e "$CORDIACT_BIN/cordiact"
