#!/usr/bin/env bash
# Lissen Smart Hermetic KVM Emulator UX/UI, R8 E2E & Visual Screenshot Gate
# Runs Compose androidTest UI/visual tests + R8 minifiedTest UiAutomator E2E
# against a deterministic local mock Audiobookshelf server (zero external network).
set -euo pipefail

ts() { date '+[%H:%M:%S]'; }
T0=$SECONDS
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

SKIP_BUILD=false
for arg in "$@"; do
  case "$arg" in
    --skip-build) SKIP_BUILD=true ;;
    *)
      echo "Unknown argument: $arg" >&2
      exit 2
      ;;
  esac
done

# One workflow matrix job runs one shard on its own single-emulator runner:
#   all           full gate (default, self-hosted / local)
#   compose       Compose UI, combinatorial, live learning, visual screenshots
#   e2e-settings  R8 settings & smart-sleep E2E
#   e2e-core      R8 login, library & playback E2E
# Class lists and expected counts are overridable (COMPOSE_CLASSES,
# MINIFIED_SETTINGS_CLASSES, MINIFIED_CORE_CLASSES, UI_MIN_*_TESTS) so a shard
# can be rebalanced or split from the workflow matrix without editing this file.
UI_SHARD="${UI_SHARD:-all}"
case "$UI_SHARD" in
  all | compose | e2e-settings | e2e-core) ;;
  *)
    echo "Unknown UI_SHARD: $UI_SHARD (expected all|compose|e2e-settings|e2e-core)" >&2
    exit 2
    ;;
esac
RUN_COMPOSE=false
RUN_SETTINGS=false
RUN_CORE=false
case "$UI_SHARD" in
  all) RUN_COMPOSE=true; RUN_SETTINGS=true; RUN_CORE=true ;;
  compose) RUN_COMPOSE=true ;;
  e2e-settings) RUN_SETTINGS=true ;;
  e2e-core) RUN_CORE=true ;;
esac

ENV_ACTIVATE="${LISSEN_ENV_ACTIVATE:-$ROOT_DIR/../env/activate-env.sh}"
if [ -f "$ENV_ACTIVATE" ]; then
  # shellcheck disable=SC1090
  source "$ENV_ACTIVATE"
  init_wt_gradle_home "$ROOT_DIR/.gradle-user-home"
  init_emulator_home "$LISSEN_ENV_DIR/user-home"
fi

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$SDK" ]; then
  echo "FAIL: ANDROID_HOME or ANDROID_SDK_ROOT must be set." >&2
  exit 1
fi
EMULATOR="$SDK/emulator/emulator"
ADB="$SDK/platform-tools/adb"
AVDMANAGER="$SDK/cmdline-tools/latest/bin/avdmanager"
if [ ! -x "$AVDMANAGER" ]; then
  AVDMANAGER="$(command -v avdmanager || true)"
fi
SYSIMG="system-images;android-34;google_apis;x86_64"
EMU_PORT="${UI_EMU_PORT:-5584}"
AVD_NAME="${UI_AVD_NAME:-lissen-smart-ui-34-${EMU_PORT}}"
SERIAL="emulator-${EMU_PORT}"
RESULTS_DIR="${UI_AUDIT_DIR:-$ROOT_DIR/build/ui-audit}"
SCREENSHOTS_DIR="$RESULTS_DIR/screenshots"
BOOT_TIMEOUT="${BOOT_TIMEOUT:-240}"
TEST_TIMEOUT="${TEST_TIMEOUT:-1200}"

if [ ! -r /dev/kvm ] || [ ! -w /dev/kvm ]; then
  echo "FAIL: /dev/kvm is not readable/writable — hardware KVM acceleration required for UI gate." >&2
  exit 1
fi
if [ ! -x "$EMULATOR" ] || [ ! -x "$ADB" ] || [ ! -d "$SDK/system-images/android-34/google_apis/x86_64" ]; then
  echo "FAIL: Android emulator, adb, or $SYSIMG missing under $SDK." >&2
  exit 1
fi
if ! command -v python3 >/dev/null 2>&1; then
  echo "FAIL: python3 not found on PATH." >&2
  exit 1
fi

if [ "$SKIP_BUILD" = false ]; then
  echo "=== $(ts) [ui_emulator] Building debug, androidTest, minified, and minifiedTest APKs ==="
  rm -rf "$ROOT_DIR/app/build/kspCaches/debugAndroidTest" "$ROOT_DIR/app/build/generated/ksp/debugAndroidTest"
  # shellcheck disable=SC2206
  GRADLE_ARGS=(${GRADLE_OFFLINE_FLAGS:---no-daemon})
  ./gradlew "${GRADLE_ARGS[@]}" -Pksp.incremental=false :app:assembleDebug :app:assembleDebugAndroidTest :app:assembleMinified :minifiedTest:assembleMinified
fi

DEBUG_APP_APK="app/build/outputs/apk/debug/app-debug.apk"
DEBUG_TEST_APK="app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
MINIFIED_APP_APK="app/build/outputs/apk/minified/app-minified.apk"
MINIFIED_TEST_APK="minifiedTest/build/outputs/apk/minified/minifiedTest-minified.apk"

REQUIRED_APKS=""
if [ "$RUN_COMPOSE" = true ]; then REQUIRED_APKS="$REQUIRED_APKS $DEBUG_APP_APK $DEBUG_TEST_APK"; fi
if [ "$RUN_SETTINGS" = true ] || [ "$RUN_CORE" = true ]; then
  REQUIRED_APKS="$REQUIRED_APKS $MINIFIED_APP_APK $MINIFIED_TEST_APK"
fi
for apk in $REQUIRED_APKS; do
  if [ ! -f "$apk" ]; then
    echo "FAIL: Missing APK $apk" >&2
    exit 1
  fi
done

rm -rf "$RESULTS_DIR"
mkdir -p "$SCREENSHOTS_DIR"

EMU_RUN_HOME="${EMU_HOME:-$HOME}"
AVD_DIR="${ANDROID_AVD_HOME:-$EMU_RUN_HOME/.android/avd}"
mkdir -p "$AVD_DIR" "$EMU_RUN_HOME/.android"

MOCK_PID=""
EMU_PID=""
LOGCAT_PID=""

run_adb() {
  HOME="$EMU_RUN_HOME" "$ADB" "$@"
}

cleanup() {
  local rc=$?
  set +e
  [ -n "$LOGCAT_PID" ] && kill "$LOGCAT_PID" 2>/dev/null || true
  [ -n "$MOCK_PID" ] && kill "$MOCK_PID" 2>/dev/null || true
  if [ -n "$EMU_PID" ]; then
    timeout 15 env HOME="$EMU_RUN_HOME" "$ADB" -s "$SERIAL" emu kill >/dev/null 2>&1 || true
    for _ in $(seq 1 15); do
      kill -0 "$EMU_PID" 2>/dev/null || break
      sleep 1
    done
    kill "$EMU_PID" 2>/dev/null || true
    sleep 2
    kill -0 "$EMU_PID" 2>/dev/null && kill -9 "$EMU_PID" 2>/dev/null || true
  fi
  pkill -f "avd ${AVD_NAME}([[:space:]]|$)" 2>/dev/null || true
  exit "$rc"
}
trap 'exit 130' INT
trap 'exit 143' TERM
trap cleanup EXIT

echo "=== $(ts) [ui_emulator] Starting deterministic local mock Audiobookshelf server ==="
PORT_FILE="$RESULTS_DIR/mock_abs.port"
python3 "$ROOT_DIR/scripts/mock_abs_server.py" --host 127.0.0.1 --port 0 --port-file "$PORT_FILE" >"$RESULTS_DIR/mock_abs.log" 2>&1 &
MOCK_PID=$!
for _ in $(seq 1 30); do
  [ -s "$PORT_FILE" ] && break
  kill -0 "$MOCK_PID" 2>/dev/null || break
  sleep 0.2
done
MOCK_PORT=""
if [ -s "$PORT_FILE" ]; then
  MOCK_PORT="$(tr -d '\r\n' < "$PORT_FILE")"
fi
if [ -z "$MOCK_PORT" ] || ! kill -0 "$MOCK_PID" 2>/dev/null; then
  echo "FAIL: Mock ABS server failed to bind port" >&2
  cat "$RESULTS_DIR/mock_abs.log" >&2 || true
  exit 1
fi
if ! python3 -c "import urllib.request, sys; sys.exit(0 if urllib.request.urlopen('http://127.0.0.1:${MOCK_PORT}/healthz', timeout=3).status == 200 else 1)"; then
  echo "FAIL: Mock ABS /healthz probe failed on port ${MOCK_PORT}" >&2
  cat "$RESULTS_DIR/mock_abs.log" >&2 || true
  exit 1
fi
E2E_HOST="${E2E_HOST_OVERRIDE:-http://10.0.2.2:${MOCK_PORT}}"
echo "[ui_emulator] Mock ABS listening on 127.0.0.1:${MOCK_PORT} (guest URL: ${E2E_HOST})"

reset_mock_abs() {
  python3 -c "import urllib.request; urllib.request.urlopen(urllib.request.Request('http://127.0.0.1:${MOCK_PORT}/__reset', method='POST'), timeout=5).read()" >/dev/null
}

if [ ! -f "$AVD_DIR/${AVD_NAME}.ini" ]; then
  if [ -z "$AVDMANAGER" ] || [ ! -x "$AVDMANAGER" ]; then
    echo "FAIL: avdmanager not found to create AVD ${AVD_NAME}." >&2
    exit 1
  fi
  echo "=== $(ts) [ui_emulator] Creating AVD ${AVD_NAME} (pixel_6, API 34) ==="
  HOME="$EMU_RUN_HOME" ANDROID_AVD_HOME="$AVD_DIR" "$AVDMANAGER" create avd -n "$AVD_NAME" -k "$SYSIMG" -d pixel_6 --force <<<"no" >/dev/null
fi
run_adb start-server >/dev/null
timeout 10 env HOME="$EMU_RUN_HOME" "$ADB" -s "$SERIAL" emu kill >/dev/null 2>&1 || true
pkill -f "avd ${AVD_NAME}([[:space:]]|$)" 2>/dev/null || true
for _ in $(seq 1 10); do
  pgrep -f "avd ${AVD_NAME}([[:space:]]|$)" >/dev/null 2>&1 || break
  sleep 0.5
done
CFG="$AVD_DIR/${AVD_NAME}.avd/config.ini"
rm -f "$AVD_DIR/${AVD_NAME}.avd/multiinstance.lock" "$AVD_DIR/${AVD_NAME}.avd/"*.lock
set_cfg() {
  if grep -qE "^[[:space:]]*$1[[:space:]]*=" "$CFG"; then
    sed -i -E "s|^[[:space:]]*$1[[:space:]]*=.*|$1=$2|" "$CFG"
  else
    echo "$1=$2" >> "$CFG"
  fi
}
set_cfg hw.ramSize "4096"
set_cfg vm.heapSize "512M"
set_cfg disk.dataPartition.size "4096M"
set_cfg hw.keyboard "yes"

echo "=== $(ts) [ui_emulator] Booting headless KVM emulator ${SERIAL} ==="
HOME="$EMU_RUN_HOME" ANDROID_AVD_HOME="$AVD_DIR" "$EMULATOR" \
  -avd "$AVD_NAME" \
  -port "$EMU_PORT" \
  -memory 4096 \
  -cores 4 \
  -accel on \
  -no-window \
  -no-audio \
  -no-boot-anim \
  -no-snapshot \
  -gpu swiftshader_indirect \
  >"$RESULTS_DIR/emulator.log" 2>&1 &
EMU_PID=$!

DEADLINE=$((SECONDS + BOOT_TIMEOUT))
SEEN=0
while [ $SECONDS -lt $DEADLINE ]; do
  if [ "$(run_adb -s "$SERIAL" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; then
    SEEN=$((SEEN + 1))
    if [ "$SEEN" -ge 2 ]; then
      echo "[ui_emulator] ${SERIAL} booted in $((SECONDS - T0))s"
      break
    fi
  else
    SEEN=0
  fi
  if ! kill -0 "$EMU_PID" 2>/dev/null; then
    echo "FAIL: Emulator exited during boot; tail:" >&2
    tail -n 40 "$RESULTS_DIR/emulator.log" >&2 || true
    exit 1
  fi
  sleep 3
done
if [ "$SEEN" -lt 2 ]; then
  echo "FAIL: Emulator boot timed out after ${BOOT_TIMEOUT}s" >&2
  tail -n 40 "$RESULTS_DIR/emulator.log" >&2 || true
  exit 1
fi

prepare_device() {
  run_adb -s "$SERIAL" shell input keyevent KEYCODE_WAKEUP || true
  run_adb -s "$SERIAL" shell wm dismiss-keyguard || true
  run_adb -s "$SERIAL" shell settings put global hide_error_dialogs 1
  run_adb -s "$SERIAL" shell settings put global window_animation_scale 0
  run_adb -s "$SERIAL" shell settings put global transition_animation_scale 0
  run_adb -s "$SERIAL" shell settings put global animator_duration_scale 0
}

run_instrumentation() {
  local label="$1" instr="$2" outfile="$3" min_tests="$4"
  shift 4
  local started=$SECONDS
  echo "=== $(ts) [ui_emulator] Running ${label} ==="
  set +e
  timeout --kill-after=60s "$TEST_TIMEOUT" env HOME="$EMU_RUN_HOME" "$ADB" -s "$SERIAL" shell am instrument -w "$@" "$instr" >"$outfile" 2>&1
  local rc=$?
  set -e
  tail -n 20 "$outfile"
  local test_count
  test_count="$(sed -nE 's/^OK \(([0-9]+) tests?\).*/\1/p' "$outfile" | tail -n 1)"
  if [ "$rc" -ne 0 ] || grep -q "FAILURES!!!" "$outfile" || [ -z "$test_count" ] || [ "$test_count" -lt "$min_tests" ]; then
    echo "FAIL: ${label} failed (rc=${rc}, observed=${test_count:-0}, min=${min_tests}). Full output: $outfile" >&2
    cat "$outfile" >&2
    exit 1
  fi
  local elapsed=$((SECONDS - started))
  echo "[ui_emulator] ${label}: ${test_count} tests in ${elapsed}s"
  echo "shard=${UI_SHARD} label=\"${label}\" tests=${test_count} seconds=${elapsed}" >>"$RESULTS_DIR/shard-summary.txt"
}

prepare_device
run_adb -s "$SERIAL" logcat -c || true
run_adb -s "$SERIAL" logcat -v time >"$RESULTS_DIR/logcat.txt" 2>&1 &
LOGCAT_PID=$!

if [ "$RUN_COMPOSE" = false ]; then
  echo "=== $(ts) [ui_emulator] Compose shard disabled (UI_SHARD=$UI_SHARD) ==="
else
echo "=== $(ts) [ui_emulator] Installing debug + androidTest APKs ==="
run_adb -s "$SERIAL" uninstall com.triplicatebio.lissen.debug >/dev/null 2>&1 || true
run_adb -s "$SERIAL" uninstall com.triplicatebio.lissen.debug.test >/dev/null 2>&1 || true
run_adb -s "$SERIAL" install -r "$DEBUG_APP_APK" >/dev/null
run_adb -s "$SERIAL" install -r -t "$DEBUG_TEST_APK" >/dev/null
run_adb -s "$SERIAL" shell cmd package compile -m speed -f com.triplicatebio.lissen.debug >/dev/null || true

reset_mock_abs
# HostChangeAcceptanceTest MUST stay last in COMPOSE_CLASSES so its AccountDataResetter.reset() cannot contaminate siblings.
COMPOSE_CLASSES="${COMPOSE_CLASSES:-org.grakovne.lissen.ui.screens.settings.advanced.SleepTimerSettingsScreenTest,org.grakovne.lissen.ui.screens.settings.advanced.SmartSleepUxVisualAndroidTest,org.grakovne.lissen.ui.screens.settings.advanced.SmartSleepCombinatorialAndroidTest,org.grakovne.lissen.ui.screens.settings.advanced.SmartSleepPreferencesAndBackupAndroidTest,org.grakovne.lissen.ui.screens.settings.advanced.SmartSleepLiveLearningAndroidTest,org.grakovne.lissen.ui.screens.settings.advanced.SmartSleepSignalControlsAndroidTest,org.grakovne.lissen.logging.SafExportFileSinkAndroidTest,org.grakovne.lissen.ui.screens.settings.advanced.OpenConfigDocumentContractAndroidTest,org.grakovne.lissen.ui.screens.settings.advanced.AdvancedExportUiAndroidTest,org.grakovne.lissen.playback.smart.AmbientTailVolumeAndroidTest,org.grakovne.lissen.ui.components.LissenToggleTest,org.grakovne.lissen.ui.components.slider.CommonSliderEdgeLabelTest,org.grakovne.lissen.ui.screens.settings.composable.EqualizerSettingsComposableTest,org.grakovne.lissen.ui.SettingsE2ETest,org.grakovne.lissen.ui.SleepTimerSettingsE2ETest,org.grakovne.lissen.ui.RewindOnPauseSettingsE2ETest,org.grakovne.lissen.ui.CacheSettingsE2ETest,org.grakovne.lissen.ui.ConfigBackupE2ETest,org.grakovne.lissen.ui.LandscapeE2ETest,org.grakovne.lissen.ui.PlayerE2ETest#player_playsASelectedChapterAfterDownloadingOnlyTheCurrentOne,org.grakovne.lissen.ui.PlayerE2ETest#player_normalizesInconsistentServerChapters,org.grakovne.lissen.playback.MediaLibrarySessionCallbackTest,org.grakovne.lissen.playback.RewindOnPauseAcceptanceTest,org.grakovne.lissen.playback.RewindOnPauseAtTheEndAcceptanceTest,org.grakovne.lissen.playback.ForegroundRefreshAcceptanceTest,org.grakovne.lissen.playback.ChapterFileBoundaryTest,org.grakovne.lissen.content.cache.persistent.ContentCachingRollbackIntegrationTest,org.grakovne.lissen.ui.DefaultTimerActivationE2ETest,org.grakovne.lissen.ui.screens.library.LibraryGridScreenTest,org.grakovne.lissen.ui.screens.library.composables.LibraryGridComposableTest,org.grakovne.lissen.ui.screens.player.composable.TrackControlGeometryTest,org.grakovne.lissen.ui.components.slider.SleepTimerSliderTest,org.grakovne.lissen.ui.screens.player.composable.TimerComposableTest,org.grakovne.lissen.content.cache.persistent.LocalCacheStorageMigrationTest,org.grakovne.lissen.content.cache.persistent.api.CachedBookGroupingTest,org.grakovne.lissen.content.cache.persistent.api.CatalogRepositoryTest,org.grakovne.lissen.content.cache.persistent.ContentCachingNotificationServiceTest,org.grakovne.lissen.ui.components.BookCoverCarouselTest,org.grakovne.lissen.ui.navigation.SeriesRouteTest,org.grakovne.lissen.ui.screens.common.BookActionSheetTest,org.grakovne.lissen.ui.screens.common.SeriesActionSheetTest,org.grakovne.lissen.ui.screens.series.SeriesScreenTest,org.grakovne.lissen.ui.screens.library.composables.ContinueListeningComposableTest,org.grakovne.lissen.ui.screens.library.composables.SeriesComposableTest,org.grakovne.lissen.ui.screens.player.composable.MediaDetailComposableTest,org.grakovne.lissen.ui.screens.player.composable.TrackDetailsComposableTest,org.grakovne.lissen.ui.screens.player.composable.DownloadsComposableTest,org.grakovne.lissen.ui.SeriesE2ETest,org.grakovne.lissen.ui.ContinueListeningE2ETest,org.grakovne.lissen.ui.DownloadControlE2ETest,org.grakovne.lissen.ui.screens.visual.SeriesExperienceUxVisualAndroidTest,org.grakovne.lissen.playback.smart.SmartSleepChimePlayerAndroidTest,org.grakovne.lissen.content.cache.persistent.FinishedMarkTransactionTest,org.grakovne.lissen.content.cache.persistent.dao.CachedFinishedMarkDaoTest,org.grakovne.lissen.ui.screens.player.composable.PlayerSettingsComposableTest,org.grakovne.lissen.ui.screens.visual.PlayerSettingsUxVisualAndroidTest,org.grakovne.lissen.ui.screens.visual.AuthorOrderingUxVisualAndroidTest,org.grakovne.lissen.playback.LocalFallbackDataSourceTest,org.grakovne.lissen.playback.LissenDataSourceFactoryIntegrationTest,org.grakovne.lissen.playback.LocalFirstCacheIntegrationTest,org.grakovne.lissen.content.cache.persistent.LocalFirstRoomOutboxIntegrationTest,org.grakovne.lissen.ui.LocalFirstPlaybackE2ETest,org.grakovne.lissen.playback.PlaybackNavigationAcceptanceTest,org.grakovne.lissen.ui.HostChangeAcceptanceTest}"
run_instrumentation \
  "Compose UI, Combinatorial, Live Learning, Visual Screenshot, Old Settings & Playback androidTest" \
  "com.triplicatebio.lissen.debug.test/org.grakovne.lissen.HiltTestRunner" \
  "$RESULTS_DIR/android_test.txt" \
  "${UI_MIN_TESTS:-436}" \
  -e class "$COMPOSE_CLASSES" \
  -e e2eHost "$E2E_HOST" \
  -e e2eUsername "demo" \
  -e e2ePassword "demo"

echo "=== $(ts) [ui_emulator] Pulling Compose visual audit screenshots ==="
REMOTE_COMPOSE_DIR="/sdcard/Android/data/com.triplicatebio.lissen.debug/files/ui-audit/screenshots"
if run_adb -s "$SERIAL" shell "test -d '$REMOTE_COMPOSE_DIR'" 2>/dev/null; then
  while IFS= read -r f; do
    [ -n "$f" ] || continue
    run_adb -s "$SERIAL" pull "$REMOTE_COMPOSE_DIR/$f" "$SCREENSHOTS_DIR/$f" >/dev/null
  done < <(run_adb -s "$SERIAL" shell "ls -1 '$REMOTE_COMPOSE_DIR'" | tr -d '\r')
fi
run_adb -s "$SERIAL" uninstall com.triplicatebio.lissen.debug >/dev/null 2>&1 || true
run_adb -s "$SERIAL" uninstall com.triplicatebio.lissen.debug.test >/dev/null 2>&1 || true
fi

if [ "$RUN_SETTINGS" = true ] || [ "$RUN_CORE" = true ]; then
echo "=== $(ts) [ui_emulator] Installing R8 minified + minifiedTest APKs ==="
run_adb -s "$SERIAL" uninstall com.triplicatebio.lissen.minified >/dev/null 2>&1 || true
run_adb -s "$SERIAL" uninstall org.grakovne.lissen.minifiedtest >/dev/null 2>&1 || true
run_adb -s "$SERIAL" install "$MINIFIED_APP_APK" >/dev/null
run_adb -s "$SERIAL" install -t "$MINIFIED_TEST_APK" >/dev/null
run_adb -s "$SERIAL" shell cmd package compile -m speed -f com.triplicatebio.lissen.minified >/dev/null || true
prepare_device
fi

pull_r8_screenshots() {
  local remote_e2e_dir="/sdcard/Android/data/org.grakovne.lissen.minifiedtest/files"
  if run_adb -s "$SERIAL" shell "test -d '$remote_e2e_dir'" 2>/dev/null; then
    while IFS= read -r f; do
      [ -n "$f" ] || continue
      local base
      base="$(basename "$f")"
      [ -n "$base" ] || continue
      run_adb -s "$SERIAL" pull "$f" "$SCREENSHOTS_DIR/$base" >/dev/null
    done < <(run_adb -s "$SERIAL" shell "ls -1 '$remote_e2e_dir'/*.png 2>/dev/null || true" | tr -d '\r')
  fi
}

if [ "$RUN_SETTINGS" = false ]; then
  echo "=== $(ts) [ui_emulator] Settings E2E shard disabled (UI_SHARD=$UI_SHARD) ==="
else
reset_mock_abs
MINIFIED_SETTINGS_CLASSES="${MINIFIED_SETTINGS_CLASSES:-org.grakovne.lissen.minifiedtest.SettingsFlowE2ETest,org.grakovne.lissen.minifiedtest.SettingsGapsE2ETest}"
run_instrumentation \
  "R8 Minified Settings & Smart Sleep E2E" \
  "org.grakovne.lissen.minifiedtest/androidx.test.runner.AndroidJUnitRunner" \
  "$RESULTS_DIR/minified_settings_e2e.txt" \
  "${UI_MIN_TESTS:-21}" \
  -e class "$MINIFIED_SETTINGS_CLASSES" \
  -e e2eHost "$E2E_HOST" \
  -e e2eUsername "demo" \
  -e e2ePassword "demo"
pull_r8_screenshots
fi

if [ "$RUN_CORE" = false ]; then
  echo "=== $(ts) [ui_emulator] Core E2E shard disabled (UI_SHARD=$UI_SHARD) ==="
else
reset_mock_abs
# MarkFinishedE2ETest MUST stay last in MINIFIED_CORE_CLASSES so book-3 mutations cannot pollute earlier tests.
MINIFIED_CORE_CLASSES="${MINIFIED_CORE_CLASSES:-org.grakovne.lissen.minifiedtest.LoginFlowE2ETest,org.grakovne.lissen.minifiedtest.LibraryFlowE2ETest,org.grakovne.lissen.minifiedtest.PlaybackFlowE2ETest,org.grakovne.lissen.minifiedtest.PlayerGapsE2ETest,org.grakovne.lissen.minifiedtest.PlayerTabsFlowE2ETest,org.grakovne.lissen.minifiedtest.PlayerBookmarksDownloadsE2ETest,org.grakovne.lissen.minifiedtest.SeriesExperienceE2ETest,org.grakovne.lissen.minifiedtest.MarkFinishedE2ETest}"
run_instrumentation \
  "R8 Minified Login, Library & Playback E2E" \
  "org.grakovne.lissen.minifiedtest/androidx.test.runner.AndroidJUnitRunner" \
  "$RESULTS_DIR/minified_core_e2e.txt" \
  "${UI_MIN_TESTS:-44}" \
  -e class "$MINIFIED_CORE_CLASSES" \
  -e e2eHost "$E2E_HOST" \
  -e e2eUsername "demo" \
  -e e2ePassword "demo"
fi

echo "=== $(ts) [ui_emulator] Pulling R8 E2E screenshots ==="
pull_r8_screenshots

COMPOSE_PNG_COUNT="$(find "$SCREENSHOTS_DIR" -maxdepth 1 -name '[0-9][0-9]_*.png' -size +1024c | wc -l)"
PNG_COUNT="$(find "$SCREENSHOTS_DIR" -maxdepth 1 -name '*.png' -size +1024c | wc -l)"
echo "=== $(ts) [ui_emulator] Captured ${PNG_COUNT} screenshots (${COMPOSE_PNG_COUNT} Compose + R8 E2E) in ${SCREENSHOTS_DIR} ==="
if [ "$UI_SHARD" = all ]; then
if [ "$COMPOSE_PNG_COUNT" -lt 86 ]; then
  echo "FAIL: Expected at least 86 valid Compose audit PNG screenshots ([0-9][0-9]_*.png), found ${COMPOSE_PNG_COUNT}" >&2
  exit 1
fi
if [ "$PNG_COUNT" -lt 97 ]; then
  echo "FAIL: Expected at least 97 valid PNG screenshots, found ${PNG_COUNT}" >&2
  exit 1
fi
for required_png in \
  e2e_01_timer_settings.png \
  e2e_02_tuning_sheet.png \
  e2e_03_multipliers_sheet.png \
  e2e_04_ambient_sheet.png \
  e2e_05_travel_sheet.png \
  e2e_06_telemetry_sheet.png \
  e2e_07_player_smart_timer.png \
  e2e_08_travel_denied.png \
  e2e_09_reset_chime_sheet.png; do
  if [ ! -s "$SCREENSHOTS_DIR/$required_png" ]; then
    echo "FAIL: Required R8 E2E screenshot missing or empty: $required_png" >&2
    exit 1
  fi
done
elif [ "$RUN_COMPOSE" = true ]; then
  if [ "$COMPOSE_PNG_COUNT" -lt "${UI_MIN_COMPOSE_PNGS:-86}" ]; then
    echo "FAIL: Expected at least ${UI_MIN_COMPOSE_PNGS:-86} valid Compose audit PNG screenshots, found ${COMPOSE_PNG_COUNT}" >&2
    exit 1
  fi
else
  # R8 E2E shards: the min-test assertion is the gate; screenshots from all shards are audited together from the uploaded artifacts.
  if [ "$PNG_COUNT" -lt "${UI_MIN_PNGS:-1}" ]; then
    echo "FAIL: Expected at least ${UI_MIN_PNGS:-1} R8 E2E PNG screenshots, found ${PNG_COUNT}" >&2
    exit 1
  fi
fi
ls -lh "$SCREENSHOTS_DIR"/*.png 2>/dev/null || true

cat "$RESULTS_DIR/shard-summary.txt" 2>/dev/null || true
echo "=== $(ts) [ui_emulator] LIVE KVM EMULATOR UX/UI & R8 E2E GATE PASSED (shard=${UI_SHARD}, $((SECONDS - T0))s) ==="
