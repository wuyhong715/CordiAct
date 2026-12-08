#!/usr/bin/env bash
set -uo pipefail
set +e
prior_force_idle="$(adb shell dumpsys deviceidle | sed -n 's/.*mForceIdle=\(true\|false\).*/\1/p' | head -n1 | tr -d '\r')"
case "$prior_force_idle" in
  true|false) ;;
  *) echo "Cannot determine emulator force-idle state; refusing Doze instrumentation" >&2; exit 1 ;;
esac
restore_device_idle() {
  if [ "$prior_force_idle" = "false" ]; then
    adb shell cmd deviceidle unforce >/dev/null 2>&1 || true
  fi
}
trap restore_device_idle EXIT
runner_args=()
if [ "$1" = "29" ]; then
  # The stock API 29 image ships WebView 74. Exercise the WebView bridge on API 35.
  runner_args+=("-Pandroid.testInstrumentationRunnerArguments.notClass=com.cordiact.app.experience.LinuxTerminalViewTest,com.cordiact.app.render.RenderSurfaceHostTest")
fi
./gradlew connectedDebugAndroidTest --no-daemon --stacktrace --info "${runner_args[@]}"
test_exit=$?
mkdir -p app/build/sandbox-validation
adb logcat -d -s CordiActS23:I > "app/build/sandbox-validation/api-$1.log" 2>&1 || true
exit "$test_exit"
