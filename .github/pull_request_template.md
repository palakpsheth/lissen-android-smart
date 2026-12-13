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
> **Validation Statement:** `validated on palakpsheth/lissen-android-smart, Zulu JDK 25 / compileSdk 37.1, cmd: bash scripts/pr_check.sh (6/6 PASS)`
```
<!-- Paste scripts/pr_check.sh summary and test counts here -->
```

---

## Mandatory PR Regression Suite Checklist
Run locally via `bash scripts/pr_check.sh` (docs-only PRs may mark Android build boxes `N/A` with a 1-line justification):
- [ ] **Stage 1 — Kotlin Style & Lint (`kotlinter 5.7.1`):** `./gradlew lintKotlin` passes with zero warnings/violations.
- [ ] **Stage 2 — Pure JUnit 5 JVM Unit Suite:** `./gradlew :app:testDebugUnitTest` passes with zero failures (zero Robolectric dependencies).
- [ ] **Stage 3 — Compose/Hilt Instrumented Test Build:** `./gradlew :app:assembleDebugAndroidTest` compiles cleanly.
- [ ] **Stage 4 — Full R8 Minification & Minified E2E APK:** `./gradlew :app:assembleMinified :minifiedTest:assembleMinified` succeeds with `@Keep` Moshi/Room integrity.
- [ ] **Stage 5 — Fork Attribution, FGS & Privacy Firewall Guard:**
  - `PlaybackService` stays strictly `android:foregroundServiceType="mediaPlayback"` (zero `FOREGROUND_SERVICE_LOCATION`, zero `RECORD_AUDIO`).
  - Upstream ACRA disabled (`BuildConfig.ACRA_URI = ""`).
  - Explicit **"Fork of GrakovNe/lissen-android"** MIT attribution preserved in `LicenseFooterComposable`, `GitHubLinkComposable`, and `README.md`.
  - Local telemetry stays strictly inside `noBackupFilesDir/smart_sleep_telemetry` with `backup_rules.xml` & `data_extraction_rules.xml` exclusions and zero PII (no lat/lon, SSID/BSSID, BT MAC/names, or tokens).
- [ ] **Stage 6 — Secret & Artifact Scan:** `gitleaks detect --source . --no-git --config .gitleaks.toml --no-banner` and `gitleaks detect --source . --log-opts="origin/main..HEAD" --config .gitleaks.toml --no-banner` clean (`0` leaks) and zero tracked `*.jks`, `*.keystore`, `*.aab`, `*.apk`, `*.pepk`, `keystore.env`, `local.properties`, `.gradle-wt/`, or `.superpowers/`.

---

## Security, Review & Merge Hygiene (`.agents/skills/lissen-smart-pr/SKILL.md`)
- [ ] Zero `Co-Authored-By` trailers in commit messages and squash-merge description.
- [ ] Multi-skill review completed and findings fixed via Red-Green TDD (`/adversarial-review` 4-lens gate + `/ponytail-review`).
- [ ] Waited for `copilot-pull-request-reviewer[bot]` review to finish (or verified repository review status); every review comment fixed or refuted with an inline reply and every thread resolved via `resolveReviewThread`.
- [ ] All GitHub Actions CI check-runs green on `HEAD` prior to squash-merge.
