# AGENTS.md — `palakpsheth/lissen-android-smart`

`CLAUDE.md` symlinks here. This file holds only high-signal commands, invariants, and gotchas an agent cannot infer from reading a single source file (keep `< 150` lines; prune stale rules).

## 1. Identity & Upstream Lineage
- **Fork:** `palakpsheth/lissen-android-smart` — MIT fork of `GrakovNe/lissen-android` (`1.13.11-release`, Kotlin `2.5.0`, AGP `9.5.3`, Media3 `1.11.1`, Hilt `2.61`, Compose BOM `2026.12.00`, Room `2.8.5`, Moshi `1.15.2`).
- **Packaging:** `applicationId = "com.triplicatebio.lissen"` (`minifiedTest` -> `com.triplicatebio.lissen.minified`), `app_name = "Lissen Smart"`, OAuth scheme `lissensmart://oauth`, monotonic `versionCode = upstreamVersionCode * 100 + forkPatch`.
- **Play Store:** `com.triplicatebio.lissen` on Google Play under Play App Signing (Google holds the app signing key). Local signing identities: the GitHub-release APK key (`RELEASE_*` GitHub secrets) and the Play upload key (`PLAY_UPLOAD_*` secrets; local copy `~/.config/lissen/play-upload.jks`). Tags `v*` run `.github/workflows/release_smart.yml` -> GitHub Release + Play `internal` and closed testing (`alpha`) tracks. Setup, tracks and API commands: `docs/release-publishing.md`.
- **Upstream Sync Discipline:** `origin` = fork, `upstream` = `GrakovNe/lissen-android`. Keep fork additions isolated in modular files (`playback/smart/`, dedicated Compose sheets) so syncs stay conflict-free. `main` is protected (no force-push): sync it via a PR from a branch containing `upstream/main`, merged with a merge commit (never squash) so upstream commits become ancestors of fork main. Rebase only short-lived feature branches meant for upstream. Tag the pre-sync state (`backup/pre-sync-<date>`), verify rebases with `git range-diff`, and run `scripts/pr_check.sh` after every sync.
- **Upstream Contributions (cherry-pick back):** Branch from `upstream/main`, cherry-pick only fork commits containing no fork-only packaging (`applicationId`, OAuth scheme, Play signing, ACRA), verify with `git range-diff`, and open a PR against `GrakovNe/lissen-android` from a fork branch. Never push to upstream `main`, and never include fork credentials, store listing metadata, or Play configuration in an upstream PR.
- **Upstream Sync Log:** Last sync: `upstream/main` `0ec31d46` on 2026-12-19 (library grid #612, dependency bumps #611/#613; fork `1.13.14-smart.4`). Previous: `176092a5` on 2026-12-13.

## 2. Behavioral Discipline (Karpathy + Cherny Rules)
1. **Think Before Coding:** Never guess ambiguous playback, sensor, sync, or Media3 behavior. Read callers first, state assumptions and tradeoffs up front, and enter Plan Mode before multi-file changes.
2. **Simplicity First:** Reuse existing Lissen primitives before adding new classes. Ban speculative abstractions, single-use wrappers, and error-handling for impossible states.
3. **Surgical Changes:** Every modified line must trace directly to the task. Preserve existing comments and MIT attribution, never reformat untouched files, and remove only imports/symbols *your* diff made unused.
4. **Goal-Driven Red-Green TDD:** Write a failing JUnit 5 or Compose test first, watch it fail for the expected reason, write minimal code to pass, then run full lint + unit tests before committing. Never claim pass without fresh command output.
5. **Worktree Isolation:** Never implement directly on `main`. Isolate parallel tasks in separate `git worktree` checkouts with strictly disjoint file ownership per wave.
6. **Multi-Skill Review Before Every PR:** Run `/adversarial-review`, `/ponytail-review`, `/caveman-review` and, for UI changes, the independent visual screenshot auditor on the PR diff; paste each verdict into the template's Review Receipts section. A checked box without a pasted verdict is a process violation.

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
- **Pre-PR & Release 7-Stage Compound Gate (Mandatory for all code PRs & releases):**
  ```bash
  bash scripts/pr_check.sh
  ```
  Runs Stages 1–7: `lintKotlin`, full JUnit 5 + multi-night simulated-learning suite (`SmartSleepLearningSimulationTest`), debug + `androidTest` build, R8 `minified` + `minifiedTest` build, manifest/privacy/attribution invariants, `gitleaks` + forbidden-artifact scan, and Stage 7 live headless KVM Android 14 emulator UX/UI + combinatorial + live learning (`SmartSleepLiveLearningAndroidTest`) + stock old-settings/playback + R8 E2E (`scripts/ui_emulator_check.sh` against offline `scripts/mock_abs_server.py`) producing `build/ui-audit/screenshots/*.png` for mandatory visual audit across Light/Dark/OLED Black themes, Portrait/Landscape, and real OS `1.3x` font scale.
- **Standalone Live KVM Emulator UX/UI & Visual Gate:** `bash scripts/ui_emulator_check.sh` (pass `--skip-build` when APKs are already assembled).
- **PR Smoke Gate:** `.github/workflows/instrumented_smoke.yml` runs `scripts/ui_emulator_check.sh --skip-build` on hosted single-emulator runners for every PR, sharded by functional area (`UI_SHARD=compose|e2e-settings|e2e-core`, one runner per shard); `instrumented_tests.yml` runs the same gate on the self-hosted runner.
- **Parallel Worktree / Offline Hermetic Mode (ALWAYS pass `$GRADLE_OFFLINE_FLAGS` — avoids read-only `$HOME/.kotlin/daemon` hangs & 24 GB OOM):**
  ```bash
  source "${LISSEN_ENV_DIR:-../env}/activate-env.sh"
  init_wt_gradle_home "$PWD/.gradle-user-home"
  ./gradlew $GRADLE_OFFLINE_FLAGS lintKotlin :app:testDebugUnitTest 2>&1 | tail -c 4000
  ```
- **Signed Release Build (APK + Play AAB):** Pass `ORG_GRADLE_PROJECT_RELEASE_STORE_FILE/_STORE_PASSWORD/_KEY_ALIAS/_KEY_PASSWORD` via env vars + `--no-configuration-cache` (never `-P` CLI args). The GitHub-release APK uses the `RELEASE_*` secrets; the Play AAB uses the `PLAY_UPLOAD_*` secrets. Verify the APK with `apksigner verify --print-certs` and the AAB with `keytool -printcert -jarfile`.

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
- **Gradle, KSP & KVM Emulator Pins:** Define all dependency versions strictly in `gradle/libs.versions.toml` (never inline). After an upstream sync that bumps dependencies, the shared offline cache lacks the new artifacts: run one online Gradle build (without `--offline`) to populate it before trusting `$GRADLE_OFFLINE_FLAGS`. Preserve the `hiltJavaCompile` `moshi-kotlin-codegen` filter and `kotlin-metadata-jvm:2.5.0` force pin in `app/build.gradle.kts`, keep Room schema exports under `app/schemas/`, never set `-Dorg.gradle.workers.max` below `4`, always pass `$GRADLE_OFFLINE_FLAGS` (`-Duser.home=... -Pkotlin.compiler.execution.strategy=in-process`) in sandboxes/worktrees, clear `app/build/kspCaches/debugAndroidTest` if KSP reports `Number of loaded files in snapshots differs` after adding a new `@HiltAndroidTest`, and set OS `font_scale` *before* launching `ActivityScenario` in Compose `ModalBottomSheet` screenshot tests (`LocalDensity` does not propagate into modal dialogs).
- **On-Device Telemetry Store (`noBackupFilesDir`):** Keep local sleep telemetry (`SmartSleepBinaryCodec` chunk-framed CRC32 Deflate + `SmartSleepTelemetryStore`) strictly in pure Kotlin under `File(context.noBackupFilesDir, "smart_sleep_telemetry")` (100% JUnit 5 `@TempDir` testable without Robolectric, zero upstream `LocalCacheStorage` migrations, excluded in `backup_rules.xml` & `data_extraction_rules.xml`, two-tier ring-buffer pruned with `1 GB` free-disk floor).
- **Smart Sleep E2E, Binder IPC & `sensorservice` Quirks:** `HiltTestRunner` uses `HiltTestApplication` (skips `LissenApplication.initRunningComponents()`), so `@HiltAndroidTest` expiry/fade tests must call `smartSleepTimerService.onCreate()` + `sleepTimerFadeService.onCreate()` on Main in `before()` and tear them down in `after()`. On ambient tail exit, `MediaController.currentMediaId` can lag `AmbientTailController.isAmbientTailPlaying` over Binder IPC, so `MediaRepository` must reconcile on both `StateFlow` exit and `onMediaItemTransition()`. AOSP `dumpsys sensorservice` logs listener class names (`org.grakovne.lissen.*`) and `uid <uid>`, not `applicationId`.
- **AndroidTest `ContentProvider` Pure-Java Rule:** Keep any `ContentProvider`/`DocumentsProvider` registered in `app/src/androidTest/AndroidManifest.xml` strictly pure Java (AGP strips `kotlin-stdlib` from `app-debug-androidTest.apk`, crashing `EmptyActivity` with `NoClassDefFoundError: kotlin.jvm.internal.Intrinsics` on every `ActivityScenario`/`createComposeRule` test).

## 6. Security, Privacy & Git Hygiene Deny-List
- ❌ **Never enable upstream ACRA telemetry:** Keep `BuildConfig.ACRA_URI = ""` so fork builds never send crash reports to `acrarium.grakovne.org`.
- ❌ **Never leak PII or cloud-backup local telemetry:** Never log GPS lat/lon/altitude, Wi-Fi SSID/BSSID/IP, Bluetooth MAC/names, or ABS tokens in telemetry (use scalar `speedKmh`, anonymized enums, and salted 8-byte SHA-256 `bookFingerprint`); never transmit telemetry off-device automatically.
- ❌ **Never commit secrets or build scratch:** Block `*.jks`, `*.keystore`, `*.aab`, `*.apk`, `*.pepk`, `keystore.env`, `keystore.properties`, `local.properties`, `.gradle-wt/`, `.gradle-user-home/`, and `.superpowers/`.
- ❌ **Never weaken tests or `@Suppress` lint/compiler warnings** without explicit justification.
- ❌ **Never push directly to `main` or add `Co-Authored-By` trailers:** Every change lands via a feature branch PR following `.agents/skills/lissen-smart-pr/SKILL.md` (`bash scripts/pr_check.sh`, `.githooks/pre-push`, `.github/pull_request_template.md`, `/adversarial-review` + `/ponytail-review`, Copilot review thread resolution, explicit squash-merge; upstream-sync PRs per §1 merge with a merge commit instead).
- ❌ **Never change OAuth schemes** without syncing Audiobookshelf `authOpenIDMobileRedirectURIs` (`lissensmart://oauth`).

## 7. Deep Docs, Memory & Self-Updating Rule
- Read on demand only (do not preload): `docs/release-publishing.md`, `docs/sleep-timer-fade-plan.md`, `docs/e2e-test-plan.md`, `docs/minified-e2e-coverage-map.md`, `docs/test-coverage-gaps.md`, `docs/player-settings/`, `scripts/ci-instrumented-parallel.sh`.
- **Session Memory (MemPalace MCP):** call `mempalace_status` on wake, verify past-work facts with `mempalace_search`/`mempalace_kg_query` before answering, and `mempalace_diary_write` after each session. The Lissen wing is `lissen`; never store secrets or PII in the palace.
- **Living Memory Rule:** Whenever an agent trips on a non-obvious build, Media3, R8, or Android OS pitfall, append a 1-line deterministic rule to Section 5 and delete any rule that becomes obsolete.
