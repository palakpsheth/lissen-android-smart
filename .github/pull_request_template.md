## Summary of Changes
<!-- Provide a clear, concise description of changes, motivation, and references to specs/issues. -->

## Type of Change
- [ ] Smart Sleep Timer / Sensor Engine feature or optimization
- [ ] Bug fix (playback, Media3, sensor hygiene, or UI regression fix)
- [ ] Local telemetry / counterfactual optimizer update
- [ ] Fork packaging / CI / release workflow update
- [ ] Documentation / governance update

---

## Validation Receipt
> **Validation Statement:** `validated on palakpsheth/lissen-android-smart, Zulu JDK 25 / compileSdk 37.1 / KVM API 34, cmd: bash scripts/pr_check.sh (7/7 PASS)`
```
<!-- Paste scripts/pr_check.sh 7/7 summary, test counts, and visual PNG audit receipt here -->
```

---

## Mandatory PR Regression Suite Checklist
Run locally via `bash scripts/pr_check.sh` (docs-only PRs may mark Android build & emulator boxes `N/A` with a 1-line justification):
- [ ] **Stage 1 — Kotlin Style & Lint (`kotlinter 5.7.1`):** `./gradlew lintKotlin` passes with zero warnings/violations.
- [ ] **Stage 2 — Pure JUnit 5 JVM Unit & Simulated-Learning Suite:** `./gradlew :app:testDebugUnitTest` passes with zero failures (including multi-night closed-loop learning simulations, all-32-knob lock isolation, variable-speed seek, and raw gravity 20 Hz DSP; zero Robolectric dependencies).
- [ ] **Stage 3 — Debug & Compose/Hilt Instrumented Test Build:** `./gradlew :app:assembleDebug :app:assembleDebugAndroidTest` compiles cleanly with zero Kotlin warnings.
- [ ] **Stage 4 — Full R8 Minification & Minified E2E APK:** `./gradlew :app:assembleMinified :minifiedTest:assembleMinified` succeeds with `@Keep` Moshi/Room integrity.
- [ ] **Stage 5 — Fork Attribution, FGS & Privacy Firewall Guard:**
  - `PlaybackService` stays strictly `android:foregroundServiceType="mediaPlayback"` (zero `FOREGROUND_SERVICE_LOCATION`, zero `RECORD_AUDIO`).
  - Upstream ACRA disabled (`BuildConfig.ACRA_URI = ""`).
  - Explicit **"Fork of GrakovNe/lissen-android"** MIT attribution preserved in `LicenseFooterComposable`, `GitHubLinkComposable`, and `README.md`.
  - Local telemetry stays strictly inside `noBackupFilesDir/smart_sleep_telemetry` with `backup_rules.xml` & `data_extraction_rules.xml` exclusions and zero PII (no lat/lon, SSID/BSSID, BT MAC/names, or tokens).
- [ ] **Stage 6 — Secret & Artifact Scan:** `gitleaks detect --source . --no-git --config .gitleaks.toml --no-banner` and `gitleaks detect --source . --log-opts="origin/main..HEAD" --config .gitleaks.toml --no-banner` clean (`0` leaks) and zero tracked `*.jks`, `*.keystore`, `*.aab`, `*.apk`, `*.pepk`, `keystore.env`, `keystore.properties`, `local.properties`, `.gradle-user-home/`, `.gradle-wt/`, or `.superpowers/`.
- [ ] **Stage 7 — Live KVM Emulator UX/UI, Combinatorial, Live Learning, R8 E2E & Visual Screenshot Gate:** `bash scripts/ui_emulator_check.sh` passes 100% (`androidTest` old+new settings/combinatorial/playback/live learning + R8 `minifiedTest` settings/login/library/playback against deterministic offline mock ABS) and all captured `build/ui-audit/screenshots/*.png` (Light, Dark, OLED Black, Portrait, Landscape, real OS `1.3x` font scale, and R8 E2E flows) were visually inspected with zero clipping, overlap, or contrast defects.

---

## Security, Review & Merge Hygiene (`.agents/skills/lissen-smart-pr/SKILL.md`)
- [ ] Zero `Co-Authored-By` trailers in commit messages and squash-merge description.
- [ ] Multi-skill review completed and findings fixed via Red-Green TDD (`/adversarial-review` 4-lens gate + `/ponytail-review` + `/caveman-review` + Independent Visual Screenshot Auditor).
- [ ] Waited for `copilot-pull-request-reviewer[bot]` review to finish (or verified repository review status); every review comment fixed or refuted with an inline reply and every thread resolved via `resolveReviewThread`.
- [ ] All GitHub Actions CI check-runs green on `HEAD` prior to squash-merge.
