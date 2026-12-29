#!/usr/bin/env bash
# Lissen Smart 7-Stage Pre-PR & Release Compound Gate (modeled on VarDictRust harness/pr_check.sh)
set -euo pipefail

ts() { date '+[%H:%M:%S]'; }
T0=$SECONDS
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

SKIP_EMULATOR=false
for arg in "$@"; do
  case "$arg" in
    --skip-emulator) SKIP_EMULATOR=true ;;
    *)
      echo "Unknown argument: $arg" >&2
      exit 2
      ;;
  esac
done

if [ "$SKIP_EMULATOR" = false ]; then
  if [ ! -r /dev/kvm ] || [ ! -w /dev/kvm ]; then
    echo "FAIL: /dev/kvm is not readable/writable — pass --skip-emulator only for partial Stages 1-6 checks." >&2
    exit 1
  fi
fi

GRADLE_ARGS=(--no-daemon)
ENV_ACTIVATE="${LISSEN_ENV_ACTIVATE:-$ROOT_DIR/../env/activate-env.sh}"
if [ -f "$ENV_ACTIVATE" ]; then
  # shellcheck disable=SC1090
  source "$ENV_ACTIVATE"
  init_wt_gradle_home "$ROOT_DIR/.gradle-user-home"
  # shellcheck disable=SC2206
  GRADLE_ARGS=($GRADLE_OFFLINE_FLAGS)
fi

echo "=== $(ts) [pr_check 1/7] Kotlin style & lint (kotlinter) ==="
./gradlew "${GRADLE_ARGS[@]}" lintKotlin

echo "=== $(ts) [pr_check 2/7] Pure JUnit 5 unit & simulated-learning tests ==="
./gradlew "${GRADLE_ARGS[@]}" :app:testDebugUnitTest

echo "=== $(ts) [pr_check 3/7] Debug APK & Compose/Hilt androidTest build ==="
rm -rf "$ROOT_DIR/app/build/kspCaches/debugAndroidTest" "$ROOT_DIR/app/build/generated/ksp/debugAndroidTest"
./gradlew "${GRADLE_ARGS[@]}" -Pksp.incremental=false :app:assembleDebug :app:assembleDebugAndroidTest

echo "=== $(ts) [pr_check 4/7] R8 minified app + minifiedTest build ==="
./gradlew "${GRADLE_ARGS[@]}" :app:assembleMinified :minifiedTest:assembleMinified

echo "=== $(ts) [pr_check 5/7] Manifest, Privacy Firewall & Upstream Fork Attribution invariants ==="
MANIFEST="app/src/main/AndroidManifest.xml"
grep -q 'android:foregroundServiceType="mediaPlayback"' "$MANIFEST"
if grep -qE 'FOREGROUND_SERVICE_LOCATION|RECORD_AUDIO|foregroundServiceType=".*location' "$MANIFEST"; then
  echo "FAIL: Forbidden FGS location or RECORD_AUDIO permission/service type found in $MANIFEST" >&2
  exit 1
fi
grep -Fq 'buildConfigField("String", "ACRA_URI", "\"\"")' app/build.gradle.kts
if grep -q 'acrarium\.grakovne\.org' app/src/main/kotlin/org/grakovne/lissen/LissenApplication.kt; then
  echo "FAIL: Upstream ACRA URI still present in LissenApplication.kt" >&2
  exit 1
fi
grep -q 'Fork of GrakovNe/lissen-android' app/src/main/res/values/strings.xml
grep -q 'GrakovNe/lissen-android' README.md
grep -q 'smart_sleep_telemetry' app/src/main/res/xml/backup_rules.xml
grep -q 'smart_sleep_telemetry' app/src/main/res/xml/data_extraction_rules.xml
python3 "$ROOT_DIR/scripts/mock_abs_server.py" --selftest
echo "[pr_check 5/7] Invariants PASS"

echo "=== $(ts) [pr_check 6/7] Secret & forbidden artifact scan ==="
FORBIDDEN=$(git ls-files | grep -E '\.(jks|keystore|aab|apk|pepk)$|keystore\.env|keystore\.properties|(^|/)local\.properties$|\.gradle-user-home/|^\.gradle-wt/|^\.superpowers/|^\.swarm/|^\.worktrees/' || true)
SUPERPOWERS_BASE=""
if git rev-parse --verify origin/main >/dev/null 2>&1; then
  SUPERPOWERS_BASE="origin/main"
elif git rev-parse --verify e904f790 >/dev/null 2>&1; then
  SUPERPOWERS_BASE="e904f790"
fi
FORBIDDEN_SUPERPOWERS=$(
  {
    if [ -n "$SUPERPOWERS_BASE" ]; then
      git diff --no-renames --diff-filter=A --name-only "${SUPERPOWERS_BASE}...HEAD"
    fi
    git diff --cached --no-renames --diff-filter=A --name-only
  } | grep -E '^docs/superpowers/' | sort -u || true
)
if [ -n "$FORBIDDEN" ] || [ -n "$FORBIDDEN_SUPERPOWERS" ]; then
  echo "FAIL: Forbidden secret or local build artifact tracked in git:" >&2
  [ -n "$FORBIDDEN" ] && echo "$FORBIDDEN" >&2
  [ -n "$FORBIDDEN_SUPERPOWERS" ] && echo "$FORBIDDEN_SUPERPOWERS" >&2
  exit 1
fi

GITLEAKS_BIN=""
if command -v gitleaks >/dev/null 2>&1; then
  GITLEAKS_BIN="$(command -v gitleaks)"
elif [ -x "${HOME}/.local/bin/gitleaks" ]; then
  GITLEAKS_BIN="${HOME}/.local/bin/gitleaks"
fi
if [ -z "$GITLEAKS_BIN" ]; then
  echo "FAIL: gitleaks not found on PATH or ~/.local/bin/gitleaks" >&2
  exit 1
fi
"$GITLEAKS_BIN" detect --source . --no-git --config .gitleaks.toml --no-banner
BASE_REF="a1072abb"
if git rev-parse --verify origin/main >/dev/null 2>&1; then
  BASE_REF="origin/main"
fi
if [ "$(git rev-list --count "${BASE_REF}..HEAD" 2>/dev/null || echo 0)" -gt 0 ]; then
  "$GITLEAKS_BIN" detect --source . --log-opts="${BASE_REF}..HEAD" --config .gitleaks.toml --no-banner
fi

if [ "$SKIP_EMULATOR" = true ]; then
  echo "=== $(ts) [pr_check 7/7] SKIPPED (--skip-emulator) — NOT A FULL 7/7 PR/RELEASE PASS ($((SECONDS - T0))s) ==="
  exit 0
fi

echo "=== $(ts) [pr_check 7/7] Live KVM Emulator UX/UI, Combinatorial, Live Learning, R8 E2E & Visual Screenshot Gate ==="
bash "$ROOT_DIR/scripts/ui_emulator_check.sh" --skip-build

echo "=== $(ts) [pr_check] ALL 7/7 STAGES PASSED ($((SECONDS - T0))s) ==="
