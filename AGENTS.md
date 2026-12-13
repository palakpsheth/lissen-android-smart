# AGENTS.md — `palakpsheth/lissen-android-smart`

`CLAUDE.md` symlinks here. This file holds only high-signal commands, invariants, and gotchas an agent cannot infer from reading a single source file (keep `< 150` lines; prune stale rules).

## 1. Identity & Upstream Lineage
- **Fork:** `palakpsheth/lissen-android-smart` — MIT fork of `GrakovNe/lissen-android` (`1.13.11-release`, Kotlin `2.5.0`, AGP `9.5.3`, Media3 `1.11.1`, Hilt `2.61`, Compose BOM `2026.12.00`, Room `2.8.5`, Moshi `1.15.2`).
- **Packaging:** `applicationId = "com.triplicatebio.lissen"` (`minifiedTest` -> `com.triplicatebio.lissen.minified`), `app_name = "Lissen Smart"`, OAuth scheme `lissensmart://oauth`, monotonic `versionCode = upstreamVersionCode * 100 + forkPatch`.
- **Rebase Discipline:** Keep fork additions isolated in modular files (`playback/smart/`, dedicated Compose sheets) so `git rebase` onto upstream `GrakovNe/lissen-android` stays conflict-free.

## 2. Behavioral Discipline (Karpathy + Cherny Rules)
1. **Think Before Coding:** Never guess ambiguous playback, sensor, sync, or Media3 behavior. Read callers first, state assumptions and tradeoffs up front, and enter Plan Mode before multi-file changes.
2. **Simplicity First:** Reuse existing Lissen primitives before adding new classes. Ban speculative abstractions, single-use wrappers, and error-handling for impossible states.
3. **Surgical Changes:** Every modified line must trace directly to the task. Preserve existing comments and MIT attribution, never reformat untouched files, and remove only imports/symbols *your* diff made unused.
4. **Goal-Driven Red-Green TDD:** Write a failing JUnit 5 or Compose test first, watch it fail for the expected reason, write minimal code to pass, then run full lint + unit tests before committing. Never claim pass without fresh command output.
5. **Worktree Isolation:** Never implement directly on `main`. Isolate parallel tasks in separate `git worktree` checkouts with strictly disjoint file ownership per wave.

## 3. Commands & Toolchain (Byte-Cap Verbose Output)
- **Pinned Toolchain:** **Azul Zulu JDK 25** (`JavaVersion.VERSION_25`), Android SDK `platforms;android-37.0`, `platforms;android-37.1`, `build-tools;37.0.0` (`compileSdk = 37.1`, `targetSdk = 37`, `minSdk = 28`). Never use host OpenJDK 21.
- **Single Unit Test (fast loop):**
  ```bash
  ./gradlew :app:testDebugUnitTest --tests "org.grakovne.lissen.path.MyTest" 2>&1 | tail -c 4000
  ```
- **Format & Strict Lint (`kotlinter 5.7.1` — 2-space indent, trailing commas, zero tolerance):**
  ```bash
  ./gradlew formatKotlin lintKotlin 2>&1 | tail -c 4000
  ```
- **Pre-Commit Verification Gate:**
  ```bash
  ./gradlew lintKotlin :app:testDebugUnitTest :app:assembleDebugAndroidTest :app:assembleMinified :minifiedTest:assembleMinified 2>&1 | tail -c 4000
  ```
- **Parallel Worktree / Offline Hermetic Mode (avoids `GRADLE_USER_HOME` locks & 24 GB daemon OOM):**
  ```bash
  GRADLE_RO_DEP_CACHE="$ENV_DIR/gradle-home/caches" GRADLE_USER_HOME="$PWD/.gradle-user-home" \
  ./gradlew --offline --no-daemon -Dorg.gradle.jvmargs=-Xmx4g -Dorg.gradle.workers.max=4 \
    -Duser.home="$PWD/.gradle-user-home/user-home" -Pkotlin.compiler.execution.strategy=in-process \
    -Porg.gradle.java.installations.paths="$JAVA_HOME" -Porg.gradle.java.installations.auto-download=false \
    lintKotlin :app:testDebugUnitTest 2>&1 | tail -c 4000
  ```
- **Signed Release Build (BYOK Play Internal Testing + APK):** Pass secrets strictly via `ORG_GRADLE_PROJECT_RELEASE_*` env vars + `--no-configuration-cache` (never `-PRELEASE_STORE_PASSWORD` CLI args), then verify with `apksigner verify --print-certs`.

## 4. Architecture & Reuse Map
- **`domain/`:** Immutable value objects annotated `@Keep @JsonClass(generateAdapter = true)` with backward-compatible defaults and `.clamped()`. Adding a subtype to `sealed interface TimerOption` requires updating ALL exhaustive `when` sites: `MediaRepository`, `DefaultTimerSettingsComposable`, `TimerComposable`, `SleepTimerSlider`, `NavigationBarComposable`, and `TimerOptionDto` (`PlaybackPreferences` + `SettingsBackupManager`).
- **`persistence/preferences/`:** Persist preferences via `PlaybackPreferences` (`SecurePreferenceStore.asFlow` for reactive StateFlows; catch `Exception` on JSON reads). Keep `SettingsBackup` JSON backward-compatible with stock Lissen exports; register new serialized enums via `EnumJsonAdapter.withUnknownFallback(...)` in `common/Moshi.kt`.
- **`playback/` & `playback/service/`:**
  - Register background observers as `@Singleton` implementing `RunningComponent` bound via Hilt `@Binds @IntoSet`.
  - Reuse `PlaybackEventBus` (exhaustive `when`), `PlaybackTimer`, `DefaultTimerActivator`, `SleepTimerFadeService`, `RewindOnPauseService`, `AutoSkipService`, `PlaybackGeometry.resolveSeek`, `PlayingBookmarks`, `LissenMediaSourceFactory`, and `PlaybackSynchronizationService`.
- **`viewmodel/` & `ui/`:** `@HiltViewModel` exposes `StateFlow` (never raw `mutableStateOf` in ViewModels). Reuse `LissenModalBottomSheet`, `AdvancedSettingsSimpleItemComposable`, `DisableableTimeBottomSheet`, `LissenToggle`, `SettingsToggleItem`, and `CommonSlider` — no inline sliders directly on settings rows. Put default English copy in `app/src/main/res/values/strings.xml` (Weblate owns other locales).

## 5. Non-Obvious Repo & Android 13–16 (`targetSdk = 37`) Gotchas
- **No Robolectric in JVM Unit Tests:** `:app:testDebugUnitTest` runs on pure JUnit Jupiter (`6.1.3`) + MockK (`1.14.13`) without Robolectric or `isReturnDefaultValues`. Any direct `android.*` or `android.icu.*` call in domain/engine code throws `Method ... not mocked`; keep core logic pure Kotlin (`java.time.Clock`, `java.util.Locale`) behind Hilt interfaces.
- **`ExoPlayer` Thread & Volume Ownership:** Every `ExoPlayer` read/write MUST run on `Dispatchers.Main`. `SleepTimerFadeService` is the sole `exoPlayer.volume` writer (volume boost uses `LoudnessEnhancer`).
- **`PlaybackTimer.expire()` Ordering:** `expire()` calls `exoPlayer.pause()` *before* emitting `PlaybackEvent.TimerExpired`. Set rewind-suppression flags (`isEpisodeTimerExpiring` / `isSmartTimerExpiring`) *before* `pause()` (cleared in `expiryListener`), or `RewindOnPauseService` will double-rewind synchronously.
- **Media3 Pipeline & Cache Isolation:** `LissenMediaSourceFactory` routes normal items through `CacheDataSource` (`128 MB SimpleCache` + `OkHttpDataSource`). Custom local/procedural streams must bypass `CacheDataSource`, honor `DataSpec.position`/`length`, and flush/suspend `PlaybackSynchronizationService` before swapping `ExoPlayer` items (and guard `MediaRepository` & `AutoSkipService` so EOF never marks an unfinished book finished).
- **`PlaybackEventBus._events` (`replay = 1`):** Never emit imperative one-shot commands onto `_events` (they evict `PlaybackReady` and replay to late collectors); use `PlaybackCommand` (`Channel.BUFFERED`) or `StateFlow` for sticky UI state.
- **Android 14–16 FGS & Sensor Hygiene:** Keep `PlaybackService` strictly `android:foregroundServiceType="mediaPlayback"` — never add `FOREGROUND_SERVICE_LOCATION` (crashes background starts with `SecurityException`) or `RECORD_AUDIO` (downgrades Bluetooth stereo A2DP to mono SCO and lights privacy dot). Declare optional hardware `<uses-feature ... android:required="false" />` (`location.gps`, `sensor.stepdetector`, `sensor.stepcounter`), gate `LocationManager` & `TYPE_STEP_DETECTOR`/`TYPE_STEP_COUNTER` behind runtime permission checks + `try/catch (SecurityException)`, register dynamic receivers via `ContextCompat.registerReceiver(..., RECEIVER_NOT_EXPORTED)`, guard null sensors (`getDefaultSensor(...) == null`), and unregister all listeners in `try/finally` on pause/expiry.
- **Samsung One UI (`SM-N986U`) Quirks:** Compute elapsed timers via `SystemClock.elapsedRealtime()` (screen-off `delay()` stalls); intercept `KEYCODE_MEDIA_PAUSE` alongside `PLAY_PAUSE`/`HEADSETHOOK` (`repeatCount == 0`); normalize `SCREEN_BRIGHTNESS` via `config_screenBrightnessSettingMaximum`.
- **Gradle & KSP Pins:** Define all dependency versions strictly in `gradle/libs.versions.toml` (never inline). Preserve the `hiltJavaCompile` `moshi-kotlin-codegen` filter and `kotlin-metadata-jvm:2.5.0` force pin in `app/build.gradle.kts`, keep Room schema exports under `app/schemas/`, never set `-Dorg.gradle.workers.max` below `4`, and pass `-Duser.home="$GRADLE_USER_HOME/user-home" -Pkotlin.compiler.execution.strategy=in-process` in sandboxes/worktrees (avoids read-only `$HOME/.kotlin/daemon` hangs).
- **On-Device Telemetry Store (`noBackupFilesDir`):** Keep local sleep telemetry (`SmartSleepBinaryCodec` chunk-framed CRC32 Deflate + `SmartSleepTelemetryStore`) strictly in pure Kotlin under `File(context.noBackupFilesDir, "smart_sleep_telemetry")` (100% JUnit 5 `@TempDir` testable without Robolectric, zero upstream `LocalCacheStorage` migrations, excluded in `backup_rules.xml` & `data_extraction_rules.xml`, two-tier ring-buffer pruned with `1 GB` free-disk floor).

## 6. Security, Privacy & Git Hygiene Deny-List
- ❌ **Never enable upstream ACRA telemetry:** Keep `BuildConfig.ACRA_URI = ""` so fork builds never send crash reports to `acrarium.grakovne.org`.
- ❌ **Never leak PII or cloud-backup local telemetry:** Never log GPS lat/lon/altitude, Wi-Fi SSID/BSSID/IP, Bluetooth MAC/names, or ABS tokens in telemetry (use scalar `speedKmh`, anonymized enums, and salted 8-byte SHA-256 `bookFingerprint`); never transmit telemetry off-device automatically.
- ❌ **Never commit secrets or build scratch:** Block `*.jks`, `*.keystore`, `*.aab`, `*.pepk`, `keystore.env`, `keystore.properties`, `local.properties`, `.gradle-wt/`, `.gradle-user-home/`, and `.superpowers/`.
- ❌ **Never weaken tests or `@Suppress` lint/compiler warnings** without explicit justification.
- ❌ **Never push directly to `main` or add `Co-Authored-By` trailers:** Every change lands via a feature branch PR following `.agents/skills/lissen-smart-pr/SKILL.md` (`bash scripts/pr_check.sh`, `.githooks/pre-push`, `.github/pull_request_template.md`, `/adversarial-review` + `/ponytail-review`, Copilot review thread resolution, explicit squash-merge).
- ❌ **Never change OAuth schemes** without syncing Audiobookshelf `authOpenIDMobileRedirectURIs` (`lissensmart://oauth`).

## 7. Deep Docs & Self-Updating Rule
- Read on demand only (do not preload): `docs/sleep-timer-fade-plan.md`, `docs/e2e-test-plan.md`, `docs/minified-e2e-coverage-map.md`, `docs/test-coverage-gaps.md`, `docs/player-settings/`, `scripts/ci-instrumented-parallel.sh`.
- **Living Memory Rule:** Whenever an agent trips on a non-obvious build, Media3, R8, or Android OS pitfall, append a 1-line deterministic rule to Section 5 and delete any rule that becomes obsolete.
