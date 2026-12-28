---
name: lissen-smart-pr
description: Use when opening, updating, reviewing, verifying, or merging pull requests in palakpsheth/lissen-android-smart, filling .github/pull_request_template.md, running scripts/pr_check.sh, or replying inline to automated and human code review threads.
---

# Lissen Smart Pull Request Lifecycle & Governance (`lissen-smart-pr`)

Modeled on `VarDictRust`'s `vardictrust-pr` governance workflow and tuned for `palakpsheth/lissen-android-smart` (MIT fork of `GrakovNe/lissen-android`).

## Overview

Every change to `palakpsheth/lissen-android-smart` lands via a feature branch off `origin/main` and a pull request completing `.github/pull_request_template.md`. Direct pushes to `main` are blocked by `.githooks/pre-push`.

**Core principle:** Evidence before completion, zero fake passes, strict upstream MIT attribution (`Fork of GrakovNe/lissen-android`), strict on-device telemetry privacy (`noBackupFilesDir`, zero PII, `ACRA_URI=""`), and Android 14–16 FGS safety (`PlaybackService` strictly `mediaPlayback`, zero `FOREGROUND_SERVICE_LOCATION`, zero `RECORD_AUDIO`). Never weaken tests or `@Suppress` lint/compiler warnings to get green.

---

## Quick Reference: Code-Change Filter & Required Gates

`.githooks/pre-push` inspects `git diff --name-only` against `\.kt$|\.kts$|\.xml$|gradle/|app/|minifiedTest/|scripts/|\.github/|\.githooks/|\.agents/|\.gitleaks`:

| PR Scope | `.githooks/pre-push` Classification | Required Verification & PR Template Policy |
| :--- | :--- | :--- |
| Docs-only (`README.md`, `docs/`, `AGENTS.md`) | Docs-only (`CODE_CHANGES` empty) | `gitleaks detect --source . --no-git --config .gitleaks.toml --no-banner` and `gitleaks detect --source . --log-opts="origin/main..HEAD" --config .gitleaks.toml --no-banner` + attribution check. Android build checkboxes in `.github/pull_request_template.md` may be marked `N/A` with a 1-line justification. |
| Feature, Bugfix, UI, Media3, Telemetry, Build, CI, Hook, or Skill PR (`CODE_CHANGES` non-empty) | `CODE_CHANGES` non-empty | **Full 7-Stage Gate (final, after all reviews and fixes):** Run `bash scripts/pr_check.sh` (7/7: `lintKotlin`, full JUnit 5 + multi-night simulated-learning suite, debug + `androidTest` build, R8 `minified` + `minifiedTest` build, manifest/privacy/attribution guard, `gitleaks` + forbidden artifact check, and Stage 7 live KVM Android 14 emulator UX/UI + combinatorial old/new settings + live learning + R8 E2E via `scripts/ui_emulator_check.sh`) PLUS visual inspection of captured PNG screenshots (`build/ui-audit/screenshots/*.png`). Run it on the final code, after `/adversarial-review`, `/ponytail-review`, `/caveman-review`, and Copilot findings are fixed - not before. |
| Release Cut (`release/vX.Y.Z` / tag `v*`) | `CODE_CHANGES` non-empty | **Mandatory pre-release upstream check first:** run `git fetch upstream && git log --oneline upstream/main ^HEAD` and sync any new upstream commits before cutting the release; then all 7 `scripts/pr_check.sh` stages + visual PNG screenshot audit PLUS signed `:app:bundleRelease` (`.aab`) + `:app:assembleRelease` (`.apk`) with `ORG_GRADLE_PROJECT_*` env vars & `--no-configuration-cache` verified by `apksigner verify --print-certs` / `keytool -printcert -jarfile`; Play publishing per `docs/release-publishing.md`. |

---

## End-to-End Pull Request Workflow

### 1. Branch & Hook Initialization
```bash
bash scripts/setup_hooks.sh
git fetch origin
git checkout -b <type>/<slug> origin/main
```
- Allowed `<type>` prefixes: `feat`, `fix`, `perf`, `refactor`, `test`, `docs`, `chore`, `ci`, `release`.
- **Commit hygiene:** Atomic Conventional Commits (`git commit -m "<type>: <short desc>"`). **Never** include `Co-Authored-By` trailers in commits or squash-merge bodies.
- **Validation statement:** Every code PR must include (fill it in after the final 7-stage run in Section 4):
  `validated on palakpsheth/lissen-android-smart, Zulu JDK 25 / compileSdk 37.1 / KVM API 34, cmd: bash scripts/pr_check.sh (7/7 PASS)`

### 2. Focused Verification Before Opening the PR
Commit your changes first, then run the fast, focused checks that cover the change (`./gradlew lintKotlin` plus the affected unit tests, and a focused emulator run when UI/playback behavior changed). Do **not** run the full 7-stage gate yet: it runs once, on the final code, after every review finding is fixed (Section 4).

### 3. Push & Open Pull Request (`gh pr create`)
Complete every section of `.github/pull_request_template.md` (store ephemeral PR/squash bodies outside the repo tree, e.g., `/tmp/pr_body.md`, and always set `GH_PROMPT_DISABLED=1 GH_PAGER=cat`):
```bash
git push -u origin <type>/<slug>
GH_PROMPT_DISABLED=1 GH_PAGER=cat gh pr create --repo palakpsheth/lissen-android-smart \
  --base main \
  --head <type>/<slug> \
  --title "<type>(<scope>): <concise summary>" \
  --body-file /tmp/pr_body.md
```

### 4. Mandatory Multi-Skill Review, Copilot Review Wait & Thread Resolution
Every PR in `palakpsheth/lissen-android-smart` **must** complete both multi-skill review and automated/Copilot review thread resolution before merging:
1. **Run Multi-Skill Review (`/adversarial-review` 4-lens gate + `/ponytail-review` + `/caveman-review` + Independent Visual Screenshot Auditor):**
   Audit `git diff origin/main...HEAD` through `/adversarial-review` (using `references/lissen-android-smart.md`), `/ponytail-review`, and `/caveman-review`, AND have a fresh-context `Independent Visual Screenshot Auditor` subagent inspect the focused run's screenshots (then re-audit **every** PNG in `build/ui-audit/screenshots/*.png` after the final 7-stage gate) for clipping, overlap, contrast, or layout defects. Fix all BLOCKER/MAJOR/`Must fix`/`🔴 bug`/`🟡 risk` findings via Red-Green TDD before merging. Paste each pass's verdict and findings into the template's Review Receipts section: a checked box without a pasted verdict is a process violation.
2. **Wait for `copilot-pull-request-reviewer[bot]` Review Completion:**
   Request Copilot review if not auto-assigned (`gh api -X POST repos/palakpsheth/lissen-android-smart/pulls/<PR>/requested_reviewers -f 'reviewers[]=copilot-pull-request-reviewer[bot]'`). **Never** merge while `copilot-pull-request-reviewer[bot]` review is still pending. Poll non-interactively (`GH_PROMPT_DISABLED=1 GH_PAGER=cat`, never `gh pr view` or `gh pr checks --watch`):
   ```bash
   gh api repos/palakpsheth/lissen-android-smart/pulls/<PR>/requested_reviewers --jq '.users[].login'
   gh api --paginate repos/palakpsheth/lissen-android-smart/pulls/<PR>/reviews \
     --jq '.[] | {id: .id, user: .user.login, state: .state, commit_id: .commit_id}'
   gh api --paginate repos/palakpsheth/lissen-android-smart/pulls/<PR>/comments \
     --jq '.[] | {id: .id, path: .path, line: .line, user: .user.login, body: .body}'
   ```
3. **Refute or Fix, Reply Inline, and Resolve Every Review Thread (`resolveReviewThread`):**
   Verify each review comment technically. Fix valid findings (or refute invalid ones with code/test evidence). Once every adversarial, ponytail, caveman, and Copilot finding is fixed, run the full 7-stage `bash scripts/pr_check.sh` (+ visual PNG audit) on that final code, then reply **inline** to each comment ID and resolve every review thread via GraphQL:
   ```bash
   gh api -X POST repos/palakpsheth/lissen-android-smart/pulls/<PR>/comments/<COMMENT_ID>/replies \
     -f body="Fixed in \`<commit-sha>\` — <concise technical explanation and verification receipt>."

   gh api graphql --paginate -f query='
     query($pr: Int!, $endCursor: String) {
       repository(owner: "palakpsheth", name: "lissen-android-smart") {
         pullRequest(number: $pr) {
           reviewThreads(first: 100, after: $endCursor) {
             pageInfo { hasNextPage endCursor }
             nodes { id isResolved comments(first: 1) { nodes { databaseId path } } }
           }
         }
       }
     }' -F pr=<PR>

   gh api graphql -f query='
     mutation($threadId: ID!) {
       resolveReviewThread(input: {threadId: $threadId}) {
         thread { id isResolved }
       }
     }' -f threadId="<THREAD_NODE_ID>"
   ```
4. **Confirm All CI Check-Runs Green & Zero Unresolved Threads Before Explicit Squash-Merge (upstream-sync PRs: merge commit instead):**
   Always pass `--subject` and `--body-file` (containing the validation receipt and **zero** `Co-Authored-By` trailers):
   ```bash
   gh api --paginate repos/palakpsheth/lissen-android-smart/commits/<HEAD_SHA>/check-runs \
     --jq '.check_runs[] | {name: .name, status: .status, conclusion: .conclusion}'
   GH_PROMPT_DISABLED=1 GH_PAGER=cat gh pr merge <PR> --repo palakpsheth/lissen-android-smart --squash --delete-branch \
     --subject "<type>(<scope>): <concise summary> (#<PR>)" \
     --body-file /tmp/squash_body.md
   # REST fallback if gh pr merge hits deprecated projectCards GraphQL query:
   # gh api -X PUT repos/palakpsheth/lissen-android-smart/pulls/<PR>/merge \
   #   -f merge_method=squash \
   #   -f commit_title="<type>(<scope>): <concise summary> (#<PR>)" \
   #   -F commit_message=@/tmp/squash_body.md
   ```

   Upstream-sync PRs (the head branch contains `upstream/main`) use `--merge` / `merge_method=merge` instead of squash, so upstream commits stay ancestors of fork `main` (AGENTS.md §1).

---

## Red Flags — STOP Immediately If You Catch Yourself

- Pushing directly to `main` or adding `Co-Authored-By` trailers.
- Adding `FOREGROUND_SERVICE_LOCATION` or `RECORD_AUDIO` to `AndroidManifest.xml`, or enabling upstream ACRA (`BuildConfig.ACRA_URI != ""`).
- Logging GPS lat/lon/altitude, Wi-Fi SSID/BSSID/IP, Bluetooth MAC/names, or ABS tokens in telemetry.
- Tracking `*.jks`, `*.keystore`, `*.aab`, `*.apk`, `*.pepk`, `keystore.env`, `keystore.properties`, `play-upload.env`, `play-service-account.json`, `local.properties`, `.gradle-user-home/`, `.gradle-wt/`, or `.superpowers/`.
- Posting a top-level comment instead of replying inline and resolving every review thread via `resolveReviewThread`.
- Merging while CI check-runs or `copilot-pull-request-reviewer[bot]` review is still pending.
