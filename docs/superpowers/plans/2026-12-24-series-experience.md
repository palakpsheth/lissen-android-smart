# Series Experience, Action Outbox, Download Manager and Caching Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add a Series book-list screen linked from Listening now, split Continue listening into Books in progress and Series in progress, add long-press book/series actions backed by a general offline outbox, rebuild the download queue with pause/resume/delete/retries plus a rich notification, and add a disk HTTP cache plus a full Room catalogue mirror for fast and offline metadata.

**Architecture (v2 — hardened for Swarm SDD/TDD & live ABS 2.37.1):** Six new Room v27 tables (`pending_actions`, `download_queue`, `catalog_books`, `catalog_book_series`, `catalog_series`, `catalog_state`), atomic drop of `offline_playback_session`, `OutboxGate` (`AtomicLong` generation + DB-only `Mutex`), collapsed 3-component downloads (`DownloadQueueRepository` + `@Singleton DownloadCoordinator` + `ContentCachingService`/`ContentCachingManager` + non-exported `DownloadActionReceiver`), 2-file OkHttp disk cache (`ApiHttpCache.kt` + `ApiCacheInterceptors.kt`), `SeriesScreen`/`SeriesViewModel`, R8 `minifiedTest/.../SeriesExperienceE2ETest`, and Stage 7 `SeriesExperienceUxVisualAndroidTest`.

**Tech Stack:** Kotlin 2.5.0, Jetpack Compose (BOM 2026.12.00), Hilt 2.61, Room 2.8.5, OkHttp 5.5.1, Moshi 1.15.2 (KSP codegen only), Coroutines, JUnit Jupiter 6.1.3 + MockK 1.14.13 + MockWebServer 5.5.1, Android minSdk 28 / targetSdk 37 / compileSdk 37.1.

**Spec:** `docs/superpowers/specs/2026-12-24-series-experience-design.md`

## Global Constraints

- Work only in the worktree `/mnt/media_backups/lissen-android-smart/.worktrees/series-experience`, branch `feat/series-experience`; never commit to `main`; never push to `main`.
- Use Azul Zulu JDK 25 and the hermetic toolchain (note `$ROOT_DIR/../env/activate-env.sh` does NOT exist in `.worktrees/` or `workspace:"share"`): `export LISSEN_ENV_ACTIVATE=/home/palak/Documents/.android-worktrees/env/activate-env.sh && source "$LISSEN_ENV_ACTIVATE" && init_wt_gradle_home "$PWD/.gradle-user-home"` before every Gradle or `pr_check.sh` command; always pass `$GRADLE_OFFLINE_FLAGS`.
- No new third-party dependencies; use existing OkHttp, Room, Coil, Moshi (generated adapters only — `common/Moshi.kt` has no `KotlinJsonAdapterFactory`), Hilt and Compose.
- No Robolectric in JVM unit tests (`:app:testDebugUnitTest` is pure JUnit 5 + MockK); keep engine logic pure Kotlin. Android/Room/Compose behavior goes to `app/src/androidTest`.
- Kotlinter 6.0.0 strict (`app/build.gradle.kts:9`): 2-space indent, trailing commas, zero lint warnings. Never add `@Suppress` to hide warnings.
- Default English copy goes in `app/src/main/res/values/strings.xml`; do not edit other locale files (Weblate owns them).
- Do not modify `oAuth` scheme, packaging/applicationId, signing, or Play configuration. Keep `BuildConfig.ACRA_URI = ""`.
- Real ABS server: `http://127.0.0.1:13378` (Audiobookshelf 2.37.1). Tester account: username `tester`; password is supplied at run time only and must never be written to repo, docs, logs, or committed tests. Never mutate the primary user's progress.
- Final gate for the **single unified PR** (after waiting for PR #45 `chore/sync-upstream-03839204` to merge and rebasing) is `LISSEN_ENV_ACTIVATE=/home/palak/Documents/.android-worktrees/env/activate-env.sh bash scripts/pr_check.sh` (7/7 stages), visual audit of `build/ui-audit/screenshots/*.png`, and **4 scoped `/adversarial-review` slices (`<= 2,000` LOC/slice) + cross-slice integration pass**.
- Conventional commits without `Co-Authored-By` trailers.
- **New English strings (ALL added once in Wave 0 to `app/src/main/res/values/strings.xml` — never edited by parallel workers):**
  - `library_screen_books_in_progress_title` = "Books in progress"
  - `library_screen_series_in_progress_title` = "Series in progress"
  - `series_screen_title` = "Series"
  - `series_progress_summary` = "%1$d of %2$d listened"
  - `series_book_state_finished` = "Finished"
  - `series_book_state_not_started` = "Not started"
  - `series_empty` = "No books found in this series"
  - `series_loading_error` = "Unable to load this series"
  - `action_mark_completed` = "Mark as completed"
  - `action_mark_new` = "Mark as new"
  - `action_download_book` = "Download book"
  - `action_pause_download` = "Pause download"
  - `action_resume_download` = "Resume download"
  - `action_stop_download` = "Stop download"
  - `action_remove_download` = "Remove download"
  - `action_retry_download` = "Retry download"
  - `action_open_series` = "Open series"
  - `action_download_series` = "Download entire series"
  - `action_pause_series_downloads` = "Pause downloads"
  - `action_resume_series_downloads` = "Resume downloads"
  - `action_stop_series_downloads` = "Stop downloads"
  - `action_remove_series_downloads` = "Remove downloads"
  - `action_mark_series_completed` = "Mark series as completed"
  - `action_mark_series_new` = "Mark series as new"
  - `action_confirm_mark_series_completed` = "Mark all %1$d books in this series as completed?"
  - `action_confirm_mark_series_new` = "Reset progress for all %1$d books in this series?"
  - `action_confirm_remove_series_downloads` = "Remove downloaded audio for all books in this series?"
  - `action_pending_sync` = "Waiting to sync"
  - `action_sync_failed` = "Sync failed"
  - `action_retry_sync` = "Retry sync"
  - `notification_content_caching_title_item` = "Downloading %1$s"
  - `notification_download_queue_suffix` = "%1$d of %2$d"
  - `notification_download_progress` = "%1$d%% · %2$s · %3$s left"
  - `notification_download_progress_no_eta` = "%1$d%% · %2$s"
  - `notification_download_progress_percent` = "%1$d%%"
  - `notification_download_paused` = "Paused · %1$d%%"
  - `notification_download_paused_unknown` = "Paused"
  - `notification_action_pause` = "Pause"
  - `notification_action_resume` = "Resume"
  - `notification_action_delete` = "Delete"
  - `notification_action_retry` = "Retry"
  - `download_error_out_of_space` = "Not enough free space"
  - `download_error_stalled` = "Download timed out"
  - `download_error_http` = "Server error (%1$d)"
  - `download_state_paused` = "Paused"
  - `download_state_queued` = "Queued"
  - `download_state_error` = "Download failed"
  - `operation_error_http` = "Server error (%1$d)"

## Review Focus

The five input classes / failure modes most likely to bite a real user, each pinned by tests in the task that owns the code:

1. **Account switch / logout with queued work**: a user logs out (or logs in as another account) while progress marks, offline playback sessions, bookmarks and downloads are pending `[Task 10, Task 11, Task 12, Task 13, Task 26, Task 28, Task 32]`. A reasonable person expects no old-account action to be sent with the new token, no old progress/catalogue/downloads to appear, and no old download to resume.
2. **Active playback while marking the playing book completed/new**: the player is mid-book, an offline session is accumulating, and the sync loop is running `[Task 11, Task 12, Task 22]`. A reasonable person expects the book to stay at start, not be re-marked in progress by a stale sync, and the active session not to be uploaded/deleted mid-play.
3. **Dying/restarting downloads**: pause/resume/delete during network stalls, timeouts, HTTP 500/404/416, server ignoring Range, or app process death `[Task 23, Task 24, Task 25, Task 26, Task 27]`. A reasonable person expects resume from already downloaded bytes, retries with backoff, a clear error after retries, and delete to actually remove files.
4. **Messy real library metadata**: 1943 books / 265 series; sequences `"01"`, `"08"`, `"5.6"`, `"39.5"`, ranges `"1-4"`; 1 book in 2 series; 63 standalone books; a 77-book series; null/blank titles/descriptions; podcast libraries `[Task 1, Task 3, Task 4, Task 9, Task 15, Task 17, Task 30, Task 31]`. A reasonable person expects the series list to be complete and in reading order and the app not to crash or empty a screen.
5. **Offline / slow server**: cached library/series/Continue listening metadata must render while offline, and an `only-if-cached` miss must map to `NetworkError` so the local fallback runs `[Task 13, Task 15, Task 19, Task 28, Task 31]`. A reasonable person expects previously loaded books/series to open and downloaded books to play, and the app not to hang.

## Execution Pre-flight (every shell)

```bash
cd /mnt/media_backups/lissen-android-smart/.worktrees/series-experience
export LISSEN_ENV_ACTIVATE=/home/palak/Documents/.android-worktrees/env/activate-env.sh
source "$LISSEN_ENV_ACTIVATE"
init_wt_gradle_home "$PWD/.gradle-user-home"
```

Single unit-test fast loop:

```bash
./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.<TestClass>" 2>&1 | tail -c 4000
```

Lint + format:

```bash
./gradlew $GRADLE_OFFLINE_FLAGS formatKotlin lintKotlin 2>&1 | tail -c 4000
```

Focused Compose/instrumentation test (**Coordinator ONLY — never inside parallel author workers; requires `UI_MIN_COMPOSE_PNGS=0`**):

```bash
UI_SHARD=compose COMPOSE_CLASSES="<fully.qualified.TestClass>" UI_MIN_TESTS=1 UI_MIN_COMPOSE_PNGS=0 \
  bash scripts/ui_emulator_check.sh --skip-build
```

## Swarm SDD & Red-Green TDD Execution Architecture (Wave 0 → Wave 6)

- **Branch Base:** Wait for open PR #45 (`chore/sync-upstream-03839204`) to merge to `main`, then rebase `feat/series-experience` onto `origin/main` (preserving PR #44 `app/.snyk`, `OAuthCallbackUrl`, `mock_abs_server.py` `secrets` tokens, and PR #45 6-chapter `book-1` & `ChaptersTimerOption`).
- **Host RAM & Gradle Cap:** Host has 17 GiB available RAM (10 GiB swap already used). Up to 4–5 workers may read/edit concurrently, but **MAX 2 concurrent `./gradlew` builds** (`MAX 1` while KVM emulator is running). Pass `-Dorg.gradle.jvmargs=-Xmx3g` (keep `-Dorg.gradle.workers.max=4` per `AGENTS.md §5`). Pre-warm Gradle `9.9.4` transforms once in Wave 0.
- **Emulator Serialization:** `scripts/ui_emulator_check.sh` hardcodes `EMU_PORT=5584`, `AVD=lissen-smart-ui-34-5584`, and `pkill -f "avd ..."`. Author workers NEVER invoke `ui_emulator_check.sh` or touch `adb`; they run pure JVM Red-Green (`:app:testDebugUnitTest`) + `:app:compileDebugAndroidTestKotlin` + `formatKotlin lintKotlin`. The **Coordinator runs 1 serial emulator gate per merged wave** (passing `UI_MIN_COMPOSE_PNGS=0` for focused shards, clearing `app/build/kspCaches/debugAndroidTest` + `-Pksp.incremental=false` when any `@HiltAndroidTest` is added).
- **Worker Hygiene:** `<= 2` tasks / `<= 40` target turns per worker; verify `git status --ignored` excludes `.gradle-user-home/`, `.gradle-wt/`, `build/`, `.superpowers/`; `swarm(action="kill")` immediately after each worker merges.
- **Strictly Disjoint Wave DAG (0 shared files per parallel wave):**
  - **Wave 0 (Coordinator sequential):** Rebase onto `origin/main` (post-PR-#45) → warm Gradle `9.9.4` → commit ALL new `strings.xml` keys once + `backup_rules.xml` & `data_extraction_rules.xml` (all 4 SQLite files: `lissen_local_cache_storage`, `-wal`, `-shm`, `-journal`) + `BackupRulesTest`.
  - **Wave 1 (4 parallel workers):** `1A` (Tasks 1+3+`LibraryItemsResponse`), `1B` (Atomic Room v27: Tasks 4+7+10+OfflineSession half of 12 + `CatalogBookSeriesEntity` + `27.json` + `OutboxGate`), `1C` (Tasks 2+23+24-pure), `1D` (Tasks 6+29). *Gate:* `lintKotlin` + `:app:testDebugUnitTest` + `--selftest` + 1 emulator run (`UI_MIN_COMPOSE_PNGS=0`, `LocalCacheStorageMigrationTest`).
  - **Wave 2 (3 parallel workers):** `2A` (Tasks 5+19-ch+25-ch+28-ch: raw `PagedItems<LibraryItem>`, 2-file HTTP cache, `NetworkService` in `AudioBookShelfApiService`), `2B` (Tasks 8+9+19-local+27-dao+31-local), `2C` (Task 22 `MediaRepository.restartFromBeginning(isFinished)` + `PlaybackSynchronizationService.resetForManualMark`). *Gate:* `lintKotlin` + `:app:testDebugUnitTest` + 1 emulator run (`UI_MIN_COMPOSE_PNGS=0`, `CatalogRepositoryTest`).
  - **Wave 3 (`3.0` Coordinator `LissenMediaProvider` hub → 3 parallel workers → `3.5` Coordinator integration):**
    - `3.0`: `AccountDataResetter` interface, `ContentActionTargets`, `LissenMediaProvider.kt` (`Provider<AccountDataResetter>`, progress/catalog pass-throughs).
    - `3A`: Tasks 11+bookmark half of 12+30-service (delete `OfflineSessionSyncModule.kt`).
    - `3B`: Collapsed `@Singleton DownloadCoordinator` + Tasks 25+26+27-autocache + `StorageSpaceProvider` + `DownloadActionReceiver` + `DownloadQueueRecoveryComponent`.
    - `3C`: Tasks 14-nav+16-sheets+18-links+20-carousel.
    - `3.5`: `AccountDataResetterImpl`, `DisconnectServerComposable`, `ConnectionSettingsViewModel`, `ContentActionsViewModel` (single Room `@Transaction`).
    - *Gate:* `lintKotlin` + `:app:testDebugUnitTest` + 1 emulator run (`UI_MIN_COMPOSE_PNGS=0`, `ContentCachingRollbackIntegrationTest`, `ContentCachingNotificationServiceTest`, `SeriesRouteTest`, `BookActionSheetTest`, `SeriesActionSheetTest`, `BookCoverCarouselTest`).
  - **Wave 4 (4 parallel workers → `4.5` Coordinator `AppNavHost.kt`):** `4A` (Tasks 15+17+31-vm), `4B` (Tasks 19-vm+20+21+28/30-lib), `4C` (Task 18), `4D` (Task 27-ui). *4.5:* `AppNavHost.kt` route registration. *Gate:* `lintKotlin` + `:app:testDebugUnitTest` + debug/`androidTest` assemble + 1 emulator run (`UI_MIN_COMPOSE_PNGS=0`, Wave 4 Compose tests).
  - **Wave 5 (2 parallel workers):** `5A` (`SeriesE2ETest`, `ContinueListeningE2ETest`, `DownloadControlE2ETest`, `SeriesExperienceUxVisualAndroidTest` `18_`–`25_`), `5B` (`minifiedTest/.../SeriesExperienceE2ETest.kt`, `scripts/ui_emulator_check.sh`, `.github/workflows/instrumented_smoke.yml`, `docs/e2e-test-plan.md`, `docs/minified-e2e-business-cases.md`, `docs/minified-e2e-coverage-map.md`). *Gate:* Full 7/7 `LISSEN_ENV_ACTIVATE=... bash scripts/pr_check.sh`.
  - **Wave 6 (Coordinator):** Real ABS `tester` smoke (`http://10.0.2.2:13378`) → **4 scoped `/adversarial-review` slices (`<= 2,000` LOC/slice) + cross-slice integration pass** + `/ponytail-review` + `/caveman-review` + Independent Visual Screenshot Auditor → single unified PR via `lissen-smart-pr` (`scripts/check_pr_template.py`).

## File Map

**New source files**
- `app/src/main/kotlin/org/grakovne/lissen/common/SeriesLabels.kt` — parse ABS `seriesName` into labels.
- `app/src/main/kotlin/org/grakovne/lissen/domain/BookProgress.kt` — `BookProgress` (incl. `progressId`), `BookProgressState`, `mergeBookProgress` (merged).
- `app/src/main/kotlin/org/grakovne/lissen/domain/ContinueListening.kt` — `ContinueListening`, `SeriesInProgress`, `SeriesInProgressKind`.
- `app/src/main/kotlin/org/grakovne/lissen/domain/UpdateMediaProgressRequest.kt` — ABS PATCH payload.
- `app/src/main/kotlin/org/grakovne/lissen/domain/PendingAction.kt` — outbox types and payloads.
- `app/src/main/kotlin/org/grakovne/lissen/domain/DownloadQueue.kt` — queue state enum and `DownloadQueueItem`.
- `app/src/main/kotlin/org/grakovne/lissen/domain/ContentActionTargets.kt` — `BookActionTarget`, `SeriesActionTarget`, `BookActionState`.
- `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/entity/PendingActionEntity.kt`
- `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/entity/DownloadQueueEntity.kt`
- `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/entity/CatalogEntities.kt`
- `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/dao/PendingActionDao.kt`
- `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/dao/DownloadQueueDao.kt`
- `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/dao/CatalogDao.kt`
- `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/api/PendingActionRepository.kt`
- `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/api/DownloadQueueRepository.kt`
- `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/DownloadCoordinator.kt` (collapsed controller + runner + session registry + status store + progress)
- `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/DownloadActionReceiver.kt` (non-exported `BroadcastReceiver` using `goAsync()`)
- `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/DownloadQueueRecoveryComponent.kt` (`ProcessLifecycleOwner ON_START` recovery)
- `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/StorageSpaceProvider.kt` (pure-Kotlin interface + `StatFs` Android impl)
- `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/api/CatalogRepository.kt`
- `app/src/main/kotlin/org/grakovne/lissen/content/outbox/PendingActionProcessor.kt`
- `app/src/main/kotlin/org/grakovne/lissen/content/outbox/ContentOutboxModule.kt`
- `app/src/main/kotlin/org/grakovne/lissen/content/outbox/ProgressChangeNotifier.kt`
- `app/src/main/kotlin/org/grakovne/lissen/content/outbox/OutboxGate.kt` (`AtomicLong sessionGeneration` + short DB-only `Mutex`)
- `app/src/main/kotlin/org/grakovne/lissen/content/outbox/AccountDataResetter.kt` (interface + `@Singleton AccountDataResetterImpl`)
- `app/src/main/kotlin/org/grakovne/lissen/channel/common/OperationErrorExt.kt`
- `app/src/main/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/converter/MediaProgressResponseConverter.kt`
- `app/src/main/kotlin/org/grakovne/lissen/domain/CatalogSeries.kt`
- `app/src/main/kotlin/org/grakovne/lissen/ui/screens/player/composable/SeriesLinksComposable.kt`
- `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/CatalogSyncModule.kt`
- `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/CatalogSyncService.kt`
- `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/CatalogBookEntityConverter.kt`
- `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/DownloadSpeedMeter.kt`
- `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/DownloadRetryPolicy.kt`
- `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/DownloadNotificationContent.kt`
- `app/src/main/kotlin/org/grakovne/lissen/content/cache/temporary/CoverCachePruner.kt`
- `app/src/main/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/model/user/PersonalizedFeedSeriesAdapter.kt`
- `app/src/main/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/api/ApiHttpCache.kt` (64 MB `Cache`, `RefreshScope`, locked `urls()` `MutableIterator.remove()` eviction)
- `app/src/main/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/api/ApiCacheInterceptors.kt` (`ApiCachePolicy`, `ResponseCacheInterceptor`, `OfflineFallbackInterceptor`, `RefreshInterceptor`)
- `app/src/androidTest/kotlin/org/grakovne/lissen/ui/screens/visual/SeriesExperienceUxVisualAndroidTest.kt` (`18_`–`25_` screenshots)
- `minifiedTest/src/main/kotlin/org/grakovne/lissen/minifiedtest/SeriesExperienceE2ETest.kt` (R8 E2E for all 5 features)
- `app/src/main/kotlin/org/grakovne/lissen/ui/screens/series/SeriesScreen.kt`
- `app/src/main/kotlin/org/grakovne/lissen/ui/screens/series/SeriesViewModel.kt`
- `app/src/main/kotlin/org/grakovne/lissen/ui/screens/series/composables/SeriesHeaderComposable.kt`
- `app/src/main/kotlin/org/grakovne/lissen/ui/screens/series/composables/SeriesBookRowComposable.kt`
- `app/src/main/kotlin/org/grakovne/lissen/ui/screens/common/BookActionSheet.kt`
- `app/src/main/kotlin/org/grakovne/lissen/ui/screens/common/SeriesActionSheet.kt`
- `app/src/main/kotlin/org/grakovne/lissen/viewmodel/ContentActionsViewModel.kt`
- `app/schemas/org.grakovne.lissen.content.cache.persistent.LocalCacheStorage/27.json` (generated by KSP)

**Modified source files (main)**
- `domain/RecentBook.kt`, `domain/CacheStatus.kt`, `domain/OfflineSession.kt`, `domain/DetailedItem.kt`, `domain/Bookmark.kt`
- `common/SeriesOrdering.kt`
- `channel/common/OperationError.kt`, `channel/common/OkHttpClient.kt`, `channel/common/ApiClient.kt`
- `channel/common/MediaChannel.kt`
- `channel/audiobookshelf/common/AudiobookshelfChannel.kt`
- `channel/audiobookshelf/library/LibraryAudiobookshelfChannel.kt`
- `channel/audiobookshelf/common/api/AudioBookshelfRepository.kt`
- `channel/audiobookshelf/common/client/AudiobookshelfApiClient.kt`
- `channel/audiobookshelf/common/api/AudioBookShelfApiService.kt`
- `channel/audiobookshelf/common/api/SafeApiCall.kt`
- `channel/audiobookshelf/common/converter/RecentListeningResponseConverter.kt`
- `channel/audiobookshelf/common/model/user/PersonalizedFeedResponse.kt`
- `channel/audiobookshelf/library/model/LibraryItemsResponse.kt`
- `content/LissenMediaProvider.kt`
- `content/cache/persistent/CacheState.kt`, `LocalCacheStorage.kt`, `LocalCacheModule.kt`, `Migrations.kt`, `LocalCacheRepository.kt`
- `content/cache/persistent/dao/CachedBookDao.kt` (adds `isInCatalog(bookId)`), delete `OfflineSessionEntity.kt`, `OfflineSessionDao.kt`, `OfflineSessionEntityMapping.kt`, `OfflineSessionSyncModule.kt`, `ContentCachingExecutor.kt`
- `content/cache/persistent/api/CachedBookRepository.kt`, `OfflineSessionRepository.kt`
- `content/cache/temporary/CachedBookmarkProvider.kt`, `ShortTermCacheStorageProperties.kt`, `CachedCoverProvider.kt`, `GroupCoverProvider.kt`
- `content/cache/persistent/CachingSessionRegistry.kt`, `ContentCachingManager.kt`, `ContentCachingService.kt`, `ContentCachingNotificationService.kt`, `ContentCachingProgress.kt`, `ContentAutoCachingService.kt`
- `viewmodel/CachingModelView.kt`, `viewmodel/LibraryViewModel.kt`, `viewmodel/ConnectionSettingsViewModel.kt`
- `ui/navigation/Route.kt`, `AppNavHost.kt`, `AppNavigationService.kt`
- `ui/screens/player/PlayerScreen.kt`, `ui/screens/player/composable/TrackDetailsComposable.kt`, `MediaDetailComposable.kt`, `FinishedBookSuggestionComposable.kt`
- `ui/screens/library/LibraryScreen.kt`, `ui/screens/library/composables/RecentBooksComposable.kt`, `BookComposable.kt`, `SeriesComposable.kt`, `LibraryGroupComposable.kt`, `LibraryGridGroupComposable.kt`
- `ui/components/BookCoverCarousel.kt`
- `ui/screens/settings/advanced/cache/CachedItemsSettingsScreen.kt`, `ui/screens/player/composable/DownloadsComposable.kt`
- `app/src/main/res/values/strings.xml`, `app/src/main/res/xml/backup_rules.xml`, `app/src/main/res/xml/data_extraction_rules.xml`
- `scripts/mock_abs_server.py`, `scripts/ui_emulator_check.sh` (test class lists)

---

## Phase 0 — Foundations

### Task 1: Series labels and numeric sequence ordering

**Files:**
- Create: `app/src/main/kotlin/org/grakovne/lissen/common/SeriesLabels.kt`
- Modify: `app/src/main/kotlin/org/grakovne/lissen/common/SeriesOrdering.kt`
- Test: `app/src/test/kotlin/org/grakovne/lissen/common/SeriesLabelsTest.kt` (new), `app/src/test/kotlin/org/grakovne/lissen/common/SeriesOrderingTest.kt` (extend)

**Interfaces:**
- Consumes: existing `Book.seriesSequence(seriesName: String? = null): String?` and `List<Book>.sortedBySeriesPosition(seriesName: String? = null): List<Book>`.
- Produces:
  - `data class SeriesLabel(val name: String, val sequence: String?)`
  - `fun parseSeriesLabels(raw: String?): List<SeriesLabel>`
  - `fun seriesSequenceValue(sequence: String?): Double?`

- [ ] **Step 1: Write failing tests**

Create `SeriesLabelsTest.kt`:

```kotlin
package org.grakovne.lissen.common

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SeriesLabelsTest {
  @Test
  fun `single label keeps name and sequence`() {
    assertEquals(listOf(SeriesLabel("Midnight Tales", "2")), parseSeriesLabels("Midnight Tales #2"))
  }

  @Test
  fun `label without sequence keeps the whole name`() {
    assertEquals(listOf(SeriesLabel("Standalone Saga", null)), parseSeriesLabels("Standalone Saga"))
  }

  @Test
  fun `multiple labels are split on comma-space`() {
    assertEquals(
      listOf(SeriesLabel("Ryanverse", "7"), SeriesLabel("Jack Ryan", "6")),
      parseSeriesLabels("Ryanverse #7, Jack Ryan #6"),
    )
  }

  @Test
  fun `blank and null input produce no labels`() {
    assertTrue(parseSeriesLabels(null).isEmpty())
    assertTrue(parseSeriesLabels("   ").isEmpty())
  }

  @Test
  fun `leading zeros and decimal sequences are preserved as text`() {
    assertEquals(listOf(SeriesLabel("Dune", "01"), SeriesLabel("Other", "5.6")), parseSeriesLabels("Dune #01, Other #5.6"))
  }

  @Test
  fun `real-collection series names with commas and multiple series parse intact`() {
    // Real-data provenance: ABS 2.37.1 live DB (2026-12-24) — 3 comma-series (19 books) + Night Fall 2-series book.
    assertEquals(
      listOf(SeriesLabel("Fred, the Vampire Accountant", "01")),
      parseSeriesLabels("Fred, the Vampire Accountant #01"),
    )
    assertEquals(
      listOf(SeriesLabel("Fred, the Vampire Accountant (GraphicAudio)", "01")),
      parseSeriesLabels("Fred, the Vampire Accountant (GraphicAudio) #01"),
    )
    assertEquals(
      listOf(SeriesLabel("Have Sword, Will Travel", "01")),
      parseSeriesLabels("Have Sword, Will Travel #01"),
    )
    assertEquals(
      listOf(SeriesLabel("Secret Histories (Eddie Drood)", "12"), SeriesLabel("Nightside", "13")),
      parseSeriesLabels("Secret Histories (Eddie Drood) #12, Nightside #13"),
    )
    assertEquals(
      listOf(SeriesLabel("Series A", "1"), SeriesLabel("Series B", null)),
      parseSeriesLabels("Series A #1, Series B"),
    )
  }
}
```

Append to `SeriesOrderingTest.kt`:

```kotlin
  @Test
  fun `leading zeros compare numerically`() {
    val ordered =
      listOf(
        book("ten", series = "Dune #10"),
        book("one", series = "Dune #01"),
        book("eight", series = "Dune #08"),
      ).sortedBySeriesPosition()

    assertEquals(listOf("one", "eight", "ten"), ordered.map { it.id })
  }

  @Test
  fun `decimal and range sequences order by their numeric start`() {
    val ordered =
      listOf(
        book("range", series = "Dune #1-4"),
        book("decimal", series = "Dune #1.5"),
        book("one", series = "Dune #01"),
        book("first", series = "Dune #1.0"),
      ).sortedBySeriesPosition()

    assertEquals(listOf("one", "first", "range", "decimal"), ordered.map { it.id }) // single sequences sort before ranges; tiebreak by title then id
  }

  @Test
  fun `seriesSequenceValue returns null for malformed values`() {
    assertNull(seriesSequenceValue(null))
    assertNull(seriesSequenceValue(""))
    assertNull(seriesSequenceValue("abc"))
    assertNull(seriesSequenceValue("-1"))
    assertNull(seriesSequenceValue("1e309"))
    assertNull(seriesSequenceValue("1.2.3"))
    assertEquals(5.6, seriesSequenceValue("5.6"))
    assertEquals(1.0, seriesSequenceValue("1-4"))
    assertEquals(8.0, seriesSequenceValue("08"))
  }
```

- [ ] **Step 2: Run the tests and watch them fail**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.common.SeriesLabelsTest" --tests "org.grakovne.lissen.common.SeriesOrderingTest" 2>&1 | tail -c 4000`
Expected: compilation failure for missing `SeriesLabel`/`parseSeriesLabels`/`seriesSequenceValue`.

- [ ] **Step 3: Implement `SeriesLabels.kt` and update `SeriesOrdering.kt`**

`SeriesLabels.kt`:

```kotlin
package org.grakovne.lissen.common

data class SeriesLabel(val name: String, val sequence: String?)

private val LABELED_SEGMENT = Regex("""(.+?)\s+#([^\s,]+)(?:,\s+|$)""")

fun parseSeriesLabels(raw: String?): List<SeriesLabel> {
  val trimmed = raw?.trim().orEmpty()
  if (trimmed.isEmpty()) return emptyList()
  val matches = LABELED_SEGMENT.findAll(trimmed).toList()
  if (matches.isEmpty()) return listOf(SeriesLabel(trimmed, null))
  val labels = matches.map { SeriesLabel(it.groupValues[1].trim(), it.groupValues[2].trim()) }.toMutableList()
  val tail = trimmed.substring(matches.last().range.last + 1).trim().removePrefix(",").trim()
  if (tail.isNotEmpty()) labels += SeriesLabel(tail, null)
  return labels
}
```

`SeriesOrdering.kt`:
- Add `private val SEQUENCE_VALUE = Regex("""^(\d+(?:\.\d+)?)(?:-\d+(?:\.\d+)?)?$""")`.
- Add `fun seriesSequenceValue(sequence: String?): Double?` that trims, matches, returns group 1 `toDoubleOrNull()?.takeIf { it.isFinite() }`.
- In `sortedBySeriesPosition`, build the per-series `Regex` once when `seriesName != null`, compute each book's sequence key once, and sort deterministically by `(numericValue nullsLast, isRangeSequence [single before range], title.lowercase(), id)` so all 3 real ABS float-collision series (`Star Wars: The New Jedi Order` `'01'`/`'1-19'`, `Descendants of War` `'4'`/`'04'`, `Star Wars: Rise of the Empire Era (Legends)` `'01'`/`'01'`) never jump order (also pin these 3 pairs in `SeriesOrderingTest` and delegate `LibraryAudiobookshelfChannel.sortedSearchResults()` to `seriesSequenceValue`):
  ```kotlin
  fun List<Book>.sortedBySeriesPosition(seriesName: String? = null): List<Book> {
    val matcher = seriesName?.trim()?.takeIf { it.isNotEmpty() }?.let { Regex("(?:^|, )${Regex.escape(it)} #([^,]+)") }
    return map { book ->
      val rawSeq = sequenceOf(book, matcher)?.trim()
      Triple(book, seriesSequenceValue(rawSeq), rawSeq?.contains('-') == true)
    }
      .sortedWith(compareBy(nullsLast<Double>()) { it.second }.thenBy { it.third }.thenBy { it.first.title.lowercase() }.thenBy { it.first.id })
      .map { it.first }
  }
  ```
  where `sequenceOf(book, matcher)` uses `matcher.find(line)?.groupValues?.get(1)` when `matcher != null`, else `book.series?.substringAfterLast('#', "")`.

- [ ] **Step 4: Run the tests and watch them pass**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.common.SeriesLabelsTest" --tests "org.grakovne.lissen.common.SeriesOrderingTest" 2>&1 | tail -c 4000`
Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/common/SeriesLabels.kt app/src/main/kotlin/org/grakovne/lissen/common/SeriesOrdering.kt app/src/test/kotlin/org/grakovne/lissen/common/SeriesLabelsTest.kt app/src/test/kotlin/org/grakovne/lissen/common/SeriesOrderingTest.kt
git commit -m "feat(series): parse series labels and numeric sequence values"
```

---

### Task 2: Cache state extensions and HTTP-status-preserving errors

**Files:**
- Modify: `app/src/main/kotlin/org/grakovne/lissen/domain/CacheStatus.kt`, `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/CacheState.kt`, `app/src/main/kotlin/org/grakovne/lissen/channel/common/OperationError.kt`, `app/src/main/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/api/SafeApiCall.kt`, `app/src/main/res/values/strings.xml`
- Test: `app/src/test/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/api/SafeApiCallTest.kt` (extend), `app/src/test/kotlin/org/grakovne/lissen/channel/common/OperationErrorTest.kt` (extend), `app/src/test/kotlin/org/grakovne/lissen/channel/common/OperationErrorTransientTest.kt` (new)

**Interfaces:**
- Produces:
  - `CacheStatus.Paused : CacheStatus`
  - `CacheState(status: CacheStatus, progress: Double = 0.0, bytesDone: Long = 0L, bytesTotal: Long = 0L, bytesPerSecond: Long = 0L, etaSeconds: Long? = null, message: String? = null)`
  - `OperationError.HttpError(val code: Int, val message: String? = null) : OperationError()`
  - `fun OperationError.isTransientFailure(): Boolean`

- [ ] **Step 1: Write failing tests**

Append to `SafeApiCallTest.kt`:

```kotlin
  @Test
  fun `500 preserves the http status`() =
    runTest {
      val result = safeApiCall<String>(preferences, cache) { Response.error(500, "".toResponseBody()) }

      assertEquals(OperationError.HttpError(500), (result as OperationResult.Error).code)
    }

  @Test
  fun `400 preserves the http status`() =
    runTest {
      val result = safeApiCall<String>(preferences, cache) { Response.error(400, "".toResponseBody()) }

      assertEquals(OperationError.HttpError(400), (result as OperationResult.Error).code)
    }

  @Test
  fun `429 preserves the http status`() =
    runTest {
      val result = safeApiCall<String>(preferences, cache) { Response.error(429, "".toResponseBody()) }

      assertEquals(OperationError.HttpError(429), (result as OperationResult.Error).code)
    }
```

Create `OperationErrorTransientTest.kt`:

```kotlin
package org.grakovne.lissen.channel.common

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OperationErrorTransientTest {
  @Test
  fun `network and internal errors are transient`() {
    assertTrue(OperationError.NetworkError.isTransientFailure())
    assertTrue(OperationError.InternalError.isTransientFailure())
  }

  @Test
  fun `http 408 429 and 5xx are transient`() {
    assertTrue(OperationError.HttpError(408).isTransientFailure())
    assertTrue(OperationError.HttpError(429).isTransientFailure())
    assertTrue(OperationError.HttpError(500).isTransientFailure())
    assertTrue(OperationError.HttpError(503).isTransientFailure())
  }

  @Test
  fun `http 4xx other than 408 and 429 are permanent`() {
    assertFalse(OperationError.HttpError(400).isTransientFailure())
    assertFalse(OperationError.HttpError(401).isTransientFailure())
    assertFalse(OperationError.HttpError(404).isTransientFailure())
    assertFalse(OperationError.Unauthorized.isTransientFailure())
    assertFalse(OperationError.NotFoundError.isTransientFailure())
  }
}
```

Append to `OperationErrorTest.kt`:

```kotlin
  @Test
  fun `HttpError maps to server error message with the status code`() {
    every { context.getString(R.string.operation_error_http, 503) } returns "server-error-503"

    assertEquals("server-error-503", OperationError.HttpError(503).makeText(context))
  }
```

- [ ] **Step 2: Run tests and watch them fail**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.channel.audiobookshelf.common.api.SafeApiCallTest" --tests "org.grakovne.lissen.channel.common.OperationErrorTransientTest" --tests "org.grakovne.lissen.channel.common.OperationErrorTest" 2>&1 | tail -c 4000`
Expected: compilation failures for missing `HttpError` / `isTransientFailure`.

- [ ] **Step 3: Implement**

- `CacheStatus.kt`: add `data object Paused : CacheStatus()`.
- `CacheState.kt`: add the six new fields with the defaults above.
- `OperationError.kt`: add `data class HttpError(val code: Int, val message: String? = null) : OperationError()` and the `makeText` branch `is OperationError.HttpError -> context.getString(R.string.operation_error_http, code)`.
- `SafeApiCall.kt`: change `errorForCode` `else ->` to `else -> OperationResult.Error(OperationError.HttpError(code))`; keep 401/403 → `Unauthorized`, 404 → `NotFoundError`. Also update `AudioBookshelfRepositoryIntegrationTest.kt:124` from `OperationError.InternalError` to `OperationError.HttpError(500)`.
- Add `channel/common/OperationErrorExt.kt` with `fun OperationError.isTransientFailure(): Boolean` (true for `NetworkError`, `InternalError`, `HttpError(code)` with `code == 408 || code == 429 || code in 500..599`; false otherwise) and make `playback/service/OfflineSessionSyncService.kt`'s `OperationError.isTransient()` delegate to it.
- `strings.xml`: add `<string name="operation_error_http">Server error (%1$d)</string>`.

- [ ] **Step 4: Run tests and watch them pass**

Run the same command as Step 2; Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/domain/CacheStatus.kt app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/CacheState.kt app/src/main/kotlin/org/grakovne/lissen/channel/common/OperationError.kt app/src/main/kotlin/org/grakovne/lissen/channel/common/OperationErrorExt.kt app/src/main/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/api/SafeApiCall.kt app/src/main/kotlin/org/grakovne/lissen/playback/service/OfflineSessionSyncService.kt app/src/main/res/values/strings.xml app/src/test/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/api/SafeApiCallTest.kt app/src/test/kotlin/org/grakovne/lissen/channel/common/OperationErrorTest.kt app/src/test/kotlin/org/grakovne/lissen/channel/common/OperationErrorTransientTest.kt
git commit -m "feat(api): preserve HTTP status and extend cache state"
```

---

### Task 3: Continue listening domain, feed models and converter

**Files:**
- Modify: `app/src/main/kotlin/org/grakovne/lissen/domain/RecentBook.kt`, `app/src/main/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/model/user/PersonalizedFeedResponse.kt`, `app/src/main/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/converter/RecentListeningResponseConverter.kt`, `app/src/main/kotlin/org/grakovne/lissen/channel/common/ApiClient.kt`
- Create: `app/src/main/kotlin/org/grakovne/lissen/domain/ContinueListening.kt`, `app/src/main/kotlin/org/grakovne/lissen/domain/BookProgress.kt`, `app/src/main/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/model/user/PersonalizedFeedSeriesAdapter.kt`
- Test: `app/src/test/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/converter/RecentListeningResponseConverterTest.kt` (extend), `app/src/test/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/model/user/PersonalizedFeedSeriesAdapterTest.kt` (new), `app/src/test/kotlin/org/grakovne/lissen/domain/BookProgressTest.kt` (new)

**Interfaces:**
- Produces:
  - `@Keep data class RecentBook(..., val listenedLastUpdate: Long?, val seriesName: String? = null)` (new field appended last)
  - `@Keep data class BookProgress(val libraryItemId: String, val currentTime: Double, val progress: Double, val isFinished: Boolean, val lastUpdate: Long)`
  - `fun mergeBookProgress(remote: List<BookProgress>, local: List<BookProgress>): Map<String, BookProgress>`
  - `@Keep data class ContinueListening(val books: List<RecentBook> = emptyList(), val series: List<SeriesInProgress> = emptyList())`
  - `@Keep data class SeriesInProgress(val seriesId: String?, val seriesName: String, val sequence: String?, val book: RecentBook, val kind: SeriesInProgressKind)`
  - `enum class SeriesInProgressKind { CURRENT, NEXT }`
  - `PersonalizedFeedItemMetadataResponse(title: String = "", subtitle: String?, authorName: String?, author: String?, seriesName: String? = null, series: PersonalizedFeedSeriesResponse? = null)`
  - `@Keep @JsonClass(generateAdapter = true) data class PersonalizedFeedSeriesResponse(val id: String? = null, val name: String? = null, val sequence: String? = null)`
  - `RecentListeningResponseConverter.applyContinueListening(response: List<PersonalizedFeedResponse>, progress: Map<String, Pair<Long, Double>>): ContinueListening`

- [ ] **Step 1: Write failing tests**

Add to `RecentListeningResponseConverterTest.kt` a helper allowing `seriesName`/`series`, then these tests:

```kotlin
  @Test
  fun `books in progress carry the raw series name`() {
    val response = listOf(feed(continueLabel, listOf(feedItem("1", seriesName = "Expeditionary Force #04"))))

    val book = converter.apply(response, emptyMap()).single()

    assertEquals("Expeditionary Force #04", book.seriesName)
  }

  @Test
  fun `series in progress combines a current series and a next unread series`() {
    val response =
      listOf(
        feed(continueLabel, listOf(feedItem("cur", title = "Black Ops", seriesName = "Expeditionary Force #04"))),
        feed(
          "LabelContinueSeries",
          listOf(feedItem("next", title = "Trigger Mortis", series = PersonalizedFeedSeriesResponse("s-bond", "James Bond", "01"))),
        ),
      )

    val result = converter.applyContinueListening(response, mapOf("cur" to (1000L to 0.35)))

    assertEquals(listOf("cur"), result.books.map { it.id })
    assertEquals(listOf("Expeditionary Force", "James Bond"), result.series.map { it.seriesName })
    assertEquals(listOf(SeriesInProgressKind.CURRENT, SeriesInProgressKind.NEXT), result.series.map { it.kind })
    assertEquals("cur", result.series[0].book.id)
    assertEquals("s-bond", result.series[1].seriesId)
    assertEquals("01", result.series[1].sequence)
    assertNull(result.series[1].book.listenedPercentage)
  }

  @Test
  fun `a series with two in-progress books picks the most recently updated one`() {
    val response =
      listOf(
        feed(
          continueLabel,
          listOf(
            feedItem("older", seriesName = "Expeditionary Force #03"),
            feedItem("newer", seriesName = "Expeditionary Force #04"),
          ),
        ),
      )

    val result = converter.applyContinueListening(response, mapOf("older" to (1000L to 0.1), "newer" to (3000L to 0.4)))

    assertEquals(1, result.series.size)
    assertEquals("newer", result.series.single().book.id)
  }

  @Test
  fun `a series present in both shelves is shown once as current`() {
    val response =
      listOf(
        feed(continueLabel, listOf(feedItem("cur", seriesName = "Expeditionary Force #04"))),
        feed("LabelContinueSeries", listOf(feedItem("next", series = PersonalizedFeedSeriesResponse("s-ef", "Expeditionary Force", "05")))),
      )

    val result = converter.applyContinueListening(response, emptyMap())

    assertEquals(1, result.series.size)
    assertEquals(SeriesInProgressKind.CURRENT, result.series.single().kind)
    assertEquals("cur", result.series.single().book.id)
  }

  @Test
  fun `standalone books are not in the series row`() {
    val response = listOf(feed(continueLabel, listOf(feedItem("standalone", seriesName = ""))))

    val result = converter.applyContinueListening(response, emptyMap())

    assertEquals(1, result.books.size)
    assertTrue(result.series.isEmpty())
  }

  @Test
  fun `current series are sorted by last update descending before next series`() {
    val response =
      listOf(
        feed(
          continueLabel,
          listOf(
            feedItem("a", seriesName = "Alpha #1"),
            feedItem("b", seriesName = "Beta #1"),
          ),
        ),
        feed("LabelContinueSeries", listOf(feedItem("n", series = PersonalizedFeedSeriesResponse("s-g", "Gamma", "1")))),
      )

    val result = converter.applyContinueListening(response, mapOf("a" to (1000L to 0.1), "b" to (3000L to 0.2)))

    assertEquals(listOf("Beta", "Alpha", "Gamma"), result.series.map { it.seriesName })
  }
```

Create `PersonalizedFeedSeriesAdapterTest.kt`:

```kotlin
package org.grakovne.lissen.channel.audiobookshelf.common.model.user

import com.squareup.moshi.Moshi
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class PersonalizedFeedSeriesAdapterTest {
  private val adapter = Moshi.Builder().add(PersonalizedFeedSeriesAdapter()).build().adapter(PersonalizedFeedResponse::class.java)

  private fun parse(seriesJson: String): PersonalizedFeedResponse =
    adapter.fromJson(
      """{"id":"shelf","labelStringKey":"LabelContinueSeries","entities":[{"id":"b1","libraryId":"lib","media":{"id":"m1","metadata":{"title":"Trigger Mortis","subtitle":null,"authorName":"Author","author":null,"series":$seriesJson}}}]}""",
    )!!

  @Test
  fun `reads the series object`() {
    assertEquals(PersonalizedFeedSeriesResponse("s1", "James Bond", "01"), parse("""{"id":"s1","name":"James Bond","sequence":"01"}""").entities.single().media?.metadata?.series)
  }

  @Test
  fun `reads the first entry of a series array`() {
    assertEquals(PersonalizedFeedSeriesResponse("s1", "James Bond", "01"), parse("""[{"id":"s1","name":"James Bond","sequence":"01"},{"id":"s2","name":"Other","sequence":"2"}]""").entities.single().media?.metadata?.series)
  }

  @Test
  fun `reads a string series and tolerates null`() {
    assertEquals(PersonalizedFeedSeriesResponse(name = "James Bond"), parse(""""James Bond"""").entities.single().media?.metadata?.series)
    assertNull(parse("null").entities.single().media?.metadata?.series)
  }
}
```

Create `BookProgressTest.kt`:

```kotlin
package org.grakovne.lissen.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class BookProgressTest {
  @Test
  fun `newer lastUpdate wins per book`() {
    val remote = listOf(BookProgress("b1", 10.0, 0.1, false, 1000L), BookProgress("b2", 20.0, 0.2, false, 1000L))
    val local = listOf(BookProgress("b1", 0.0, 0.0, true, 2000L))

    val merged = mergeBookProgress(remote, local)

    assertEquals(0.0, merged.getValue("b1").currentTime)
    assertEquals(true, merged.getValue("b1").isFinished)
    assertEquals(20.0, merged.getValue("b2").currentTime)
  }
}
```

- [ ] **Step 2: Run tests and watch them fail**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.channel.audiobookshelf.common.converter.RecentListeningResponseConverterTest" --tests "org.grakovne.lissen.channel.audiobookshelf.common.model.user.PersonalizedFeedSeriesAdapterTest" --tests "org.grakovne.lissen.domain.BookProgressTest" 2>&1 | tail -c 4000`
Expected: compilation failures for missing types/functions.

- [ ] **Step 3: Implement**

- Add `seriesName: String? = null` as the last field of `RecentBook`.
- Create `ContinueListening.kt`, `BookProgress.kt` (`mergeBookProgress` groups `remote + local` by `libraryItemId` and takes `maxBy { it.lastUpdate }`).
- `PersonalizedFeedResponse.kt`: make `PersonalizedFeedItemMediaResponse.metadata` nullable with default `null`; extend metadata as above; add `PersonalizedFeedSeriesResponse`.
- Create `PersonalizedFeedSeriesAdapter` with `@FromJson fun fromJson(reader: JsonReader): PersonalizedFeedSeriesResponse?` handling `NULL`, `BEGIN_OBJECT`, `BEGIN_ARRAY` (first object, skip rest), `STRING` (name only), and skip anything else; `@ToJson` writes `{id, name, sequence}` or null.
- Register the adapter in `ApiClient.kt`'s companion `Moshi.Builder().add(PersonalizedFeedSeriesAdapter()).build()` (this is the Retrofit Moshi, separate from `common/Moshi.kt`).
- In `RecentListeningResponseConverter`:
  - `apply` maps `seriesName = metadata.seriesName?.takeIf { it.isNotBlank() }` into `RecentBook`.
  - Add `applyContinueListening(response, progress)`:
    1. find `LabelContinueListening`, map entities to `RecentBook` (same as `apply`, with progress).
    2. for each book with non-blank `seriesName`, parse `parseSeriesLabels(seriesName).firstOrNull()` **first**, then group by `label.name.trim().lowercase()` (so `"Fred, the Vampire Accountant #01"` and `"#02"` merge into 1 card while `"(GraphicAudio)"` stays separate); pick the book with greatest `listenedLastUpdate` (null last) and create `SeriesInProgress(seriesId = null, seriesName = label.name, sequence = label.sequence, book = chosen, kind = CURRENT)`. Also add `LabelRecentSeries` / `LabelNewestAuthors` (media-less entity) resilience tests to `PersonalizedFeedSeriesAdapterTest`.
    3. find `LabelContinueSeries`, map entities to `RecentBook`; take `metadata.series` for `id/name/sequence` (fallback to `parseSeriesLabels(metadata.seriesName).firstOrNull()`); skip if normalized name is already present; create `SeriesInProgress(seriesId, seriesName, sequence, book, NEXT)`.
    4. order: `CURRENT` sorted by `book.listenedLastUpdate ?: 0L` descending (stable for ties), then `NEXT` in server order.
- Add tests to the same converter file for unknown shelves/missing media/null metadata continuing to work.

- [ ] **Step 4: Run tests and watch them pass**

Run the same command as Step 2; Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/domain/RecentBook.kt app/src/main/kotlin/org/grakovne/lissen/domain/ContinueListening.kt app/src/main/kotlin/org/grakovne/lissen/domain/BookProgress.kt app/src/main/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/model/user/PersonalizedFeedResponse.kt app/src/main/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/model/user/PersonalizedFeedSeriesAdapter.kt app/src/main/kotlin/org/grakovne/lissen/channel/common/ApiClient.kt app/src/main/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/converter/RecentListeningResponseConverter.kt app/src/test/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/converter/RecentListeningResponseConverterTest.kt app/src/test/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/model/user/PersonalizedFeedSeriesAdapterTest.kt app/src/test/kotlin/org/grakovne/lissen/domain/BookProgressTest.kt
git commit -m "feat(continue-listening): parse series shelves from the personalized feed"
```

---

### Task 4: Room v27 schema, entities, DAOs and migration

**Files:**
- Create: `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/entity/PendingActionEntity.kt`, `DownloadQueueEntity.kt`, `CatalogEntities.kt`
- Create: `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/dao/PendingActionDao.kt`, `DownloadQueueDao.kt`, `CatalogDao.kt`
- Modify: `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/LocalCacheStorage.kt` (version 27, entities + DAO accessors), `LocalCacheModule.kt` (add `MIGRATION_26_27`, provide the 3 new DAOs), `Migrations.kt` (add `MIGRATION_26_27`), `domain/OfflineSession.kt` (add `@JsonClass(generateAdapter = true)`)
- Generated: `app/schemas/org.grakovne.lissen.content.cache.persistent.LocalCacheStorage/27.json`
- Test: `app/src/androidTest/kotlin/org/grakovne/lissen/content/cache/persistent/LocalCacheStorageMigrationTest.kt` (extend)

**Interfaces:**
- Entities and columns exactly as in design §6.3 (five tables: `pending_actions`, `download_queue`, `catalog_books`, `catalog_series`, `catalog_state`).
- Produces Room DAOs: `PendingActionDao`, `DownloadQueueDao`, `CatalogDao` with the methods listed in design §6.3 and the implementation notes below.

- [ ] **Step 1: Write the failing migration test**

Add to `LocalCacheStorageMigrationTest.kt`:

```kotlin
  @Test
  fun migrate26To27_createsOutboxDownloadAndCatalogTables_andMigratesQueues() {
    helper.createDatabase(TEST_DB, 26).use { db ->
      db.execSQL("INSERT INTO detailed_books (id, title, duration, createdAt, updatedAt, libraryId) VALUES ('book-1', 'Dune', 0, 0, 0, 'lib-1')")
      db.execSQL("INSERT INTO media_progress (bookId, currentTime, isFinished, lastUpdate) VALUES ('book-1', 42.0, 0, 1000)")
      db.execSQL(
        """
        INSERT INTO offline_playback_session (id, libraryItemId, episodeId, libraryType, displayTitle, displayAuthor, duration, startTime, currentTime, timeListening, startedAt, updatedAt)
        VALUES ('session-1', 'book-1', NULL, 'LIBRARY', 'Dune', 'Frank Herbert', 300.0, 10.0, 55.0, 45.0, 1000, 46000)
        """.trimIndent(),
      )
      db.execSQL("INSERT INTO cached_bookmark (id, title, libraryItemId, createdAt, totalPosition, syncState) VALUES ('book-1:42', 'Mark', 'book-1', 2000, 42, 2)")
      db.execSQL("INSERT INTO cached_bookmark (id, title, libraryItemId, createdAt, totalPosition, syncState) VALUES ('book-1:43', 'Gone', 'book-1', 2001, 43, 3)")
      db.execSQL("INSERT INTO cached_bookmark (id, title, libraryItemId, createdAt, totalPosition, syncState) VALUES ('book-1:44', 'Synced', 'book-1', 2002, 44, 1)")
    }

    val db = helper.runMigrationsAndValidate(TEST_DB, 27, true, MIGRATION_26_27)

    val offlineAdapter = moshi.adapter(OfflineSession::class.java)
    val bookmarkAdapter = moshi.adapter(BookmarkPayload::class.java)

    db.query("SELECT id, type, payload, state FROM pending_actions ORDER BY id ASC").use { cursor ->
      val rows = mutableListOf<Triple<String, String, String>>()
      while (cursor.moveToNext()) {
        rows += Triple(cursor.getString(0), cursor.getString(1), cursor.getString(2))
      }

      // Verify (id, type) separately from raw JSON payload (decoded immediately below via Moshi DTOs)
      assertEquals(
        listOf(
          "bookmark:create:book-1:42" to "BOOKMARK_CREATE",
          "bookmark:delete:book-1:43" to "BOOKMARK_DELETE",
          "offline_session:session-1" to "OFFLINE_SESSION",
        ),
        rows.map { it.first to it.second },
      )

      val offline = offlineAdapter.fromJson(rows[2].third)
      assertEquals("book-1", offline?.libraryItemId)
      assertEquals(LibraryType.LIBRARY, offline?.libraryType)
      assertEquals(55.0, offline?.currentTime)

      val create = bookmarkAdapter.fromJson(rows[0].third)
      assertEquals("Mark", create?.title)
      assertEquals(42.0, create?.totalPosition)
    }

    db.query("SELECT name FROM sqlite_master WHERE type = 'table' AND name IN ('pending_actions','download_queue','catalog_books','catalog_series','catalog_state','offline_playback_session') ORDER BY name").use { cursor ->
      val names = mutableListOf<String>()
      while (cursor.moveToNext()) names += cursor.getString(0)
      assertEquals(listOf("catalog_books", "catalog_series", "catalog_state", "download_queue", "pending_actions"), names)
    }

    db.query("SELECT COUNT(*) FROM detailed_books WHERE id = 'book-1'").use { cursor ->
      assertTrue(cursor.moveToFirst())
      assertEquals(1, cursor.getInt(0))
    }
  }
```

Note: the test references `OfflineSession` and `BookmarkPayload` (Task 13 creates `BookmarkPayload`; to keep Task 4 self-contained, add the `BookmarkPayload` DTO in this task in `domain/PendingAction.kt`, and `OfflineSession` gets `@JsonClass(generateAdapter = true)` here). Add imports `org.grakovne.lissen.common.moshi`, `org.grakovne.lissen.domain.BookmarkPayload`, `org.grakovne.lissen.domain.LibraryType`, `org.grakovne.lissen.domain.OfflineSession`.

- [ ] **Step 2: Run the migration test and watch it fail**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS -Pksp.incremental=false :app:assembleDebugAndroidTest 2>&1 | tail -c 4000`
Expected: compilation failure for missing `MIGRATION_26_27` / `BookmarkPayload`.

- [ ] **Step 3: Implement entities, DAOs, migration**

- `PendingActionEntity(id, type, payload, createdAt, updatedAt, attempts, lastError, state)` with indices on `type` and `state`.
- `DownloadQueueEntity(itemId, title, seriesId, seriesTitle, optionId, currentPosition, libraryId, libraryType, state, sequential, bytesDone, bytesTotal, attempts, lastError, enqueuedAt, updatedAt)` with index on `seriesId`.
- **Atomic Wave 1B Room v27:** create all **6** tables — `PendingActionEntity`, `DownloadQueueEntity`, `CatalogBookEntity`, `CatalogBookSeriesEntity(bookId, seriesId, sequence)` (primary key `(bookId, seriesId)`, index `index_catalog_book_series_seriesId`), `CatalogSeriesEntity`, `CatalogStateEntity` (composite indices `index_catalog_books_libraryId_title`, `index_catalog_books_libraryId_author`) — and in the **same commit** remove `OfflineSessionEntity`, `OfflineSessionDao`, `OfflineSessionEntityMapping.kt` (cut `OfflineSessionRepository` over to `PendingActionRepository`) before exporting `27.json` once. Annotate `ProgressUpdatePayload` (nullable `isFinished`, `currentTime`, `progress`, `deleteProgressId`) and `BookmarkPayload` with `@Keep @JsonClass(generateAdapter = true)`. Coordinator runs migration test with `UI_SHARD=compose COMPOSE_CLASSES="org.grakovne.lissen.content.cache.persistent.LocalCacheStorageMigrationTest" UI_MIN_TESTS=1 UI_MIN_COMPOSE_PNGS=0 bash scripts/ui_emulator_check.sh --skip-build`.
- `LocalCacheStorage`: `version = 27`, add the 5 entities to `entities`, add `pendingActionDao()`, `downloadQueueDao()`, `catalogDao()`.
- `LocalCacheModule`: register `MIGRATION_26_27` and provide the 3 new DAOs.
- `MIGRATION_26_27`: create the 5 tables/indices; read `offline_playback_session` rows in a cursor, serialize each as `OfflineSession` JSON with `moshi.adapter(OfflineSession::class.java)` and insert into `pending_actions` (`id = "offline_session:" + id`, `type = "OFFLINE_SESSION"`, `state = "PENDING"`, timestamps from `startedAt`/`updatedAt`); read `cached_bookmark` rows with `syncState IN (2, 3)`, serialize `BookmarkPayload(libraryItemId, title, totalPosition.toDouble(), createdAt)`, insert with `id = "bookmark:create:" + libraryItemId + ":" + totalPosition` (syncState 2) or `"bookmark:delete:" + ...` (syncState 3), `type = "BOOKMARK_CREATE"` / `"BOOKMARK_DELETE"`, `createdAt = createdAt`, `updatedAt = createdAt`, `attempts = 0`, `state = "PENDING"`; `DROP TABLE offline_playback_session`. Use bound args in every `INSERT`.
- `domain/OfflineSession.kt`: add `@JsonClass(generateAdapter = true)` (keep `@Keep`).
- Create `domain/PendingAction.kt` with at least `BookmarkPayload` now (Task 13 extends it with the rest).
- Build once to generate `27.json` and commit it.

- [ ] **Step 4: Run the migration test and watch it pass**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS -Pksp.incremental=false :app:assembleDebugAndroidTest 2>&1 | tail -c 4000`, then boot/run the migration test class with `scripts/ui_emulator_check.sh` (or `adb shell am instrument` after installing the debug APKs) with `-e class org.grakovne.lissen.content.cache.persistent.LocalCacheStorageMigrationTest`.
Expected: all tests pass, including `migrate26To27_createsOutboxDownloadAndCatalogTables_andMigratesQueues`.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent app/src/main/kotlin/org/grakovne/lissen/domain/OfflineSession.kt app/src/main/kotlin/org/grakovne/lissen/domain/PendingAction.kt app/schemas app/src/androidTest/kotlin/org/grakovne/lissen/content/cache/persistent/LocalCacheStorageMigrationTest.kt
git commit -m "feat(cache): add v27 schema for outbox, download queue and catalog"
```

---

### Task 5: Channel API for progress, all-items and series

**Files:**
- Create: `app/src/main/kotlin/org/grakovne/lissen/domain/UpdateMediaProgressRequest.kt`, `app/src/main/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/converter/MediaProgressResponseConverter.kt`
- Modify: `app/src/main/kotlin/org/grakovne/lissen/channel/common/MediaChannel.kt`, `channel/audiobookshelf/common/AudiobookshelfChannel.kt`, `channel/audiobookshelf/library/LibraryAudiobookshelfChannel.kt`, `channel/audiobookshelf/common/api/AudioBookshelfRepository.kt`, `channel/audiobookshelf/common/client/AudiobookshelfApiClient.kt`, `channel/audiobookshelf/library/model/LibraryItemsResponse.kt`
- Test: `app/src/test/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/api/AudioBookshelfRepositoryIntegrationTest.kt` (extend), `app/src/test/kotlin/org/grakovne/lissen/channel/audiobookshelf/library/LibraryAudiobookshelfChannelTest.kt` (extend + update paging tests)

**Interfaces:**
- Consumes: Task 3's `BookProgress`; existing `AudiobookshelfApiClient`.
- Produces:
  - `@Keep @JsonClass(generateAdapter = true) data class UpdateMediaProgressRequest(val libraryItemId: String? = null, val isFinished: Boolean, val currentTime: Double = 0.0)`
  - `MediaChannel.fetchMediaProgress(): OperationResult<List<BookProgress>>` (default `Error(InternalError)`)
  - `MediaChannel.updateMediaProgress(libraryItemId: String, request: UpdateMediaProgressRequest): OperationResult<Unit>` (abstract)
  - `MediaChannel.batchUpdateMediaProgress(requests: List<UpdateMediaProgressRequest>): OperationResult<Unit>` (abstract)
  - `MediaChannel.fetchAllLibraryItems(libraryId: String): OperationResult<PagedItems<Book>>`
  - `MediaChannel.fetchAllLibrarySeriesCollapsed(libraryId: String): OperationResult<PagedItems<LibraryEntry>>`
  - `AudioBookshelfRepository.updateMediaProgress(...)`, `batchUpdateMediaProgress(...)`
  - `AudiobookshelfApiClient.updateMediaProgress(...)` (`@PATCH("api/me/progress/{libraryItemId}")`), `batchUpdateMediaProgress(...)` (`@PATCH("api/me/progress/batch/update")`)
  - `LibraryMetadata` gains `narratorName: String? = null`, `genres: List<String>? = null`, `publishedYear: String? = null`, `publisher: String? = null`, `description: String? = null`; `Media` gains `duration: Double? = null`; `LibraryItem` gains `libraryId: String? = null`, `addedAt: Long? = null`, `updatedAt: Long? = null`, `ctimeMs: Long? = null`

- [ ] **Step 1: Write failing tests**

Add to `AudioBookshelfRepositoryIntegrationTest.kt`:

```kotlin
  @Test
  fun `updateMediaProgress sends a PATCH with the payload`() =
    runBlocking {
      server.enqueue(MockResponse.Builder().code(200).build())

      val result = repository.updateMediaProgress("book-1", UpdateMediaProgressRequest(isFinished = true))

      assertTrue(result is OperationResult.Success)
      val request = server.takeRequest()
      assertEquals("PATCH", request.method)
      assertEquals("/api/me/progress/book-1", request.url.encodedPath)
      assertTrue(request.body!!.utf8().contains("\"isFinished\":true"))
      assertFalse(request.body!!.utf8().contains("currentTime")) // ABS 2.37.1 MediaProgress.js:245 reverts isFinished if currentTime changes
    }

  @Test
  fun `batchUpdateMediaProgress PATCHes the batch endpoint`() =
    runBlocking {
      server.enqueue(MockResponse.Builder().code(200).build())

      val result =
        repository.batchUpdateMediaProgress(
          listOf(
            UpdateMediaProgressRequest(libraryItemId = "book-1", isFinished = true),
            UpdateMediaProgressRequest(libraryItemId = "book-2", currentTime = 0.0, progress = 0.0),
          ),
        )

      assertTrue(result is OperationResult.Success)
      val request = server.takeRequest()
      assertEquals("PATCH", request.method)
      assertEquals("/api/me/progress/batch/update", request.url.encodedPath)
      assertTrue(request.body!!.utf8().contains("book-2"))
    }
```

Add to `LibraryAudiobookshelfChannelTest.kt`:

```kotlin
  @Test
  fun `fetchMediaProgress maps book rows and skips podcast episodes`() =
    runBlocking {
      coEvery { repository.fetchUserInfoResponse() } returns
        OperationResult.Success(
          UserResponse(
            listOf(
              MediaProgressResponse("book-1", null, 10.0, false, 1000L, 0.5),
              MediaProgressResponse("pod-1", "ep-1", 20.0, false, 2000L, 0.3),
            ),
          ),
        )

      val result = channel.fetchMediaProgress() as OperationResult.Success

      assertEquals(listOf(BookProgress("book-1", 10.0, 0.5, false, 1000L)), result.data)
    }

  @Test
  fun `fetchAllLibraryItems requests every item in one page with no filter`() =
    runBlocking {
      coEvery { repository.fetchLibraryItems(LIBRARY, 0, 0, "title", "0", null, false) } returns page(listOf("b1", "b2"), total = 2)

      val result = channel.fetchAllLibraryItems(LIBRARY) as OperationResult.Success

      assertEquals(listOf("b1", "b2"), result.data.items.map { it.id })
    }

  @Test
  fun `fetchAllLibrarySeriesCollapsed requests collapsed series in one page`() =
    runBlocking {
      coEvery { repository.fetchLibraryItems(LIBRARY, 0, 0, "title", "0", null, true) } returns page(emptyList(), total = 0)

      channel.fetchAllLibrarySeriesCollapsed(LIBRARY)

      coVerify(exactly = 1) { repository.fetchLibraryItems(LIBRARY, 0, 0, "title", "0", null, true) }
    }
```

Update the three existing `fetchSeriesItems collects books across all pages...`, `fetchSeriesItems fetches a single page...`, `fetchSeriesItems stops when a page comes back empty...`, `fetchSeriesItems propagates an error...` tests to the single-request contract:

```kotlin
  @Test
  fun `fetchSeriesItems requests the whole series in one page`() =
    runBlocking {
      coEvery { repository.fetchSeriesItems(LIBRARY, SERIES, 0, 0) } returns page((1..45).map { "b$it" }, total = 45)

      val result = channel.fetchSeriesItems(LIBRARY, SERIES) as OperationResult.Success

      assertEquals((1..45).map { "b$it" }, result.data.map { it.id })
      coVerify(exactly = 1) { repository.fetchSeriesItems(LIBRARY, SERIES, 0, 0) }
    }

  @Test
  fun `fetchSeriesItems propagates an error`() =
    runBlocking {
      coEvery { repository.fetchSeriesItems(LIBRARY, SERIES, 0, 0) } returns OperationResult.Error(OperationError.NetworkError)

      val result = channel.fetchSeriesItems(LIBRARY, SERIES)

      assertEquals(OperationError.NetworkError, (result as OperationResult.Error).code)
    }
```

(Replace the old tests at `LibraryAudiobookshelfChannelTest.kt:64-117`.)

- [ ] **Step 2: Run tests and watch them fail**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.channel.audiobookshelf.library.LibraryAudiobookshelfChannelTest" --tests "org.grakovne.lissen.channel.audiobookshelf.common.api.AudioBookshelfRepositoryIntegrationTest" 2>&1 | tail -c 4000`
Expected: compilation failures for missing methods/models.

- [ ] **Step 3: Implement**

- `UpdateMediaProgressRequest.kt`: `@Keep @JsonClass(generateAdapter = true) data class UpdateMediaProgressRequest(val libraryItemId: String? = null, val isFinished: Boolean? = null, val currentTime: Double? = null, val progress: Double? = null)` (mark completed sends `isFinished = true` omitting `currentTime`; mark new prefers `DELETE /api/me/progress/{id}`, else `isFinished = false` on finished books or `currentTime = 0.0, progress = 0.0` on in-progress books). Make `MediaProgressResponse.id: String? = null` and `libraryItemId: String? = null` (ABS `MediaProgress.js:161`). Expect `200 text/plain "OK"` (`Response<ResponseBody>` or `Response<Unit>`).
- `UpdateMediaProgressRequest.toBatchItem()`? Not needed: batch caller sets `libraryItemId`.
- `MediaProgressResponseConverter.kt`: `fun apply(response: MediaProgressResponse): BookProgress` mapping `libraryItemId`, `currentTime`, `progress`, `isFinished`, `lastUpdate`.
- `MediaChannel.kt` + **`LissenMediaProvider.kt` (Wave 3.0 pass-throughs, NOT gated on `isForceCache()`)**: add `fetchMediaProgress()`, `updateMediaProgress()`, `batchUpdateMediaProgress()`, `deleteMediaProgress(progressId)` on `MediaChannel`, `AudiobookshelfChannel`, AND `LissenMediaProvider`. `fetchAllLibraryItems` and `fetchAllLibrarySeriesCollapsed` return raw **`OperationResult<PagedItems<LibraryItem>>`** (NOT converted `Book`/`LibraryEntry`, preserving `description`, `genres`, `duration`, `collapsedSeries.libraryItemIds`, timestamps). Also pass `progressResponseConverter = MediaProgressResponseConverter()` in `ContentCachingIntegrationTest.kt:174`.
- `AudiobookshelfApiClient.kt`: add the two `@PATCH` methods (`import retrofit2.http.PATCH`).
- `AudioBookshelfRepository.kt`: add `updateMediaProgress(libraryItemId, request)` and `batchUpdateMediaProgress(requests)` using `audioBookShelfApiService.makeRequest`.
- `AudiobookshelfChannel.kt`:
  - `fetchMediaProgress()`: `dataRepository.fetchUserInfoResponse().map { it.mediaProgress.orEmpty().filter { it.episodeId == null }.map(progressResponseConverter::apply) }` (inject `MediaProgressResponseConverter` into `AudiobookshelfChannel` constructor; update subclass constructor injection lists `LibraryAudiobookshelfChannel` and `PodcastAudiobookshelfChannel` and their tests).
  - `updateMediaProgress`/`batchUpdateMediaProgress`: call repository and map to `OperationResult<Unit>`.
- `LibraryAudiobookshelfChannel.kt`: replace `fetchAllSeriesItems` paging loop with one call `dataRepository.fetchSeriesItems(libraryId, seriesId, pageSize = 0, pageNumber = 0)`; add `fetchAllLibraryItems` (`fetchLibraryItems(libraryId, pageSize = 0, pageNumber = 0, sort = "title", direction = "0", filter = null, collapseSeries = false)` → `libraryPageResponseConverter.apply`) and `fetchAllLibrarySeriesCollapsed` (same with `collapseSeries = true` → `applyEntries`).
- `LibraryItemsResponse.kt`: add the new nullable model fields with defaults.

- [ ] **Step 4: Run tests and watch them pass**

Run the same command as Step 2; Expected: `BUILD SUCCESSFUL`. Also run `LibraryAudiobookshelfChannelTest` full class.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/domain/UpdateMediaProgressRequest.kt app/src/main/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/converter/MediaProgressResponseConverter.kt app/src/main/kotlin/org/grakovne/lissen/channel/common/MediaChannel.kt app/src/main/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/AudiobookshelfChannel.kt app/src/main/kotlin/org/grakovne/lissen/channel/audiobookshelf/library/LibraryAudiobookshelfChannel.kt app/src/main/kotlin/org/grakovne/lissen/channel/audiobookshelf/podcast/PodcastAudiobookshelfChannel.kt app/src/main/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/api/AudioBookshelfRepository.kt app/src/main/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/client/AudiobookshelfApiClient.kt app/src/main/kotlin/org/grakovne/lissen/channel/audiobookshelf/library/model/LibraryItemsResponse.kt app/src/test/kotlin/org/grakovne/lissen/channel/audiobookshelf/library/LibraryAudiobookshelfChannelTest.kt app/src/test/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/api/AudioBookshelfRepositoryIntegrationTest.kt
git commit -m "feat(api): support progress updates, full catalog and series fetches"
```

---

### Task 6: Mock ABS server parity for series, catalog and progress

**Files:**
- Modify: `scripts/mock_abs_server.py`
- Test: `scripts/mock_abs_server.py --selftest` (extend selftest), `docs/e2e-test-plan.md` (later in Task 35). **Rebase after PR #45** to preserve `secrets` tokens, atomic `--port-file`, and 6-chapter `book-1`.

**Interfaces:**
- Produces mock endpoints:
  - `GET /api/libraries/{id}/items` supports `limit=0` (all), `filter=series.<base64(seriesId)>`, `collapseseries=1` (collapsed series + standalone books), full minified item metadata fields.
  - `GET /api/libraries/{id}/personalized` continue-listening metadata includes `seriesName`; adds a `LabelContinueSeries` shelf for a second series.
  - `PATCH /api/me/progress/batch/update` and `PATCH /api/me/progress/{id}` (un-finish resets `currentTime = 0`).
  - Optional download throttling/failure hooks for E2E.

- [ ] **Step 1: Change mock fixtures and selftest first**

In `scripts/mock_abs_server.py`:
- Add `import base64` at the top of the script (used for decoding `filter=series.<base64>` and in the selftest).
- Change `BOOKS[3]` ("Zzz Pathological Chapters") to a second series: `"seriesId": "series-2", "seriesName": "Midnight Tales II", "seriesSeq": "1"` (do not change its id/title/chapters).
- In `run_selftest()` add assertions:

```python
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&sort=title&desc=0&minified=1&collapseseries=0",
        )
        all_items = json.loads(raw)["results"]
        assert st == 200 and len(all_items) == 4
        assert all(item.get("libraryId") == LIBRARY_ID for item in all_items)
        assert all("duration" in item["media"] for item in all_items)

        series_filter = "series." + base64.b64encode(b"series-1").decode()
        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&sort=sequence&desc=0&minified=1&collapseseries=0&filter={series_filter}",
        )
        series_items = json.loads(raw)["results"]
        assert st == 200 and [item["id"] for item in series_items] == ["book-1", "book-2", "book-4"]

        st, raw, _ = req(
            "GET",
            f"/api/libraries/{LIBRARY_ID}/items?limit=0&page=0&sort=title&desc=0&minified=1&collapseseries=1",
        )
        collapsed = json.loads(raw)["results"]
        assert st == 200 and len(collapsed) == 2
        assert all("collapsedSeries" in item for item in collapsed)

        st, raw, _ = req("GET", f"/api/libraries/{LIBRARY_ID}/personalized")
        shelves = {s["id"]: s for s in json.loads(raw)}
        assert shelves["continue-listening"]["entities"][0]["media"]["metadata"]["seriesName"].startswith("Midnight Tales")
        assert shelves["continue-series"]["entities"][0]["media"]["metadata"]["series"] == {"id": "series-2", "name": "Midnight Tales II", "sequence": "1"}

        st, raw, _ = req("PATCH", "/api/me/progress/batch/update", [{"libraryItemId": "book-2", "isFinished": True, "currentTime": 0.0}])
        assert st == 200
        st, raw, _ = req("GET", "/api/me/progress/book-2")
        assert st == 200 and json.loads(raw)["isFinished"] is True
        st, raw, _ = req("PATCH", "/api/me/progress/book-2", {"isFinished": False})
        assert st == 200 and json.loads(raw)["currentTime"] == 0.0 and json.loads(raw)["isFinished"] is False
```

- [ ] **Step 2: Run selftest and watch it fail**

Run: `python3 scripts/mock_abs_server.py --selftest 2>&1 | tail -c 4000`
Expected: assertion failure (items length/limit=0/series filter/continue-series).

- [ ] **Step 3: Implement mock changes**

- Update `book_to_library_item(b)` to output `libraryId`, `addedAt`, `updatedAt`, `media.duration`, `mediaSize`, and `metadata` fields from the book fixture (`title`, `subtitle`, `seriesName` formatted `f"{seriesName} #{seriesSeq}"` when seriesName non-empty else `""`, `authorName`, `authorNameLF`, `narratorName`, `genres`, `publishedYear`, `publishedDate`, `publisher`, `description`, `isbn`, `asin`, `language`, `explicit`, `abridged`). Add fixture fields `genres`, `publisher`, `description`, `publishedYear`, `duration` with defaults.
- `/api/libraries/{id}/items`: implement `limit=0` as all results, `filter=series.<b64>` decode and filter by `seriesId`, sort by numeric `seriesSeq` when `sort == "sequence"`, and `collapseseries=1` returning one entry per series with `collapsedSeries = {id, name, nameIgnorePrefix, sequence, numBooks, libraryItemIds}` plus standalone books unchanged.
- `/personalized`: `continue-listening` entity metadata gets `seriesName` from `book_to_library_item`; append a `LabelContinueSeries` shelf containing `BOOKS[3]` (series-2) with `metadata.series = {"id": "series-2", "name": "Midnight Tales II", "sequence": "1"}` and `metadata.seriesName = ""`.
- `PATCH /api/me/progress/{id}`: when `isFinished` is false and the previous entry was finished (or `currentTime` is not sent), set `currentTime = 0.0` and `progress = 0.0` like ABS; keep `lastUpdate` bumped.
- Add `PATCH /api/me/progress/batch/update` handler iterating the array through `state.update_progress`.
- Download hooks: **per-test `/__download_config` endpoint** (reset in `/__reset` — replaces global `MOCK_ABS_DOWNLOAD_CHUNK_DELAY_MS`, which would add ~11 s to unrelated tests); return `200 text/plain "OK"` on progress PATCHes (`400` on empty batch), replicate ABS 2.37.1 `MediaProgress.js:190-248`, add `DELETE /api/me/progress/{id}`, emit weak `ETag: W/"..."` + `If-None-Match` → `304`, add `COVERS["book-4"]`, `LabelRecentSeries`/`LabelNewestAuthors` (media-less), standalone book, comma-series (`Fred, the Vampire Accountant`), 2-series (`Night Fall`), and multi-file book; prime `book-2` with `currentTime = 50.0` before asserting `isFinished: false` reset in selftest. Original chunk hook note: `_serve_audio_with_range`.

- [ ] **Step 4: Run selftest and watch it pass**

Run: `python3 scripts/mock_abs_server.py --selftest 2>&1 | tail -c 4000`
Expected: `mock_abs_server selftest PASS`.

- [ ] **Step 5: Commit**

```bash
git add scripts/mock_abs_server.py
git commit -m "test(mock-abs): serve series metadata, filtered items and progress updates"
```

---

### Task 7: Download queue domain and repository

**Files:**
- Create: `app/src/main/kotlin/org/grakovne/lissen/domain/DownloadQueue.kt`, `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/api/DownloadQueueRepository.kt`
- Modify: `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/entity/DownloadQueueEntity.kt` (add `toDomain()`/`toEntity()` helpers or keep mapping in the repository)
- Test: `app/src/test/kotlin/org/grakovne/lissen/content/cache/persistent/api/DownloadQueueRepositoryTest.kt` (new)

**Interfaces:**
- Consumes: `DownloadQueueDao` (Task 4), `ContentCachingTask`, `DownloadOption.makeId()` / `String.makeDownloadOption()`.
- Produces:
  - `@Keep enum class DownloadQueueState { QUEUED, ACTIVE, PAUSED, ERROR }`
  - `@Keep data class DownloadQueueItem(itemId, title, seriesId, seriesTitle, option: DownloadOption, currentPosition, libraryId, libraryType, state: DownloadQueueState, sequential, bytesDone, bytesTotal, attempts, lastError, enqueuedAt, updatedAt)` with `val progress: Double` and `fun toTask(): ContentCachingTask`
  - `@Singleton class DownloadQueueRepository @Inject constructor(private val dao: DownloadQueueDao)` with:
    - `fun observeAll(): Flow<List<DownloadQueueItem>>`, `fun observeById(itemId: String): Flow<DownloadQueueItem?>`
    - `suspend fun fetchAll(): List<DownloadQueueItem>`, `fetchById(itemId)`, `fetchBySeries(seriesId)`
    - `suspend fun enqueueBook(itemId, title, option: DownloadOption = AllItemsDownloadOption, currentPosition: Double = 0.0, libraryId: String?, libraryType: LibraryType?, seriesId: String? = null, seriesTitle: String? = null, sequential: Boolean = false): DownloadQueueItem`
    - `suspend fun enqueueSeries(seriesId, seriesTitle, libraryId, libraryType, books: List<Pair<String, String>>): List<DownloadQueueItem>`
    - `suspend fun updateState(itemId, state: DownloadQueueState, bytesDone: Long = 0, bytesTotal: Long = 0, attempts: Int = 0, lastError: String? = null)`
    - `suspend fun pause(itemId)`, `pauseSeries(seriesId)`, `pauseAll()`, `resume(itemId)`, `resumeSeries(seriesId)`, `resumeAll()`, `stop(itemId)`, `stopSeries(seriesId)`, `retry(itemId)`, `complete(itemId)`, `clearAll()`
    - `suspend fun recoverOnStart(): List<DownloadQueueItem>`

- [ ] **Step 1: Write the failing test**

Create `DownloadQueueRepositoryTest.kt`:

```kotlin
package org.grakovne.lissen.content.cache.persistent.api

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.grakovne.lissen.content.cache.persistent.entity.DownloadQueueEntity
import org.grakovne.lissen.domain.DownloadQueueState
import org.grakovne.lissen.domain.LibraryType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DownloadQueueRepositoryTest {
  private val dao = mockk<DownloadQueueDao>(relaxed = true)
  private val repository = DownloadQueueRepository(dao)

  private fun entity(
    id: String,
    state: DownloadQueueState,
    seriesId: String? = null,
  ) = DownloadQueueEntity(
    itemId = id,
    title = "Title $id",
    seriesId = seriesId,
    seriesTitle = null,
    optionId = "all_items",
    currentPosition = 0.0,
    libraryId = "lib-1",
    libraryType = "LIBRARY",
    state = state.name,
    sequential = seriesId != null,
    bytesDone = 0,
    bytesTotal = 0,
    attempts = 0,
    lastError = null,
    enqueuedAt = 1,
    updatedAt = 1,
  )

  @Test
  fun `enqueueBook persists a queued row`() =
    runBlocking {
      val item = repository.enqueueBook("b1", "Dune", libraryId = "lib-1", libraryType = LibraryType.LIBRARY)

      assertEquals("b1", item.itemId)
      assertEquals(DownloadQueueState.QUEUED, item.state)
      coVerify { dao.upsert(match { it.itemId == "b1" && it.optionId == "all_items" && it.sequential == false }) }
    }

  @Test
  fun `enqueueSeries marks every book queued and sequential`() =
    runBlocking {
      repository.enqueueSeries("s1", "Dune", "lib-1", LibraryType.LIBRARY, listOf("b1" to "Dune", "b2" to "Dune Messiah"))

      coVerify(exactly = 2) { dao.upsert(match { it.seriesId == "s1" && it.sequential && it.state == "QUEUED" }) }
    }

  @Test
  fun `pauseSeries pauses only active or queued rows of that series`() =
    runBlocking {
      coEvery { dao.fetchBySeries("s1") } returns
        listOf(
          entity("b1", DownloadQueueState.ACTIVE, "s1"),
          entity("b2", DownloadQueueState.QUEUED, "s1"),
          entity("b3", DownloadQueueState.PAUSED, "s1"),
        )

      repository.pauseSeries("s1")

      coVerify { dao.updateState("b1", "PAUSED", any(), any(), any(), any(), any()) }
      coVerify { dao.updateState("b2", "PAUSED", any(), any(), any(), any(), any()) }
      coVerify(exactly = 0) { dao.updateState("b3", any(), any(), any(), any(), any(), any()) }
    }

  @Test
  fun `stopSeries deletes every row of the series`() =
    runBlocking {
      repository.stopSeries("s1")

      coVerify { dao.deleteBySeries("s1") }
    }

  @Test
  fun `recoverOnStart requeues active rows and keeps paused rows`() =
    runBlocking {
      coEvery { dao.fetchAll() } returns
        listOf(
          entity("b1", DownloadQueueState.ACTIVE),
          entity("b2", DownloadQueueState.PAUSED),
          entity("b3", DownloadQueueState.QUEUED),
        )

      val recovered = repository.recoverOnStart()

      coVerify { dao.updateState("b1", "QUEUED", any(), any(), any(), any(), any()) }
      coVerify(exactly = 0) { dao.updateState("b2", "QUEUED", any(), any(), any(), any(), any()) }
      assertEquals(setOf("b1", "b3"), recovered.map { it.itemId }.toSet())
    }

  @Test
  fun `progress is the bytes fraction clamped to zero and one`() {
    assertEquals(0.0, entity("b1", DownloadQueueState.ACTIVE).toDomain().progress)
    assertEquals(0.25, entity("b1", DownloadQueueState.ACTIVE).copy(bytesDone = 50, bytesTotal = 200).toDomain().progress)
    assertEquals(1.0, entity("b1", DownloadQueueState.ACTIVE).copy(bytesDone = 300, bytesTotal = 200).toDomain().progress)
  }
}
```

`DownloadQueueEntity.toDomain()` is an `internal fun` in `DownloadQueueEntity.kt` (same package
`org.grakovne.lissen.content.cache.persistent.entity`; import it in the test).

- [ ] **Step 2: Run test and watch it fail**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.content.cache.persistent.api.DownloadQueueRepositoryTest" 2>&1 | tail -c 4000`
Expected: compilation failure for missing `DownloadQueueRepository`/`DownloadQueueState`/`DownloadQueueItem`.

- [ ] **Step 3: Implement**

- `domain/DownloadQueue.kt`: `DownloadQueueState`, `DownloadQueueItem` with `progress` = `when { bytesTotal <= 0L -> 0.0; else -> (bytesDone.toDouble() / bytesTotal).coerceIn(0.0, 1.0) }`, `toTask()` mapping `option`, `currentPosition`, `libraryType`, `sequential`, `seriesId`.
- `DownloadQueueRepository`:
  - mapping helpers: `DownloadQueueEntity.toDomain()` (parse `optionId` with `makeDownloadOption() ?: AllItemsDownloadOption`, `state` with `runCatching { DownloadQueueState.valueOf(state) }.getOrDefault(DownloadQueueState.QUEUED)`, `libraryType` with `runCatching { LibraryType.valueOf(it) }.getOrNull()`) and `DownloadQueueItem.toEntity()`.
  - `enqueueBook`: upsert `QUEUED` with `attempts = 0`, `lastError = null`, timestamps `System.currentTimeMillis()`; emit nothing else.
  - `enqueueSeries`: upsert one row per pair with `sequential = true`, `seriesId`, `seriesTitle`; return domain items.
  - `pause*`: only rows whose state is `ACTIVE` or `QUEUED`; `resume*`: rows `PAUSED`; `stop*`: delete rows (`delete`/`deleteBySeries`); `retry`: set `QUEUED`, `attempts = 0`, `lastError = null`; `complete`: delete row; `clearAll`: `dao.deleteAll()`.
  - `updateState(itemId, state, bytesDone = 0, bytesTotal = 0, attempts = 0, lastError = null, updatedAt = System.currentTimeMillis())`; add missing `DownloadQueueDao` and `toDomain()` imports in `DownloadQueueRepositoryTest`; include `DownloadQueueEntity.kt` in `git add`. `recoverOnStart` is invoked by `DownloadQueueRecoveryComponent` (Wave 3B, `ProcessLifecycleOwner ON_START` + `networkAvailable` + `authenticated`).
  - `observeAll`/`observeById` map Room flows.

- [ ] **Step 4: Run test and watch it pass**

Run the same command as Step 2; Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/domain/DownloadQueue.kt app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/api/DownloadQueueRepository.kt app/src/test/kotlin/org/grakovne/lissen/content/cache/persistent/api/DownloadQueueRepositoryTest.kt
git commit -m "feat(downloads): persist the download queue in Room"
```

---

### Task 8: Progress-change notifier, progress state and bulk cache helpers

**Files:**
- Create: `app/src/main/kotlin/org/grakovne/lissen/content/outbox/ProgressChangeNotifier.kt` (`@Inject constructor()`), extend `app/src/main/kotlin/org/grakovne/lissen/domain/BookProgress.kt` with `BookProgressState` (add real zero-duration `BookProgress(duration=0.0, currentTime=145.2, progress=0.0035)` provenance test; add `CachedBookDao.isInCatalog(bookId)` and declare `CachedBookRepository.fetchDownloadedSeriesProgress(libraryId)`)
- Modify: `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/dao/CachedBookDao.kt` (add `fetchBookIds`), `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/api/CachedBookRepository.kt` (add bulk helpers), `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/LocalCacheRepository.kt` (expose them)
- Test: `app/src/test/kotlin/org/grakovne/lissen/domain/BookProgressStateTest.kt` (new), `app/src/test/kotlin/org/grakovne/lissen/content/outbox/ProgressChangeNotifierTest.kt` (new), `app/src/test/kotlin/org/grakovne/lissen/content/cache/persistent/api/CachedBookRepositoryTest.kt` (extend)

**Interfaces:**
- Produces:
  - `@Singleton class ProgressChangeNotifier { val changes: SharedFlow<Set<String>>; fun notify(changed: Set<String>); fun clear() }`
  - `sealed interface BookProgressState { data object NotStarted; data class InProgress(val percentage: Int); data object Finished }`
  - `fun bookProgressState(progress: BookProgress?, duration: Double): BookProgressState`
  - `fun CachedBookRepository.fetchDownloadedIds(ids: List<String>): Set<String>`
  - `fun CachedBookRepository.fetchBookProgressMap(ids: List<String>): Map<String, BookProgress>`
  - `fun CachedBookRepository.applyMediaProgress(bookIds: List<String>, currentTime: Double, isFinished: Boolean, lastUpdate: Long)` and `LocalCacheRepository.applyMediaProgress(...)` — bulk upsert through `CachedBookDao.upsertMediaProgress(progress: List<MediaProgressEntity>)`
  - `CachedBookDao.upsertMediaProgress(progress: List<MediaProgressEntity>)`, `CachedBookDao.observeMediaProgress(bookId: String): Flow<MediaProgressEntity?>`

- [ ] **Step 1: Write failing tests**

`BookProgressStateTest.kt`:

```kotlin
package org.grakovne.lissen.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class BookProgressStateTest {
  @Test
  fun `null progress is not started`() {
    assertEquals(BookProgressState.NotStarted, bookProgressState(null, 100.0))
  }

  @Test
  fun `finished wins over current time`() {
    assertEquals(BookProgressState.Finished, bookProgressState(BookProgress("b1", 50.0, 0.5, true, 1L), 100.0))
  }

  @Test
  fun `zero current time is not started`() {
    assertEquals(BookProgressState.NotStarted, bookProgressState(BookProgress("b1", 0.0, 0.0, false, 1L), 100.0))
  }

  @Test
  fun `uses the server progress fraction`() {
    assertEquals(BookProgressState.InProgress(42), bookProgressState(BookProgress("b1", 10.0, 0.42, false, 1L), 100.0))
  }

  @Test
  fun `falls back to current time over duration`() {
    assertEquals(BookProgressState.InProgress(25), bookProgressState(BookProgress("b1", 25.0, 0.0, false, 1L), 100.0))
  }

  @Test
  fun `zero duration and non-finite values never throw`() {
    assertEquals(BookProgressState.InProgress(0), bookProgressState(BookProgress("b1", 25.0, Double.NaN, false, 1L), 0.0))
  }
}
```

`ProgressChangeNotifierTest.kt`:

```kotlin
package org.grakovne.lissen.content.outbox

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProgressChangeNotifierTest {
  @Test
  fun `delivers the changed book ids to collectors`() =
    runTest {
      val notifier = ProgressChangeNotifier()
      val received = mutableListOf<Set<String>>()
      val job = launch(UnconfinedTestDispatcher(testScheduler)) { notifier.changes.collect { received += it } }

      notifier.notify(setOf("b1", "b2"))

      assertEquals(listOf(setOf("b1", "b2")), received)
      job.cancel()
    }
}
```

Extend `CachedBookRepositoryTest.kt`:

```kotlin
  @Test
  fun `fetchDownloadedIds chunks the request and returns the ids found`() =
    runBlocking {
      coEvery { bookDao.fetchBookIds(any()) } returns listOf("b1")
      assertEquals(setOf("b1"), repository.fetchDownloadedIds(listOf("b1")))
      coVerify { bookDao.fetchBookIds(listOf("b1")) }
    }

  @Test
  fun `fetchBookProgressMap maps local media progress to BookProgress`() =
    runBlocking {
      coEvery { bookDao.fetchMediaProgress(listOf("b1")) } returns
        listOf(MediaProgressEntity("b1", 30.0, false, 500L))

      assertEquals(
        mapOf("b1" to BookProgress("b1", 30.0, 0.0, false, 500L)),
        repository.fetchBookProgressMap(listOf("b1")),
      )
    }
```

- [ ] **Step 2: Run tests and watch them fail**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.domain.BookProgressStateTest" --tests "org.grakovne.lissen.content.outbox.ProgressChangeNotifierTest" --tests "org.grakovne.lissen.content.cache.persistent.api.CachedBookRepositoryTest" 2>&1 | tail -c 4000`
Expected: compilation failure for missing classes/methods.

- [ ] **Step 3: Implement**

- `ProgressChangeNotifier`: `MutableSharedFlow<Set<String>>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)`, `changes = _changes.asSharedFlow()`, `notify(changed)` uses `tryEmit(changed)`.
- `BookProgressState.kt`:
  ```kotlin
  fun bookProgressState(
    progress: BookProgress?,
    duration: Double,
  ): BookProgressState {
    if (progress == null || progress.isFinished.not() && progress.currentTime <= 0.0) return BookProgressState.NotStarted
    if (progress.isFinished) return BookProgressState.Finished
    val fraction =
      progress.progress.takeIf { it.isFinite() && it in 0.0..1.0 && it > 0.0 }
        ?: if (progress.currentTime.isFinite() && duration.isFinite() && duration > 0.0) (progress.currentTime / duration).coerceIn(0.0, 1.0) else 0.0
    return BookProgressState.InProgress((fraction * 100.0).coerceIn(0.0, 100.0).toInt())
  }
  ```
  Note: `BookProgressStateTest` expects `42` for 0.42; use `toInt()` after clamping (0.42*100=42.0) or `roundToInt()`; specify `roundToInt()` after clamping: `(fraction * 100.0).coerceIn(0.0, 100.0).roundToInt()`.
- `CachedBookDao`: add `@Query("SELECT id FROM detailed_books WHERE id IN (:ids)") suspend fun fetchBookIds(ids: List<String>): List<String>` and `@Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun upsertMediaProgress(progress: List<MediaProgressEntity>)` (Room treats this as an overload of the existing single-row `upsertMediaProgress(MediaProgressEntity)`).
- `CachedBookRepository`: add `fetchDownloadedIds` (chunked by `SQLITE_VARIABLES_LIMIT = 999`), `fetchBookProgressMap` (chunked `bookDao.fetchMediaProgress(chunk)` → `BookProgress(bookId, currentTime, 0.0, isFinished, lastUpdate)`) and `applyMediaProgress(bookIds, currentTime, isFinished, lastUpdate)` (maps to `MediaProgressEntity` and calls `bookDao.upsertMediaProgress(entities)` once, chunked at 500).
- `LocalCacheRepository`: delegate `fetchDownloadedIds(ids)`, `fetchBookProgressMap(ids)` and `applyMediaProgress(...)`.

- [ ] **Step 4: Run tests and watch them pass**

Run the same command as Step 2; Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/content/outbox/ProgressChangeNotifier.kt app/src/main/kotlin/org/grakovne/lissen/domain/BookProgressState.kt app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/dao/CachedBookDao.kt app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/api/CachedBookRepository.kt app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/LocalCacheRepository.kt app/src/test/kotlin/org/grakovne/lissen/domain/BookProgressStateTest.kt app/src/test/kotlin/org/grakovne/lissen/content/outbox/ProgressChangeNotifierTest.kt app/src/test/kotlin/org/grakovne/lissen/content/cache/persistent/api/CachedBookRepositoryTest.kt
git commit -m "feat(series): add progress state helpers and change notifier"
```

---

### Task 9: Catalog repository and entity converter

**Files:**
- Create: `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/CatalogBookEntityConverter.kt`, `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/api/CatalogRepository.kt`, `app/src/main/kotlin/org/grakovne/lissen/domain/CatalogSeries.kt`
- Modify: `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/dao/CatalogDao.kt` (add raw-query methods needed by paging), `LocalCacheModule.kt` (provide `CatalogRepository` if not auto)
- Test: `app/src/test/kotlin/org/grakovne/lissen/content/cache/persistent/CatalogBookEntityConverterTest.kt` (new), `app/src/androidTest/kotlin/org/grakovne/lissen/content/cache/persistent/api/CatalogRepositoryTest.kt` (new)

**Interfaces:**
- Consumes: `LibraryItem`, `LibraryMetadata`, `Media` (Task 5), `LibraryEntry`, `Book`, `LibraryGrouping`, `LibraryOrderingConfiguration`, `PagedItems`, `CatalogDao` (Task 4).
- Produces:
  - `@Keep data class CatalogSeries(val id: String, val name: String, val author: String?, val bookCount: Int, val coverItemIds: List<String>, val description: String?)`
  - `CatalogBookEntityConverter`:
    - `fun fromLibraryItem(item: LibraryItem, seriesId: String?, now: Long): CatalogBookEntity?`
    - `fun fromDetailedItem(item: DetailedItem, seriesId: String?, now: Long): CatalogBookEntity`
    - `fun fromCollapsedSeries(item: LibraryItem, now: Long): CatalogSeriesEntity?`
    - `fun toBook(entity: CatalogBookEntity): Book`
    - `fun toSeries(entity: CatalogSeriesEntity): CatalogSeries`
  - `@Singleton class CatalogRepository @Inject constructor(private val dao: CatalogDao, private val converter: CatalogBookEntityConverter)`:
    - `suspend fun replaceCatalog(libraryId: String, items: List<LibraryItem>, collapsedSeriesItems: List<LibraryItem>, now: Long)`
    - `suspend fun upsertBooks(books: List<Book>, libraryId: String, now: Long)`
    - `suspend fun upsertLibraryEntries(entries: List<LibraryEntry>, libraryId: String, now: Long)`
    - `suspend fun fetchSeriesBooks(seriesId: String): List<Book>`
    - `suspend fun fetchSeries(seriesId: String): CatalogSeries?`
    - `suspend fun fetchDurations(bookIds: List<String>): Map<String, Double>`
    - `suspend fun fetchLibraryPage(libraryId: String, grouping: LibraryGrouping, ordering: LibraryOrderingConfiguration, hideCompleted: Boolean, page: Int, pageSize: Int): PagedItems<LibraryEntry>`
    - `suspend fun searchBooks(libraryId: String, query: String, limit: Int): List<Book>`
    - `suspend fun fetchSeriesInProgress(libraryId: String, limit: Int = 10): List<SeriesInProgress>`
    - `suspend fun findSeriesIdByName(libraryId: String, name: String): String?`
    - `suspend fun lastSyncedAt(libraryId: String): Long?`, `suspend fun markSynced(libraryId: String, now: Long)`, `suspend fun clearAll()`

- [ ] **Step 1: Write failing converter test**

```kotlin
package org.grakovne.lissen.content.cache.persistent

import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryItem
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryMetadata
import org.grakovne.lissen.channel.audiobookshelf.library.model.Media
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class CatalogBookEntityConverterTest {
  private val converter = CatalogBookEntityConverter()

  private fun item(
    id: String = "b1",
    title: String? = "Dune",
    seriesName: String? = "Dune #01",
    collapsed: org.grakovne.lissen.channel.audiobookshelf.library.model.CollapsedSeries? = null,
  ) = LibraryItem(
    id = id,
    media = Media(numChapters = 3, metadata = LibraryMetadata(title = title, subtitle = null, seriesName = seriesName, authorName = "Frank Herbert"), duration = 600.0),
    collapsedSeries = collapsed,
    libraryId = "lib-1",
    addedAt = 100L,
    updatedAt = 200L,
  )

  @Test
  fun `maps a list item`() {
    val entity = converter.fromLibraryItem(item(), seriesId = "ser-1", now = 999L)!!
    assertEquals("b1", entity.id)
    assertEquals("Dune", entity.title)
    assertEquals("Frank Herbert", entity.author)
    assertEquals(600.0, entity.duration)
    assertEquals("lib-1", entity.libraryId)
    assertEquals("ser-1", entity.seriesId)
    assertEquals("Dune #01", entity.seriesNames)
    assertEquals(100L, entity.addedAt)
    assertEquals(200L, entity.updatedAt)
  }

  @Test
  fun `skips items without a title`() {
    assertNull(converter.fromLibraryItem(item(title = null), seriesId = null, now = 1L))
    assertNull(converter.fromLibraryItem(item(title = " "), seriesId = null, now = 1L))
  }

  @Test
  fun `maps a collapsed series with its cover item ids and description`() {
    val collapsed = org.grakovne.lissen.channel.audiobookshelf.library.model.CollapsedSeries(
      id = "ser-1",
      name = "Dune",
      numBooks = 2,
      libraryItemIds = listOf("b1", "b2"),
    )
    val source = item(collapsed = collapsed).copy(media = item().media.copy(metadata = item().media.metadata.copy(description = "Arrakis")))

    val series = converter.fromCollapsedSeries(source, now = 1L)!!

    assertEquals("ser-1", series.id)
    assertEquals("Dune", series.name)
    assertEquals(2, series.bookCount)
    assertEquals("[\"b1\",\"b2\"]", series.coverItemIds)
    assertEquals("Arrakis", series.description)
  }

  @Test
  fun `maps an entity back to a Book`() {
    val entity = converter.fromLibraryItem(item(), seriesId = "ser-1", now = 1L)!!
    val book = converter.toBook(entity)
    assertEquals("b1", book.id)
    assertEquals("Dune", book.title)
    assertEquals("Frank Herbert", book.author)
    assertEquals("Dune #01", book.series)
  }
}
```

- [ ] **Step 2: Write failing instrumented repository test**

```kotlin
package org.grakovne.lissen.content.cache.persistent.api

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.grakovne.lissen.channel.audiobookshelf.library.model.CollapsedSeries
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryItem
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibraryMetadata
import org.grakovne.lissen.channel.audiobookshelf.library.model.Media
import org.grakovne.lissen.common.LibraryGrouping
import org.grakovne.lissen.common.LibraryOrderingConfiguration
import org.grakovne.lissen.content.cache.persistent.CatalogBookEntityConverter
import org.grakovne.lissen.content.cache.persistent.LocalCacheStorage
import org.grakovne.lissen.domain.LibraryEntry
import org.grakovne.lissen.domain.LibraryType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CatalogRepositoryTest {
  private lateinit var database: LocalCacheStorage
  private lateinit var repository: CatalogRepository

  @Before
  fun setUp() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    database = Room.inMemoryDatabaseBuilder(context, LocalCacheStorage::class.java).allowMainThreadQueries().build()
    repository = CatalogRepository(database.catalogDao(), CatalogBookEntityConverter())
  }

  @After
  fun tearDown() = database.close()

  private fun item(id: String, title: String, seriesName: String? = null) =
    LibraryItem(
      id = id,
      libraryId = "lib-1",
      media = Media(numChapters = 1, metadata = LibraryMetadata(title = title, subtitle = null, seriesName = seriesName, authorName = "Author"), duration = 100.0),
    )

  @Test
  fun replaceCatalogStoresSeriesAndResolvesBookSeriesId() = runBlocking {
    val collapsed = item("b1", "Dune").copy(collapsedSeries = CollapsedSeries("ser-1", "Dune", 2, listOf("b1", "b2")))

    repository.replaceCatalog("lib-1", listOf(item("b1", "Dune", "Dune #1"), item("b2", "Dune Messiah", "Dune #2"), item("b3", "Standalone")), listOf(collapsed), now = 1L)

    val books = repository.fetchSeriesBooks("ser-1")
    assertEquals(setOf("b1", "b2"), books.map { it.id }.toSet())
    assertEquals(2, repository.fetchSeries("ser-1")?.bookCount)
  }

  @Test
  fun seriesGroupingIncludesStandaloneBooks() = runBlocking {
    val collapsed = item("b1", "Dune").copy(collapsedSeries = CollapsedSeries("ser-1", "Dune", 1, listOf("b1")))
    repository.replaceCatalog("lib-1", listOf(item("b1", "Dune", "Dune #1"), item("b9", "Standalone")), listOf(collapsed), now = 1L)

    val page = repository.fetchLibraryPage("lib-1", LibraryGrouping.SERIES, LibraryOrderingConfiguration.default, hideCompleted = false, page = 0, pageSize = 20)

    assertEquals(2, page.items.size)
    assertEquals(1, page.items.count { it is LibraryEntry.SeriesEntry })
    assertEquals(1, page.items.count { it is LibraryEntry.BookEntry })
  }
}
```

- [ ] **Step 3: Run tests and watch them fail**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.content.cache.persistent.CatalogBookEntityConverterTest" 2>&1 | tail -c 4000`
Expected: compilation failure for missing `CatalogBookEntityConverter`.

- [ ] **Step 4: Implement**

- `CatalogBookEntityConverter`:
  - `fromLibraryItem`: return null when `metadata?.title.isNullOrBlank()`. `seriesId` param; `seriesJson` = Moshi JSON of `parseSeriesLabels(metadata.seriesName)` mapped to `BookSeriesDto(title = name, sequence = sequence, id = null)`; `seriesNames = metadata.seriesName`; `genresJson` = `moshi.adapter<List<String>>(Types.newParameterizedType(List::class.java, String::class.java)).toJson(metadata.genres.orEmpty())`; `duration = media.duration ?: 0.0`; `addedAt`, `updatedAt = updatedAt ?: ctimeMs ?: 0L`.
  - `fromDetailedItem`: map `DetailedItem.series` (`id`, `name`, `serialNumber`) into `BookSeriesDto`; `genresJson`; `duration = chapters.sumOf { it.duration }.takeIf { it > 0 } ?: files.sumOf { it.duration }`; `seriesId` param or first series id.
  - `fromCollapsedSeries`: null if `collapsedSeries == null`; `coverItemIds = moshi JSON of libraryItemIds.orEmpty()`; `description = item.media.metadata.description`; `author = item.media.metadata.authorName`; `bookCount = collapsedSeries.numBooks ?: 0`; `addedAt/updatedAt` from item.
  - `toBook`: `Book(id, subtitle, series = seriesNames, title, author)`.
  - `toSeries`: decode `coverItemIds`.
- `CatalogDao`: add raw-query hooks used by `CatalogRepository` (plus `upsertBooks` 4-arg, `upsertDetailedItem`, `markSynced`, `upsertBookSeries`, `fetchBooksBySeries` joining `catalog_book_series`, non-recursive `SERIES` branch querying `seriesId IS NULL` directly, and `CatalogProgressRow` projecting `title, subtitle, author, duration, seriesNames`; sort `fetchSeriesBooks` by the join row's `sequence` so `Night Fall` stays `#12` in `Secret Histories (Eddie Drood)` and `#13` in `Nightside`; add `LocalCacheModule.kt` to `git add` and pass `UI_MIN_COMPOSE_PNGS=0` on emulator runs):
  ```kotlin
  @RawQuery
  suspend fun fetchBooksRaw(query: SupportSQLiteQuery): List<CatalogBookEntity>

  @RawQuery
  suspend fun countRaw(query: SupportSQLiteQuery): Int

  @Query("SELECT * FROM catalog_books WHERE id IN (:ids)")
  suspend fun fetchBooksByIds(ids: List<String>): List<CatalogBookEntity>

  @Query("SELECT * FROM catalog_books WHERE libraryId = :libraryId AND seriesId IS NOT NULL")
  suspend fun fetchSeriesBooksOfLibrary(libraryId: String): List<CatalogBookEntity>

  @Query("SELECT * FROM catalog_series WHERE libraryId = :libraryId")
  suspend fun fetchSeriesOfLibrary(libraryId: String): List<CatalogSeriesEntity>

  @Query("SELECT * FROM catalog_books WHERE libraryId = :libraryId AND title LIKE :pattern")
  suspend fun searchBooks(libraryId: String, pattern: String): List<CatalogBookEntity>
  ```
  Plus the insert/delete/state methods from Task 4.
- `CatalogRepository`:
  - `replaceCatalog(libraryId, items, collapsedSeriesItems, now)`:
    - map `seriesIdByBookId`: for each collapsed item with non-null `collapsedSeries`, add each `libraryItemIds` entry → `collapsedSeries.id`; convert collapsed items via `fromCollapsedSeries` (skip null); convert items via `fromLibraryItem(item, seriesIdByBookId[item.id], now)` (skip null).
    - `dao.replaceLibrary(libraryId, books, series, now)`.
  - `fetchLibraryPage`:
    - `NONE`: build `SimpleSQLiteQuery` over `catalog_books` with `WHERE libraryId = ?` (+ `AND NOT EXISTS (SELECT 1 FROM media_progress mp WHERE mp.bookId = catalog_books.id AND mp.isFinished = 1)` when `hideCompleted`), `ORDER BY <title|author|addedAt|updatedAt> COLLATE NOCASE <ASC|DESC>, id ASC LIMIT ? OFFSET ?`; count similarly; map `toBook` → `BookEntry`.
    - `SERIES`: fetch all series of library + `fetchLibraryPage(... grouping SERIES)` standalone books (`seriesId IS NULL`), build `SeriesEntry` list + `BookEntry` list, sort (series first by name, standalone by title; honor `ordering.direction`), page in Kotlin.
    - `AUTHOR`: fetch projected rows (`SELECT id, author FROM catalog_books WHERE libraryId = ?`), group by first `", "` segment, count, build `AuthorEntry(name, name, count)`, sort/paginate.
    - `GENRE`/`NARRATOR`: same using `genresJson` (decode JSON list) / `narrator`.
    - `PLAYLIST`: `PagedItems(emptyList(), page, 0)`.
  - `searchBooks(libraryId, query, limit)`: `SELECT * FROM catalog_books WHERE libraryId = ? AND (title LIKE ? OR author LIKE ? OR seriesNames LIKE ?) ORDER BY title COLLATE NOCASE ASC LIMIT ?` with pattern `%query%`; map to `Book`.
  - `fetchSeriesBooks(seriesId)`: `dao.fetchBooksBySeries(seriesId)` → `toBook` (sorted by `sortedBySeriesPosition()` for stability).
  - `fetchSeriesInProgress(libraryId, limit)`: fetch series + books of library; group books by `seriesId`; for each series compute `current` = books with progress `!isFinished && currentTime > 0` (max `lastUpdate`), else if any finished and any not finished → next = unfinished lowest `seriesSequenceValue(sequence from seriesJson for this series)`. Progress is read by the same DAO with a single query:
    ```kotlin
    @Keep
    data class CatalogProgressRow(val bookId: String, val currentTime: Double, val isFinished: Boolean, val lastUpdate: Long)

    @Query("SELECT b.id AS bookId, COALESCE(p.currentTime, 0.0) AS currentTime, COALESCE(p.isFinished, 0) AS isFinished, COALESCE(p.lastUpdate, 0) AS lastUpdate FROM catalog_books b LEFT JOIN media_progress p ON p.bookId = b.id WHERE b.libraryId = :libraryId")
    suspend fun fetchProgressForLibrary(libraryId: String): List<CatalogProgressRow>
    ```
    Return `List<SeriesInProgress>` sorted by the series' max `lastUpdate` descending, cap `limit`. `CatalogRepository` constructor stays `(dao: CatalogDao, converter: CatalogBookEntityConverter)`.
  - `findSeriesIdByName(libraryId, name)`: query `catalog_series WHERE libraryId = ? AND name = ? COLLATE NOCASE`.

- [ ] **Step 5: Run tests and watch them pass**

Run unit test command from Step 3, then run the instrumented test via the emulator script with `COMPOSE_CLASSES="org.grakovne.lissen.content.cache.persistent.api.CatalogRepositoryTest"` (after assembling debug androidTest APKs). Expected: all pass.

- [ ] **Step 6: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/CatalogBookEntityConverter.kt app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/api/CatalogRepository.kt app/src/main/kotlin/org/grakovne/lissen/domain/CatalogSeries.kt app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/dao/CatalogDao.kt app/src/test/kotlin/org/grakovne/lissen/content/cache/persistent/CatalogBookEntityConverterTest.kt app/src/androidTest/kotlin/org/grakovne/lissen/content/cache/persistent/api/CatalogRepositoryTest.kt
git commit -m "feat(catalog): mirror library metadata in Room"
```

---

### Task 10: Pending-action models and outbox repository

**Files:**
- Create: `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/api/PendingActionRepository.kt`
- Modify: `app/src/main/kotlin/org/grakovne/lissen/domain/PendingAction.kt` (full model from Task 4 plus `PendingActionType`, `PendingActionState`, `PendingAction`)
- Test: `app/src/test/kotlin/org/grakovne/lissen/content/outbox/PendingActionRepositoryTest.kt` (new), `app/src/test/kotlin/org/grakovne/lissen/content/outbox/PendingActionPayloadSerializationTest.kt` (new)

**Interfaces:**
- Consumes: `PendingActionDao` (Task 4), `ProgressUpdatePayload`, `BookmarkPayload` (Task 4), `OfflineSession`.
- Produces:
  - `enum class PendingActionType { PROGRESS_UPDATE, BOOKMARK_CREATE, BOOKMARK_DELETE, OFFLINE_SESSION }`
  - `enum class PendingActionState { PENDING, BLOCKED }`
  - `@Keep data class PendingAction(id: String, type: PendingActionType, payload: String, createdAt: Long, updatedAt: Long, attempts: Int, lastError: String?, state: PendingActionState)`
  - `@Singleton class PendingActionRepository @Inject constructor(private val dao: PendingActionDao)`:
    - `suspend fun enqueueProgressUpdates(payloads: List<ProgressUpdatePayload>, now: Long = System.currentTimeMillis()): List<PendingAction>`
    - `suspend fun enqueueBookmarkCreate(bookmark: Bookmark, now: Long = System.currentTimeMillis()): PendingAction`
    - `suspend fun enqueueBookmarkDelete(bookmark: Bookmark, now: Long = System.currentTimeMillis()): PendingAction`
    - `suspend fun enqueueOfflineSession(session: OfflineSession, now: Long = System.currentTimeMillis()): PendingAction`
    - `suspend fun fetchAll(): List<PendingAction>`, `fetchPending(): List<PendingAction>`, `fetchById(id: String): PendingAction?`
    - `suspend fun deleteIfUnchanged(id: String, updatedAt: Long): Boolean`
    - `suspend fun markFailure(id: String, expectedUpdatedAt: Long, lastError: String?, state: PendingActionState, now: Long = System.currentTimeMillis()): Boolean`
    - `suspend fun resetBlocked()`, `deleteByIds(ids)`, `pendingBookIds()`, `dropAll()`, `dropOfflineSessions()` (add `OutboxGate` with `AtomicLong sessionGeneration` + short DB-only `dbMutex`; fix `observeCount` mapping `observeById(id).map { if (it == null) 0 else 1 }`; add `@Keep @JsonClass(generateAdapter = true)` + nullable `isFinished`/`currentTime`/`progress`/`deleteProgressId` on `ProgressUpdatePayload`)
    - `fun setOnEnqueued(listener: (() -> Unit)?)` — called after every enqueue/upsert so `PendingActionProcessor` can trigger a drain; `fun observeCount(id: String): Flow<Int>`
  - ID scheme: `progress:<libraryItemId>`, `bookmark:create:<libraryItemId>:<positionSeconds>`, `bookmark:delete:<libraryItemId>:<positionSeconds>`, `offline_session:<sessionId>` (seconds = `totalPosition.toLong()`).

- [ ] **Step 1: Write failing tests**

`PendingActionPayloadSerializationTest.kt`:

```kotlin
package org.grakovne.lissen.content.outbox

import org.grakovne.lissen.common.moshi
import org.grakovne.lissen.domain.BookmarkPayload
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.OfflineSession
import org.grakovne.lissen.domain.ProgressUpdatePayload
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class PendingActionPayloadSerializationTest {
  @Test
  fun `progress payload round-trips through common moshi`() {
    val adapter = moshi.adapter(ProgressUpdatePayload::class.java)
    val payload = ProgressUpdatePayload("b1", isFinished = true)
    assertEquals(payload, adapter.fromJson(adapter.toJson(payload)))
  }

  @Test
  fun `bookmark payload round-trips through common moshi`() {
    val adapter = moshi.adapter(BookmarkPayload::class.java)
    val payload = BookmarkPayload("b1", "Mark", 42.0, 1000L)
    assertEquals(payload, adapter.fromJson(adapter.toJson(payload)))
  }

  @Test
  fun `offline session round-trips through common moshi`() {
    val adapter = moshi.adapter(OfflineSession::class.java)
    val session = OfflineSession("s1", "b1", null, LibraryType.LIBRARY, "Title", "Author", 300.0, 10.0, 55.0, 45.0, 1000L, 2000L)
    assertEquals(session, adapter.fromJson(adapter.toJson(session)))
  }
}
```

`PendingActionRepositoryTest.kt`:

```kotlin
package org.grakovne.lissen.content.outbox

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import org.grakovne.lissen.common.moshi
import org.grakovne.lissen.content.cache.persistent.api.PendingActionRepository
import org.grakovne.lissen.content.cache.persistent.dao.PendingActionDao
import org.grakovne.lissen.content.cache.persistent.entity.PendingActionEntity
import org.grakovne.lissen.domain.Bookmark
import org.grakovne.lissen.domain.BookmarkSyncState
import org.grakovne.lissen.domain.PendingActionState
import org.grakovne.lissen.domain.ProgressUpdatePayload
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PendingActionRepositoryTest {
  private val dao = mockk<PendingActionDao>(relaxed = true)
  private val repository = PendingActionRepository(dao)

  @Test
  fun `progress updates write a pending row keyed by book`() =
    runBlocking {
      val saved = slot<PendingActionEntity>()
      coEvery { dao.upsert(capture(saved)) } returns Unit

      repository.enqueueProgressUpdates(listOf(ProgressUpdatePayload("b1", isFinished = true)), now = 100L)

      assertEquals("progress:b1", saved.captured.id)
      assertEquals("PROGRESS_UPDATE", saved.captured.type)
      assertEquals("PENDING", saved.captured.state)
      assertEquals(ProgressUpdatePayload("b1", true, 0.0), moshi.adapter(ProgressUpdatePayload::class.java).fromJson(saved.captured.payload))
    }

  @Test
  fun `re-enqueueing a book keeps createdAt and overwrites the intent`() =
    runBlocking {
      coEvery { dao.fetchById("progress:b1") } returns
        PendingActionEntity("progress:b1", "PROGRESS_UPDATE", "{}", 10L, 10L, 3, "old", "BLOCKED")
      val saved = slot<PendingActionEntity>()
      coEvery { dao.upsert(capture(saved)) } returns Unit

      repository.enqueueProgressUpdates(listOf(ProgressUpdatePayload("b1", isFinished = false)), now = 500L)

      assertEquals(10L, saved.captured.createdAt)
      assertEquals(500L, saved.captured.updatedAt)
      assertEquals(0, saved.captured.attempts)
      assertEquals("PENDING", saved.captured.state)
    }

  @Test
  fun `enqueueing a bookmark delete removes the pending create`() =
    runBlocking {
      val bookmark = Bookmark("b1", "Mark", 42.0, 1000L, BookmarkSyncState.SYNCED)

      repository.enqueueBookmarkDelete(bookmark, now = 5L)

      coVerify { dao.delete("bookmark:create:b1:42") }
      coVerify { dao.upsert(match { it.id == "bookmark:delete:b1:42" && it.type == "BOOKMARK_DELETE" }) }
    }

  @Test
  fun `deleteIfUnchanged returns whether a row was deleted`() =
    runBlocking {
      coEvery { dao.deleteIfUnchanged("progress:b1", 7L) } returns 1

      assertTrue(repository.deleteIfUnchanged("progress:b1", 7L))
    }
}
```

- [ ] **Step 2: Run tests and watch them fail**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.content.outbox.PendingActionRepositoryTest" --tests "org.grakovne.lissen.content.outbox.PendingActionPayloadSerializationTest" 2>&1 | tail -c 4000`
Expected: compilation failure for missing `PendingActionRepository`/`PendingAction`/`PendingActionType`.

- [ ] **Step 3: Implement**

- `PendingAction.kt`: the full domain model (`PendingActionType`, `PendingActionState`, `PendingAction`, `ProgressUpdatePayload`, `BookmarkPayload`).
- `PendingActionRepository`:
  - Moshi adapters for `ProgressUpdatePayload`, `BookmarkPayload`, `OfflineSession` from `common/moshi`.
  - `enqueueProgressUpdates`: read existing row with `dao.fetchById(id)` to keep `createdAt`, upsert state `PENDING`, attempts `0`, lastError `null`, updatedAt `now`.
  - `enqueueBookmarkCreate` / `enqueueBookmarkDelete`: delete the opposite action id (`bookmark:delete:...` or `bookmark:create:...`), then upsert the new action; payload from `Bookmark`.
  - `enqueueOfflineSession`: same pattern with `id = "offline_session:${session.id}"`, type `OFFLINE_SESSION`, payload JSON of `OfflineSession`; keep existing `createdAt`.
  - `markFailure`: `dao.updateFailure(id, expectedUpdatedAt, existing.attempts + 1, lastError, state.name, now) > 0` (read `fetchById` first; return false when missing/stale).
  - `resetBlocked`: `dao.resetBlocked()`.
  - `observeCount(id)`: `dao.observeById(id)`.

- [ ] **Step 4: Run tests and watch them pass**

Run the same command as Step 2; Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/domain/PendingAction.kt app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/api/PendingActionRepository.kt app/src/test/kotlin/org/grakovne/lissen/content/outbox/PendingActionRepositoryTest.kt app/src/test/kotlin/org/grakovne/lissen/content/outbox/PendingActionPayloadSerializationTest.kt
git commit -m "feat(outbox): add pending-action repository"
```

---

### Task 11: PendingActionProcessor with retries, blocking and bookmark/offline handlers

**Files:**
- Create: `app/src/main/kotlin/org/grakovne/lissen/content/outbox/PendingActionProcessor.kt`, `app/src/main/kotlin/org/grakovne/lissen/content/outbox/ContentOutboxModule.kt`
- Modify: `app/src/main/kotlin/org/grakovne/lissen/content/LissenMediaProvider.kt` (add `fun invalidateProgressCache()`), `app/src/main/kotlin/org/grakovne/lissen/playback/service/OfflineSessionSyncService.kt` (remove `onCreate` trigger/drain loop; keep `uploadOnce(excluding)` and `dropAllSessions()`)
- Test: `app/src/test/kotlin/org/grakovne/lissen/content/outbox/PendingActionProcessorTest.kt` (new)

**Interfaces:**
- Consumes: `PendingActionRepository` (Task 10), `LissenMediaProvider.batchUpdateMediaProgress`/`updateMediaProgress`/`invalidateProgressCache`, `OfflineSessionSyncService.uploadOnce(excluding: String?)`, `LocalCacheRepository` bookmark methods, `NetworkService`, `SessionPreferences.authenticatedFlow`, `ProgressChangeNotifier`, `SyncStateStore`.
- Produces:
  - `@Singleton class PendingActionProcessor @Inject constructor(pendingActions, mediaProvider, offlineSessionSyncService, localCacheRepository, networkService, sessionPreferences, progressChangeNotifier, syncState) : RunningComponent`
  - `internal suspend fun drainOnce(): Long?` — processes one pass; returns backoff millis when a retry is needed, `null` when done or blocked.
  - `fun requestDrain()`, `suspend fun cancelDrain()`, `suspend fun dropAll()`
  - `internal var retryDelayProvider: (Int) -> Long = ::retryDelayMillis` (injectable for tests).

- [ ] **Step 1: Write the failing test**

```kotlin
package org.grakovne.lissen.content.outbox

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.common.moshi
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.cache.persistent.api.PendingActionRepository
import org.grakovne.lissen.content.cache.persistent.LocalCacheRepository
import org.grakovne.lissen.domain.PendingAction
import org.grakovne.lissen.domain.PendingActionState
import org.grakovne.lissen.domain.PendingActionType
import org.grakovne.lissen.domain.PlaybackSession
import org.grakovne.lissen.domain.PlaybackSessionSource
import org.grakovne.lissen.domain.ProgressUpdatePayload
import org.grakovne.lissen.domain.UpdateMediaProgressRequest
import org.grakovne.lissen.playback.service.OfflineSessionSyncService
import org.grakovne.lissen.playback.service.SyncStateStore
import org.grakovne.lissen.playback.service.retryDelayMillis
import org.grakovne.lissen.common.NetworkService
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class PendingActionProcessorTest {
  private val pendingActions = mockk<PendingActionRepository>(relaxed = true)
  private val mediaProvider = mockk<LissenMediaProvider>(relaxed = true)
  private val offlineSessionSyncService = mockk<OfflineSessionSyncService>(relaxed = true)
  private val localCacheRepository = mockk<LocalCacheRepository>(relaxed = true)
  private val networkService = mockk<NetworkService>(relaxed = true)
  private val sessionPreferences = mockk<SessionPreferences>(relaxed = true)
  private val progressChangeNotifier = mockk<ProgressChangeNotifier>(relaxed = true)
  private val syncState = SyncStateStore()

  private val processor =
    PendingActionProcessor(
      pendingActions = pendingActions,
      mediaProvider = mediaProvider,
      offlineSessionSyncService = offlineSessionSyncService,
      localCacheRepository = localCacheRepository,
      networkService = networkService,
      sessionPreferences = sessionPreferences,
      progressChangeNotifier = progressChangeNotifier,
      syncState = syncState,
    )

  private fun progressAction(bookId: String, isFinished: Boolean, updatedAt: Long = 1L) =
    PendingAction(
      id = "progress:$bookId",
      type = PendingActionType.PROGRESS_UPDATE,
      payload = moshi.adapter(ProgressUpdatePayload::class.java).toJson(ProgressUpdatePayload(bookId, isFinished)),
      createdAt = updatedAt,
      updatedAt = updatedAt,
      attempts = 0,
      lastError = null,
      state = PendingActionState.PENDING,
    )

  @Test
  fun `batches consecutive progress updates and deletes them on success`() =
    runTest {
      coEvery { pendingActions.fetchPending() } returns listOf(progressAction("b1", true), progressAction("b2", false))
      coEvery { mediaProvider.batchUpdateMediaProgress(any()) } returns OperationResult.Success(Unit)

      assertNull(processor.drainOnce())

      coVerify { mediaProvider.batchUpdateMediaProgress(listOf(UpdateMediaProgressRequest("b1", true, 0.0), UpdateMediaProgressRequest("b2", false, 0.0))) }
      coVerify { pendingActions.deleteIfUnchanged("progress:b1", 1L) }
      coVerify { pendingActions.deleteIfUnchanged("progress:b2", 1L) }
      coVerify { progressChangeNotifier.notify(setOf("b1", "b2")) }
      coVerify { mediaProvider.invalidateProgressCache() }
    }

  @Test
  fun `transient failure records an attempt and returns the retry delay`() =
    runTest {
      coEvery { pendingActions.fetchPending() } returns listOf(progressAction("b1", true, updatedAt = 5L))
      coEvery { mediaProvider.batchUpdateMediaProgress(any()) } returns OperationResult.Error(OperationError.HttpError(503))

      assertEquals(retryDelayMillis(0), processor.drainOnce())

      coVerify { pendingActions.markFailure("progress:b1", 5L, "HttpError(code=503, message=null)", PendingActionState.PENDING, any()) }
      coVerify(exactly = 0) { pendingActions.deleteIfUnchanged(any(), any()) }
    }

  @Test
  fun `permanent failure blocks the action and returns no retry`() =
    runTest {
      coEvery { pendingActions.fetchPending() } returns listOf(progressAction("b1", true, updatedAt = 5L))
      coEvery { mediaProvider.batchUpdateMediaProgress(any()) } returns OperationResult.Error(OperationError.HttpError(400))

      assertNull(processor.drainOnce())

      coVerify { pendingActions.markFailure("progress:b1", 5L, any(), PendingActionState.BLOCKED, any()) }
    }

  @Test
  fun `batch not supported falls back to single progress calls`() =
    runTest {
      coEvery { pendingActions.fetchPending() } returns listOf(progressAction("b1", true), progressAction("b2", true))
      coEvery { mediaProvider.batchUpdateMediaProgress(any()) } returns OperationResult.Error(OperationError.NotFoundError)
      coEvery { mediaProvider.updateMediaProgress("b1", any()) } returns OperationResult.Success(Unit)
      coEvery { mediaProvider.updateMediaProgress("b2", any()) } returns OperationResult.Success(Unit)

      assertNull(processor.drainOnce())

      coVerify { mediaProvider.updateMediaProgress("b1", UpdateMediaProgressRequest(isFinished = true)) }
      coVerify { mediaProvider.updateMediaProgress("b2", UpdateMediaProgressRequest(isFinished = true)) }
    }

  @Test
  fun `offline session handler excludes the active local session`() =
    runTest {
      val action = PendingAction("offline_session:s1", PendingActionType.OFFLINE_SESSION, "{}", 1L, 1L, 0, null, PendingActionState.PENDING)
      syncState.update { state ->
        state.copy(session = PlaybackSession("active-session", "b1", PlaybackSessionSource.LOCAL))
      }
      coEvery { pendingActions.fetchPending() } returns listOf(action)
      coEvery { offlineSessionSyncService.uploadOnce(excluding = "active-session") } returns false

      assertNull(processor.drainOnce())

      coVerify { offlineSessionSyncService.uploadOnce(excluding = "active-session") }
    }

  @Test
  fun `bookmark delete 404 counts as success and removes local and outbox rows`() =
    runTest {
      val action = PendingAction("bookmark:delete:b1:42", PendingActionType.BOOKMARK_DELETE, """{"libraryItemId":"b1","title":"Mark","totalPosition":42.0,"createdAt":1}""", 1L, 1L, 0, null, PendingActionState.PENDING)
      coEvery { pendingActions.fetchPending() } returns listOf(action)
      coEvery { mediaProvider.providePreferredChannel().dropBookmark(any()) } returns OperationResult.Error(OperationError.NotFoundError)

      assertNull(processor.drainOnce())

      coVerify { localCacheRepository.deleteBookmark("b1", 42.0) }
      coVerify { pendingActions.deleteIfUnchanged("bookmark:delete:b1:42", 1L) }
    }
}
```

- [ ] **Step 2: Run tests and watch them fail**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.content.outbox.PendingActionProcessorTest" 2>&1 | tail -c 4000`
Expected: compilation failure for missing `PendingActionProcessor` / `invalidateProgressCache`.

- [ ] **Step 3: Implement**

- `OutboxGate` (`AtomicLong sessionGeneration` + short **DB-only** `dbMutex`): HTTP calls run lock-free; DB commit checks `gen == outboxGate.generation()`; `onEnqueued` fires outside lock.
- `BOOKMARK_CREATE` uses named args `CreateBookmarkRequest(libraryItemId = ..., title = ..., time = ...)` and checks remote/local bookmarks before creating (add create/duplicate tests).
- `OfflineSessionSyncService.uploadOnce` returns a sealed result (`Acknowledged` / `TransientError` / `PermanentError`) so permanent failures mark rows `BLOCKED`; cancel backoff delay when `networkAvailable` goes false; call `resetBlocked()` in `onCreate()` and `onPostLogin()`.
- `LissenMediaProvider.invalidateProgressCache()`: `conditionalCache.invalidateAll()` (Task 28 extends it to call `apiHttpCache.evictProgressPaths()`).
- `PendingActionProcessor`:
  - `onCreate`: call `pendingActions.setOnEnqueued { requestDrain() }`, then `scope.launch { combine(networkService.networkAvailable, sessionPreferences.authenticatedFlow) { online, authed -> online && authed }.distinctUntilChanged().collect { ready -> if (ready) requestDrain() } }`.
  - `requestDrain()`: ignore if a drain job is active; otherwise launch loop:
    ```kotlin
    val delayMs = drainOnce()
    if (delayMs != null && networkService.isNetworkAvailable()) {
      delay(delayMs)
      // repeat
    }
    ```
    (Use one `Job` guarded by a `Mutex`.)
  - `drainOnce(): Long?`:
    1. `val actions = pendingActions.fetchPending()`; iterate by index.
    2. For a run of consecutive `PROGRESS_UPDATE` rows (up to 50):
       - decode payloads; call `mediaProvider.batchUpdateMediaProgress(rows.map { UpdateMediaProgressRequest(it.libraryItemId, it.isFinished, it.currentTime) })`.
       - `Success` → for each row `pendingActions.deleteIfUnchanged(row.id, row.updatedAt)`; gather ids; notify + `mediaProvider.invalidateProgressCache()`; advance index.
       - `Error` → if code is `NotFoundError` or `HttpError(404)`/`HttpError(405)`/`HttpError(400)` then handle each row with `mediaProvider.updateMediaProgress(payload.libraryItemId, UpdateMediaProgressRequest(isFinished = payload.isFinished, currentTime = payload.currentTime))`; on success delete row (same as above); on failure handle via `handleFailure(row, error)`.
       - Any other error → `return handleFailure(firstRow, error)`.
    3. For `BOOKMARK_CREATE`: decode `BookmarkPayload`; call `mediaProvider.providePreferredChannel().createBookmark(CreateBookmarkRequest(title, time = totalPosition.toInt(), libraryItemId))`; on success `localCacheRepository.deleteBookmark(libraryItemId, totalPosition)`, `localCacheRepository.upsertBookmark(remoteCreated.copy(syncState = BookmarkSyncState.SYNCED))`, `deleteIfUnchanged`; on failure handle (404/400 permanent → BLOCKED; 409/duplicate → treat as success and delete row).
    4. For `BOOKMARK_DELETE`: decode payload; call channel `dropBookmark(Bookmark(...))`; on success OR `OperationError.NotFoundError` → `localCacheRepository.deleteBookmark(libraryItemId, totalPosition)` + `deleteIfUnchanged`; other errors handle.
    5. For `OFFLINE_SESSION`: call `offlineSessionSyncService.uploadOnce(excluding = syncState.value.localSession?.sessionId)`; if true (transient) → `pendingActions.markFailure(action.id, action.updatedAt, "offline session upload pending", PendingActionState.PENDING, now)` and return `retryDelayMillis(action.attempts)`; if false → continue (rows were dropped by uploader).
    6. `handleFailure(action, error)`: `val permanent = !error.isTransientFailure()`; `pendingActions.markFailure(action.id, action.updatedAt, error.toString(), if (permanent) PendingActionState.BLOCKED else PendingActionState.PENDING, now)`; return if permanent `null` else `retryDelayMillis(action.attempts)`.
  - `dropAll()`: cancel drain, `pendingActions.dropAll()`.
  - `ContentOutboxModule` binds `PendingActionProcessor` into `Set<RunningComponent>` with `@Binds @IntoSet`; **delete `OfflineSessionSyncModule.kt`** and remove `: RunningComponent` from `OfflineSessionSyncService`.
  - `OfflineSessionSyncService`: remove `onCreate`/`uploadOnEverySessionChange`/`retryUntilSettled`/`attemptUpload`; keep `internal suspend fun uploadOnce(excluding: String?): Boolean` and `fun dropAllSessions(): Job` for the processor and tests.

- [ ] **Step 4: Run tests and watch them pass**

Run the same command as Step 2; Expected: `BUILD SUCCESSFUL`. Also run `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.playback.service.OfflineSessionSyncServiceTest" 2>&1 | tail -c 4000` and keep those tests green.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/content/outbox/PendingActionProcessor.kt app/src/main/kotlin/org/grakovne/lissen/content/outbox/ContentOutboxModule.kt app/src/main/kotlin/org/grakovne/lissen/content/LissenMediaProvider.kt app/src/main/kotlin/org/grakovne/lissen/playback/service/OfflineSessionSyncService.kt app/src/test/kotlin/org/grakovne/lissen/content/outbox/PendingActionProcessorTest.kt
git commit -m "feat(outbox): process pending actions with retries and blocking"
```

---

### Task 12: Absorb the offline-session and bookmark queues into the outbox

> **v2 note (F8/F23):** OfflineSession DB table/entity/DAO/mapping drop moved into **atomic Task 4 (Wave 1B)** so `27.json` is generated once cleanly. Keep bookmark absorption here; fix `OfflineSessionRepositoryTest` to verify `deleteByIds(...)` with defined helpers.

**Files:**
- Modify: `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/api/OfflineSessionRepository.kt`, `app/src/main/kotlin/org/grakovne/lissen/content/cache/temporary/CachedBookmarkProvider.kt`, `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/LocalCacheRepository.kt` (offline session methods now delegate to the outbox-backed repository), `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/LocalCacheStorage.kt` (remove `OfflineSessionEntity`), `LocalCacheModule.kt` (remove `OfflineSessionDao` provider), `playback/service/OfflineSessionSyncService.kt` (use the new repository)
- Test: `app/src/test/kotlin/org/grakovne/lissen/content/cache/persistent/api/OfflineSessionRepositoryTest.kt` (rewrite), `app/src/test/kotlin/org/grakovne/lissen/content/cache/temporary/CachedBookmarkProviderTest.kt` (update)

**Interfaces:**
- Consumes: `PendingActionRepository` (Task 10), `PendingActionProcessor.requestDrain()` (Task 11).
- Produces:
  - `OfflineSessionRepository @Inject constructor(private val pendingActions: PendingActionRepository, private val processor: PendingActionProcessor)`? — to avoid a dependency cycle (`PendingActionProcessor` → `OfflineSessionSyncService` → `OfflineSessionRepository` → `PendingActionProcessor`), keep `OfflineSessionRepository` depending only on `PendingActionRepository` plus a small `OutboxTrigger` interface implemented by processor? Simpler: inject `PendingActionProcessor` lazily via `javax.inject.Provider<PendingActionProcessor>` or better: `PendingActionRepository` itself exposes `var onEnqueued: (() -> Unit)?` set by processor in `onCreate()`. Cleanest minimal: `OfflineSessionRepository` takes `PendingActionRepository` only; `PendingActionProcessor.onCreate()` registers a callback on `PendingActionRepository` (`onEnqueued = ::requestDrain`) and `PendingActionRepository` calls it after each enqueue. Same for bookmark provider (no need to inject processor). Good.
  - `PendingActionRepository`: `fun setOnEnqueued(listener: (() -> Unit)?)` (called from processor `onCreate`).
  - `OfflineSessionRepository`:
    - `suspend fun record(sessionId, item: DetailedItem, libraryType: LibraryType, chapterIndex: Int, progress: PlaybackProgress, timeListened: Double)` (existing signature)
    - `suspend fun fetch(): List<OfflineSession>`
    - `suspend fun drop(ids: Collection<String>)`
    - `suspend fun dropAll()`

- [ ] **Step 1: Write failing tests**

Rewrite `OfflineSessionRepositoryTest.kt` to use a mocked `PendingActionRepository`:

```kotlin
class OfflineSessionRepositoryTest {
  private val pendingActions = mockk<PendingActionRepository>(relaxed = true)
  private val repository = OfflineSessionRepository(pendingActions)

  @Test
  fun `record accumulates into the existing offline session action`() =
    runBlocking {
      coEvery { pendingActions.fetchById("offline_session:s1") } returns
        PendingAction("offline_session:s1", PendingActionType.OFFLINE_SESSION, moshi.adapter(OfflineSession::class.java).toJson(session("s1", currentTime = 30.0, timeListening = 20.0)), 1L, 2L, 0, null, PendingActionState.PENDING)

      repository.record("s1", detailedItem, LibraryType.LIBRARY, 0, PlaybackProgress(currentTotalTime = 45.0, currentChapterTime = 45.0), timeListened = 15.0)

      coVerify { pendingActions.enqueueOfflineSession(match { it.id == "s1" && it.currentTime == 45.0 && it.timeListening == 35.0 }, any()) }
    }

  @Test
  fun `record drops nothing when nothing was listened`() =
    runBlocking {
      coEvery { pendingActions.fetchById("offline_session:s1") } returns null

      repository.record("s1", detailedItem, LibraryType.LIBRARY, 0, PlaybackProgress(45.0, 45.0), timeListened = 0.0)

      coVerify(exactly = 0) { pendingActions.enqueueOfflineSession(any(), any()) }
    }

  @Test
  fun `fetch returns decoded offline sessions`() =
    runBlocking {
      coEvery { pendingActions.fetchAll() } returns listOf(offlineAction("s1"))
      assertEquals(listOf("s1"), repository.fetch().map { it.id })
    }

  @Test
  fun `drop removes the prefixed ids`() =
    runBlocking {
      repository.drop(listOf("s1", "s2"))
      coVerify { pendingActions.deleteIfUnchanged("offline_session:s1", any()) }
    }
}
```

(`drop` in the existing API deletes by ids; add `PendingActionRepository.deleteByIds(ids)` so the processor can delete without a version check; assert that instead.)

Update `CachedBookmarkProviderTest.kt`: create/drop tests assert a `cached_bookmark` pending row is written and `pendingActions.enqueueBookmarkCreate/Delete` is called; no `mediaChannel.createBookmark/dropBookmark` call happens inside the provider; `fetchBookmarks` no longer uploads pending rows but still reconciles remote and preserves pending rows.

- [ ] **Step 2: Run tests and watch them fail**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.content.cache.persistent.api.OfflineSessionRepositoryTest" --tests "org.grakovne.lissen.content.cache.temporary.CachedBookmarkProviderTest" 2>&1 | tail -c 4000`
Expected: compilation failure (constructor mismatch / missing methods).

- [ ] **Step 3: Implement**

- `PendingActionRepository`: add `setOnEnqueued`, `deleteByIds(ids)`, and call the listener after every enqueue/upsert method. The processor sets it in `onCreate`.
- `OfflineSessionRepository`: replace DAO usage with `PendingActionRepository`:
  - `record`: load existing row `offline_session:$sessionId` (decode payload if type is OFFLINE_SESSION), run the existing `accumulateOfflineSession(...)` function, if non-null call `pendingActions.enqueueOfflineSession(updated, now = nowMillis)`; log as today.
  - `fetch`: `pendingActions.fetchAll().filter { it.type == OFFLINE_SESSION }.mapNotNull { decodeOfflineSession(it.payload) }`.
  - `drop(ids)`: `pendingActions.deleteByIds(ids.map { "offline_session:$it" })`.
  - `dropAll()`: `pendingActions.dropOfflineSessions()`.
- `LocalCacheStorage`: remove `OfflineSessionEntity::class` from `entities`; `LocalCacheModule`: remove `provideOfflineSessionDao`; delete `OfflineSessionDao.kt`, `OfflineSessionEntity.kt` and `OfflineSessionEntityMappingTest.kt` (or rewrite it for payload conversion).
- `CachedBookmarkProvider`:
  - constructor gains `private val pendingActions: PendingActionRepository` (keep `channelProvider`, `localCacheRepository`);
  - `createBookmark`: write the local `PENDING_CREATE` row then `pendingActions.enqueueBookmarkCreate(localDraft)`; remove `scope.launch` network block;
  - `dropBookmark`: write the `PENDING_DELETE` row then `pendingActions.enqueueBookmarkDelete(bookmark)`; remove network block;
  - `fetchBookmarks`: remove the two pending upload loops; keep remote fetch + synced-row reconciliation + orphan cleanup; fall back to `provideBookmarks` on remote failure.
- `OfflineSessionSyncServiceTest` stays valid; `uploadOnce` uses `offlineSessions.fetch()` backed by the outbox table.

- [ ] **Step 4: Run tests and watch them pass**

Run the command from Step 2 plus `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.playback.service.OfflineSessionSyncServiceTest" --tests "org.grakovne.lissen.content.cache.persistent.LocalCacheRepositoryTest" 2>&1 | tail -c 4000`; Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/content app/src/main/kotlin/org/grakovne/lissen/playback/service app/src/test/kotlin/org/grakovne/lissen/content app/src/test/kotlin/org/grakovne/lissen/playback/service
git commit -m "refactor(sync): route offline sessions and bookmarks through the outbox"
```

---

### Task 13: Account data reset on logout and login

**Files:**
- Create: `app/src/main/kotlin/org/grakovne/lissen/content/outbox/AccountDataResetter.kt`
- Modify: `app/src/main/kotlin/org/grakovne/lissen/viewmodel/ConnectionSettingsViewModel.kt`, `app/src/main/kotlin/org/grakovne/lissen/content/LissenMediaProvider.kt` (`onPostLogin`), `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/api/CachedBookmarkRepository.kt` (add `dropPending()`), `app/src/main/kotlin/org/grakovne/lissen/content/outbox/PendingActionProcessor.kt` (expose `cancelDrain()`)
- Test: `app/src/test/kotlin/org/grakovne/lissen/content/outbox/AccountDataResetterTest.kt` (new), `app/src/test/kotlin/org/grakovne/lissen/viewmodel/ConnectionSettingsViewModelTest.kt` (update)

**Interfaces:**
- Produces:
  - `@Singleton class AccountDataResetter @Inject constructor(pendingActionProcessor, pendingActions, downloadQueueRepository, catalogRepository, localCacheRepository, cachedBookmarkRepository, conditionalCache, contentCachingManager, progressChangeNotifier)` with `suspend fun reset()`.
  - `fun CachedBookmarkRepository.dropPending()` (delete where syncState in 2, 3).
  - `CachedBookDao.deleteAllMediaProgress()` (`DELETE FROM media_progress`) and `LocalCacheRepository.dropAllMediaProgress()`.
  - `ContentCachingManager.removeAllPartialFiles()` (delete every `*.part` under the active media cache root).

- [ ] **Step 1: Write the failing test**

```kotlin
package org.grakovne.lissen.content.outbox

import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.grakovne.lissen.channel.audiobookshelf.common.api.ConditionalCache
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.cache.persistent.ContentCachingManager
import org.grakovne.lissen.content.cache.persistent.LocalCacheRepository
import org.grakovne.lissen.content.cache.persistent.api.CachedBookmarkRepository
import org.grakovne.lissen.content.cache.persistent.api.CatalogRepository
import org.grakovne.lissen.content.cache.persistent.api.DownloadQueueRepository
import org.grakovne.lissen.content.cache.persistent.api.PendingActionRepository
import org.junit.jupiter.api.Test

class AccountDataResetterTest {
  private val processor = mockk<PendingActionProcessor>(relaxed = true)
  private val pendingActions = mockk<PendingActionRepository>(relaxed = true)
  private val downloadQueue = mockk<DownloadQueueRepository>(relaxed = true)
  private val catalog = mockk<CatalogRepository>(relaxed = true)
  private val localCache = mockk<LocalCacheRepository>(relaxed = true)
  private val conditionalCache = mockk<ConditionalCache>(relaxed = true)
  private val bookmarks = mockk<CachedBookmarkRepository>(relaxed = true)
  private val contentCachingManager = mockk<ContentCachingManager>(relaxed = true)
  private val notifier = mockk<ProgressChangeNotifier>(relaxed = true)

  @Test
  fun `reset clears every account-scoped store and caches`() =
    runTest {
      val resetter = AccountDataResetter(processor, pendingActions, downloadQueue, catalog, localCache, bookmarks, conditionalCache, contentCachingManager, notifier)

      resetter.reset()

      coVerify { processor.cancelDrain() }
      coVerify { contentCachingManager.removeAllPartialFiles() }
      coVerify { downloadQueue.clearAll() }
      coVerify { catalog.clearAll() }
      coVerify { pendingActions.dropAll() }
      coVerify { bookmarks.dropPending() }
      coVerify { localCache.dropAllMediaProgress() }
      coVerify { conditionalCache.invalidateAll() }
      coVerify { notifier.clear() }
    }
}
```

- [ ] **Step 2: Run test and watch it fail**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.content.outbox.AccountDataResetterTest" 2>&1 | tail -c 4000`
Expected: compilation failure for missing `AccountDataResetter`.

- [ ] **Step 3: Implement**

- `AccountDataResetter` interface + `@Singleton AccountDataResetterImpl` (injected as `Provider<AccountDataResetter>` in `LissenMediaProvider` to break Hilt cycle; injects `Provider<CatalogSyncService>`, `@ApplicationContext context: Context`, `ApiHttpCache`, `PlaybackSynchronizationService`, and `DownloadCoordinator`):
  1. Owns singleton `CoroutineScope(SupervisorJob() + Dispatchers.IO)` + `resetMutex` exposing `fun resetAsync(): Job` and `suspend fun reset()`. **`DisconnectServerComposable`** calls `viewModel.logout()` *before* `navController.showLogin()`; `onPostLogin()` awaits `reset()`.
  2. Outside `dbMutex`: increment `outboxGate.sessionGeneration`, call `playbackSynchronizationService.cancelSynchronization()`, `pendingActionProcessor.cancelDrain()`, `catalogSyncService.get().cancel()`, and `downloadCoordinator.stopAllAndJoin(suppressPersist = true)`.
  3. Under `dbMutex` in one Room `withTransaction`: clear `pending_actions`, `download_queue`, `catalog_books`, `catalog_book_series`, `catalog_series`, `catalog_state`, `media_progress`, and pending `cached_bookmark` rows.
  4. Clear `downloadCoordinator.clear()`, `progressChangeNotifier.clear()`, `conditionalCache.invalidateAll()`, `apiHttpCache.evictAll()`, `removeAllPartialFiles()`, and `context.stopService(...)`. Update `AccountDataResetterTest` constructor args + `mockkConstructor(Intent::class)` and update `LissenMediaProviderTest.kt:1173-1190`.
- `ConnectionSettingsViewModelTest`: update `logout drops the offline rows after the account is cleared` to expect `accountDataResetter.reset()` (verify order with `logExportScheduler`, `mediaRepository`, `preferencesReset`). `LissenMediaProviderTest`: add a test that `onPostLogin` calls `accountDataResetter.reset()` before persisting credentials.

- [ ] **Step 4: Run tests and watch them pass**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.content.outbox.AccountDataResetterTest" --tests "org.grakovne.lissen.viewmodel.ConnectionSettingsViewModelTest" --tests "org.grakovne.lissen.content.LissenMediaProviderTest" 2>&1 | tail -c 4000`
Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/content/outbox/AccountDataResetter.kt app/src/main/kotlin/org/grakovne/lissen/viewmodel/ConnectionSettingsViewModel.kt app/src/main/kotlin/org/grakovne/lissen/content/LissenMediaProvider.kt app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/api/CachedBookmarkRepository.kt app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/dao/CachedBookDao.kt app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/api/CachedBookRepository.kt app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/LocalCacheRepository.kt app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/ContentCachingManager.kt app/src/test/kotlin/org/grakovne/lissen/content/outbox/AccountDataResetterTest.kt app/src/test/kotlin/org/grakovne/lissen/viewmodel/ConnectionSettingsViewModelTest.kt app/src/test/kotlin/org/grakovne/lissen/content/LissenMediaProviderTest.kt
git commit -m "feat(account): reset account-scoped caches and queues on logout and login"
```

---

### Task 14: Series route, navigation service and player back-stack semantics

**Files:**
- Modify: `app/src/main/kotlin/org/grakovne/lissen/ui/navigation/Route.kt`, `AppNavigationService.kt`, `AppNavHost.kt`
- Test: `app/src/androidTest/kotlin/org/grakovne/lissen/ui/navigation/SeriesRouteTest.kt` (new)

**Interfaces:**
- Produces:
  - `ROUTE_SERIES = "series_screen"`, `ARG_SERIES_ID`, `ARG_SERIES_NAME`, `ARG_SERIES_LIBRARY_ID`, `ARG_SERIES_LIBRARY_TYPE`, `ROUTE_SERIES_PATTERN`
  - `fun seriesRoute(seriesId: String, seriesName: String, libraryId: String?, libraryType: LibraryType?): String`
  - `AppNavigationService.showSeries(seriesId: String, seriesName: String, libraryId: String?, libraryType: LibraryType?)`
  - `AppNavigationService.showPlayer(bookId, bookTitle, bookSubtitle, startInstantly = false, chapterId = null, replacePlayer: Boolean = false)`

- [ ] **Step 1: Write the failing test**

```kotlin
package org.grakovne.lissen.ui.navigation

import org.grakovne.lissen.domain.LibraryType
import org.junit.Assert.assertTrue
import org.junit.Test

class SeriesRouteTest {
  @Test
  fun seriesRouteEncodesEveryArgument() {
    val route = seriesRoute("id/1", "Dune & more", "lib-1", LibraryType.LIBRARY)

    assertTrue(route, route.startsWith("series_screen/id%2F1?"))
    assertTrue(route, route.contains("seriesName=Dune%20%26%20more"))
    assertTrue(route, route.contains("seriesLibraryId=lib-1"))
    assertTrue(route, route.contains("seriesLibraryType=LIBRARY"))
  }

  @Test
  fun seriesRouteHandlesNullLibrary() {
    val route = seriesRoute("ser-1", "Dune", null, null)

    assertTrue(route, route.contains("seriesLibraryId="))
    assertTrue(route, route.contains("seriesLibraryType="))
  }
}
```

- [ ] **Step 2: Run test and watch it fail**

Run: assemble debug androidTest and run with `COMPOSE_CLASSES="org.grakovne.lissen.ui.navigation.SeriesRouteTest" UI_MIN_TESTS=1 UI_MIN_COMPOSE_PNGS=0 bash scripts/ui_emulator_check.sh --skip-build`
Expected: compilation failure for missing `seriesRoute`.

- [ ] **Step 3: Implement**

- `Route.kt`: add constants and `seriesRoute`; import `org.grakovne.lissen.domain.LibraryType`; `Uri.encode` each argument (`libraryId ?: ""`, `libraryType?.name ?: ""`).
- `AppNavigationService`: add `showSeries` (no-op on blank `seriesId`, navigate with `launchSingleTop = true`) and `showPlayerFromSeries(seriesRoute, bookId, title, subtitle)`: check `runCatching { host.getBackStackEntry(ROUTE_PLAYER_PATTERN) }.isSuccess`; when true, navigate `seriesRoute` with `popUpTo(ROUTE_PLAYER_PATTERN) { inclusive = true }; launchSingleTop = true` then `playerRoute(...)`; `SeriesScreen` back falls back to `showLibrary(clearHistory = true)` when `previousBackStackEntry == null`. Move `AppNavHost.kt` route registration to Wave 4.5 (after Task 17); add `NavHost` back-stack test + special-char/Unicode route round-trip tests (`Portal to Xibalbá`, `Carter & Lovecraft`, `Fred, the Vampire Accountant (GraphicAudio)`).
- `AppNavHost`: register the `ROUTE_SERIES_PATTERN` composable with `navArgument` entries (`ARG_SERIES_ID` `NavType.StringType` required; others nullable `StringType`), parse `libraryType` with `runCatching { LibraryType.valueOf(it) }.getOrNull()`, and render `SeriesScreen(...)` (Task 17).

- [ ] **Step 4: Run test and watch it pass**

Run the same emulator command as Step 2; Expected: all tests pass.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/ui/navigation/Route.kt app/src/main/kotlin/org/grakovne/lissen/ui/navigation/AppNavigationService.kt app/src/main/kotlin/org/grakovne/lissen/ui/navigation/AppNavHost.kt app/src/androidTest/kotlin/org/grakovne/lissen/ui/navigation/SeriesRouteTest.kt
git commit -m "feat(series): add the series route and navigation service"
```

---

### Task 15: SeriesViewModel

**Files:**
- Create: `app/src/main/kotlin/org/grakovne/lissen/ui/screens/series/SeriesViewModel.kt`
- Test: `app/src/test/kotlin/org/grakovne/lissen/ui/screens/series/SeriesViewModelTest.kt` (new; `@OptIn(ExperimentalCoroutinesApi::class)`, `seriesId` in `SeriesUiState`, `forceCache` loads local progress + durations, `refresh()` for `ON_RESUME`)

**Interfaces:**
- Consumes: `LissenMediaProvider` (`fetchSeriesItems`, `fetchMediaProgress`), `LocalCacheRepository` (`fetchSeriesItems`, `fetchDownloadedIds`, `fetchBookProgressMap`), `CatalogRepository` (`fetchSeries`, `fetchSeriesBooks`, `fetchDurations`), `DownloadQueueRepository` (`observeAll`), `LibraryPreferences`, `ProgressChangeNotifier`.
- Produces:
  - `data class SeriesUiState(val loading: Boolean = true, val title: String = "", val author: String? = null, val coverItemIds: List<String> = emptyList(), val books: List<SeriesBookUi> = emptyList(), val error: Boolean = false)`
  - `data class SeriesBookUi(val book: Book, val sequence: String?, val progressState: BookProgressState, val progress: Double, val isDownloaded: Boolean, val downloadState: CacheState)`
  - `@HiltViewModel class SeriesViewModel @Inject constructor(mediaChannel: LissenMediaProvider, localCacheRepository: LocalCacheRepository, catalogRepository: CatalogRepository, downloadQueueRepository: DownloadQueueRepository, progressChangeNotifier: ProgressChangeNotifier, libraryPreferences: LibraryPreferences) : ViewModel()`
  - `val state: StateFlow<SeriesUiState>`
  - `fun open(seriesId: String, seriesName: String, libraryId: String?, libraryType: LibraryType?)`
  - `fun refresh()`
  - `internal suspend fun load(...)` (or public `fun` launching on `viewModelScope`)

- [ ] **Step 1: Write the failing test**

```kotlin
package org.grakovne.lissen.viewmodel

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.cache.persistent.LocalCacheRepository
import org.grakovne.lissen.content.cache.persistent.api.CatalogRepository
import org.grakovne.lissen.content.cache.persistent.api.DownloadQueueRepository
import org.grakovne.lissen.content.outbox.ProgressChangeNotifier
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.BookProgress
import org.grakovne.lissen.domain.BookProgressState
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.grakovne.lissen.ui.screens.series.SeriesViewModel
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class SeriesViewModelTest {
  private val testDispatcher = UnconfinedTestDispatcher()
  private val mediaChannel = mockk<LissenMediaProvider>(relaxed = true)
  private val localCacheRepository = mockk<LocalCacheRepository>(relaxed = true)
  private val catalogRepository = mockk<CatalogRepository>(relaxed = true)
  private val downloadQueueRepository = mockk<DownloadQueueRepository>(relaxed = true)
  private val progressNotifier = ProgressChangeNotifier()
  private val libraryPreferences = mockk<LibraryPreferences>(relaxed = true)

  private lateinit var viewModel: SeriesViewModel

  private fun book(id: String, series: String) = Book(id = id, subtitle = null, series = series, title = "Title $id", author = "Author")

  @BeforeEach
  fun setup() {
    Dispatchers.setMain(testDispatcher)
    every { downloadQueueRepository.observeAll() } returns flowOf(emptyList())
    every { libraryPreferences.isForceCache() } returns false
    every { libraryPreferences.getPreferredLibrary() } returns org.grakovne.lissen.domain.Library("lib-1", "Books", LibraryType.LIBRARY)
    every { libraryPreferences.getPreferredLibraryType() } returns LibraryType.LIBRARY
    coEvery { localCacheRepository.fetchDownloadedIds(any()) } returns emptySet()
    coEvery { localCacheRepository.fetchBookProgressMap(any()) } returns emptyMap()
    coEvery { mediaChannel.fetchMediaProgress() } returns OperationResult.Success(emptyList())
    viewModel = SeriesViewModel(mediaChannel, localCacheRepository, catalogRepository, downloadQueueRepository, progressNotifier, libraryPreferences)
  }

  @AfterEach
  fun teardown() {
    Dispatchers.resetMain()
  }

  @Test
  fun `catalogue books render before the network answers and are sorted by sequence`() = runTest {
    val deferred = CompletableDeferred<OperationResult<List<Book>>>()
    coEvery { catalogRepository.fetchSeriesBooks("ser-1") } returns listOf(book("b2", "Saga #2"), book("b1", "Saga #01"))
    coEvery { catalogRepository.fetchDurations(any()) } returns mapOf("b1" to 100.0, "b2" to 100.0)
    coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1", LibraryType.LIBRARY, includeFinished = true) } coAnswers { deferred.await() }

    val job = launch { viewModel.open("ser-1", "Saga", null, null) }
    testScheduler.runCurrent()
    assertEquals(listOf("b1", "b2"), viewModel.state.value.books.map { it.book.id })
    assertTrue(viewModel.state.value.loading)
    deferred.complete(OperationResult.Success(emptyList()))
    job.join()
  }

  @Test
  fun `network books are sorted by sequence and use the latest local progress`() = runTest {
    coEvery { catalogRepository.fetchSeriesBooks("ser-1") } returns emptyList()
    coEvery { catalogRepository.fetchDurations(any()) } returns mapOf("b1" to 100.0, "b2" to 100.0, "b3" to 100.0)
    coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1", LibraryType.LIBRARY, includeFinished = true) } returns
      OperationResult.Success(listOf(book("b3", "Saga #10"), book("b1", "Saga #01"), book("b2", "Saga #2")))
    coEvery { mediaChannel.fetchMediaProgress() } returns OperationResult.Success(listOf(BookProgress("b2", 10.0, 0.2, false, 1000L)))
    coEvery { localCacheRepository.fetchBookProgressMap(any()) } returns mapOf("b2" to BookProgress("b2", 0.0, 0.0, true, 2000L))

    viewModel.open("ser-1", "Saga", null, null)
    testScheduler.advanceUntilIdle()

    val books = viewModel.state.value.books
    assertEquals(listOf("b1", "b2", "b3"), books.map { it.book.id })
    assertEquals(BookProgressState.Finished, books[1].progressState)
    assertEquals(BookProgressState.NotStarted, books[0].progressState)
  }

  @Test
  fun `network failure keeps catalogue data`() = runTest {
    coEvery { catalogRepository.fetchSeriesBooks("ser-1") } returns listOf(book("b1", "Saga #01"))
    coEvery { catalogRepository.fetchDurations(any()) } returns mapOf("b1" to 100.0)
    coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1", LibraryType.LIBRARY, includeFinished = true) } returns OperationResult.Error(OperationError.NetworkError)

    viewModel.open("ser-1", "Saga", null, null)
    testScheduler.advanceUntilIdle()

    assertEquals(listOf("b1"), viewModel.state.value.books.map { it.book.id })
    assertEquals(false, viewModel.state.value.error)
  }

  @Test
  fun `network failure without catalogue shows error`() = runTest {
    coEvery { catalogRepository.fetchSeriesBooks("ser-1") } returns emptyList()
    coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1", LibraryType.LIBRARY, includeFinished = true) } returns OperationResult.Error(OperationError.NetworkError)

    viewModel.open("ser-1", "Saga", null, null)
    testScheduler.advanceUntilIdle()

    assertTrue(viewModel.state.value.error)
  }

  @Test
  fun `force cache reads only downloaded series books and skips the network`() = runTest {
    every { libraryPreferences.isForceCache() } returns true
    coEvery { localCacheRepository.fetchSeriesItems("lib-1", "ser-1", includeFinished = true) } returns OperationResult.Success(listOf(book("b1", "Saga #01")))

    viewModel.open("ser-1", "Saga", null, null)
    testScheduler.advanceUntilIdle()

    assertEquals(listOf("b1"), viewModel.state.value.books.map { it.book.id })
    io.mockk.coVerify(exactly = 0) { mediaChannel.fetchSeriesItems(any(), any(), any(), any()) }
  }
}
```

- [ ] **Step 2: Run test and watch it fail**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.viewmodel.SeriesViewModelTest" 2>&1 | tail -c 4000`
Expected: compilation failure for missing `SeriesViewModel`.

- [ ] **Step 3: Implement**

- State and flow as in the Interfaces block.
- `open(seriesId, seriesName, libraryId, libraryType)`:
  - cancel the previous load job; set `SeriesUiState(loading = true, title = seriesName)`; resolve `resolvedLibraryId = libraryId ?: libraryPreferences.getPreferredLibrary()?.id`; if null → `error = true, loading = false` and return; `resolvedType = libraryType ?: libraryPreferences.getPreferredLibraryType()`.
  - In `viewModelScope.launch`:
    - if `libraryPreferences.isForceCache()`: books = `localCacheRepository.fetchSeriesItems(resolvedLibraryId, seriesId, includeFinished = true).fold(onSuccess { it }, onFailure { emptyList() })`; if empty → error state; else render; skip network.
    - else:
      - `val catalogBooks = catalogRepository.fetchSeriesBooks(seriesId)`; if non-empty, render with progress loaded from local/catalog/everything available (`localCacheRepository.fetchBookProgressMap(ids)`), `loading = true`.
      - fetch `mediaChannel.fetchSeriesItems(resolvedLibraryId, seriesId, resolvedType, includeFinished = true)` (wrapped in `mediaChannel.revalidating`? series items cache is 3600 s; on first open fine).
      - on success: use returned books (if empty, keep catalog books; set error only if both empty), re-load progress: `mediaChannel.fetchMediaProgress()` + `localCacheRepository.fetchBookProgressMap(ids)` merged via `mergeBookProgress`, durations from `catalogRepository.fetchDurations(ids)`; sort via `sortedBySeriesPosition(seriesName)`; map to `SeriesBookUi(sequence = book.seriesSequence(seriesName) ?: (index + 1).toString(), progressState = bookProgressState(merged[book.id], duration))`; `downloadState` from `downloadQueueRepository.observeAll()` snapshot (`queueStateFor(bookId, queue, downloadedIds)`).
      - on failure: if catalog books non-empty keep them with loading = false, error = false; else `SeriesUiState(loading = false, title = seriesName, error = true)`.
    - `downloadedIds = localCacheRepository.fetchDownloadedIds(ids)`.
- `init`/`open` collects `downloadQueueRepository.observeAll()` and maps queue rows to `CacheState`:
  - `ACTIVE` → `CacheState(CacheStatus.Caching, progress = row.progress, bytesDone, bytesTotal)`; `QUEUED` → `CacheState(CacheStatus.Caching, 0.0)`; `PAUSED` → `CacheState(CacheStatus.Paused, row.progress)`; `ERROR` → `CacheState(CacheStatus.Error, row.progress, message = row.lastError)`; absent + downloaded → `CacheState(CacheStatus.Completed, 1.0)`; else `CacheState(CacheStatus.Idle)`.
- `progressChangeNotifier.changes` collection in `viewModelScope` reloads local progress for affected ids and re-renders.
- `refresh()` re-runs `open` with last inputs.

- [ ] **Step 4: Run test and watch it pass**

Run the same command as Step 2; Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/ui/screens/series/SeriesViewModel.kt app/src/test/kotlin/org/grakovne/lissen/ui/screens/series/SeriesViewModelTest.kt
git commit -m "feat(series): load and merge series screen state"
```

---

### Task 16: ContentActionsViewModel, download queue controller and action sheets

**Files:**
- Create: `app/src/main/kotlin/org/grakovne/lissen/domain/ContentActionTargets.kt`, `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/DownloadQueueController.kt`, `app/src/main/kotlin/org/grakovne/lissen/viewmodel/ContentActionsViewModel.kt`, `app/src/main/kotlin/org/grakovne/lissen/ui/screens/common/BookActionSheet.kt`, `app/src/main/kotlin/org/grakovne/lissen/ui/screens/common/SeriesActionSheet.kt`
- Modify: `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/ContentCachingService.kt` (add companion constants `ACTION_PAUSE_DOWNLOADS`, `ACTION_RESUME_DOWNLOADS`, `ACTION_DELETE_DOWNLOADS`, `ACTION_RETRY_DOWNLOADS`, `EXTRA_ITEM_ID`)
- Test: `app/src/test/kotlin/org/grakovne/lissen/viewmodel/ContentActionsViewModelTest.kt` (new), `app/src/androidTest/kotlin/org/grakovne/lissen/ui/screens/common/BookActionSheetTest.kt` (new), `SeriesActionSheetTest.kt` (new)

**Interfaces:**
- Produces:
  - `BookActionTarget(bookId, title, author, libraryId, libraryType, seriesId, seriesName, seriesSequence)`
  - `SeriesActionTarget(seriesId, seriesName, libraryId, libraryType, bookIds: List<String> = emptyList())`
  - `BookActionState(progressState: BookProgressState = NotStarted, downloadState: CacheState = CacheState(CacheStatus.Idle), isDownloaded: Boolean = false, queueState: DownloadQueueState? = null, pendingSync: Boolean = false)`
  - `@Singleton class DownloadQueueController @Inject constructor(@ApplicationContext context: Context, queue: DownloadQueueRepository, contentCachingManager: ContentCachingManager)`:
    - `suspend fun enqueueBook(target: BookActionTarget, option: DownloadOption = AllItemsDownloadOption, currentPosition: Double = 0.0)`, `enqueueSeries(target: SeriesActionTarget, books: List<Book>)`, `pause(itemId)`, `resume(itemId)`, `stop(itemId)`, `remove(itemId)`, `retry(itemId)`, `pauseSeries(seriesId)`, `resumeSeries(seriesId)`, `stopSeries(seriesId)`, `removeSeries(seriesId)`
  - `@HiltViewModel class ContentActionsViewModel @Inject constructor(mediaChannel, localCacheRepository, downloadQueueController, downloadQueueRepository, pendingActionRepository, catalogRepository, libraryPreferences, progressChangeNotifier, mediaRepository, playbackSynchronizationService)`:
    - `fun observeBookState(bookId: String): Flow<BookActionState>`
    - `suspend fun applyProgressMark(bookIds: List<String>, isFinished: Boolean)` (also callable from `viewModelScope` methods below)
    - `fun markBookCompleted(target)`, `markBookNew(target)`, `markSeriesCompleted(target)`, `markSeriesNew(target)`, `downloadBook(target)`, `removeDownload(bookId)`, `downloadSeries(target)`, `removeSeriesDownloads(target)`, `suspend fun resolveSeriesId(seriesName: String): String?`, `suspend fun seriesBooks(target: SeriesActionTarget): List<Book>`
  - `@Composable fun BookActionSheet(target: BookActionTarget, state: BookActionState, isForceCache: Boolean = false, onDismissRequest: () -> Unit, onMarkCompleted: () -> Unit = {}, onMarkNew: () -> Unit = {}, onDownload: () -> Unit = {}, onPauseDownload: () -> Unit = {}, onResumeDownload: () -> Unit = {}, onStopDownload: () -> Unit = {}, onRemoveDownload: () -> Unit = {}, onRetryDownload: () -> Unit = {}, onOpenSeries: (() -> Unit)? = null)`
  - `@Composable fun SeriesActionSheet(target: SeriesActionTarget, isForceCache: Boolean = false, onDismissRequest: () -> Unit, onOpenSeries: () -> Unit = {}, onDownloadSeries: () -> Unit = {}, onPauseDownloads: () -> Unit = {}, onResumeDownloads: () -> Unit = {}, onStopDownloads: () -> Unit = {}, onRemoveDownloads: () -> Unit = {}, onMarkCompleted: () -> Unit = {}, onMarkNew: () -> Unit = {})`

- [ ] **Step 1: Write failing tests**

`ContentActionsViewModelTest.kt`:

```kotlin
package org.grakovne.lissen.viewmodel

import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.cache.persistent.ContentCachingManager
import org.grakovne.lissen.content.cache.persistent.DownloadQueueController
import org.grakovne.lissen.content.cache.persistent.LocalCacheRepository
import org.grakovne.lissen.content.cache.persistent.api.CatalogRepository
import org.grakovne.lissen.content.cache.persistent.api.DownloadQueueRepository
import org.grakovne.lissen.content.cache.persistent.api.PendingActionRepository
import org.grakovne.lissen.content.outbox.ProgressChangeNotifier
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.BookActionTarget
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.ProgressUpdatePayload
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.grakovne.lissen.playback.MediaRepository
import org.grakovne.lissen.playback.service.PlaybackSynchronizationService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class ContentActionsViewModelTest {
  private val testDispatcher = UnconfinedTestDispatcher()
  private val mediaChannel = mockk<LissenMediaProvider>(relaxed = true)
  private val localCacheRepository = mockk<LocalCacheRepository>(relaxed = true)
  private val downloadQueueController = mockk<DownloadQueueController>(relaxed = true)
  private val downloadQueueRepository = mockk<DownloadQueueRepository>(relaxed = true)
  private val pendingActionRepository = mockk<PendingActionRepository>(relaxed = true)
  private val catalogRepository = mockk<CatalogRepository>(relaxed = true)
  private val libraryPreferences = mockk<LibraryPreferences>(relaxed = true)
  private val progressChangeNotifier = mockk<ProgressChangeNotifier>(relaxed = true)
  private val mediaRepository = mockk<MediaRepository>(relaxed = true)
  private val playbackSynchronizationService = mockk<PlaybackSynchronizationService>(relaxed = true)
  private val playingBook = MutableStateFlow<DetailedItem?>(null)

  private lateinit var viewModel: ContentActionsViewModel

  @BeforeEach
  fun setup() {
    Dispatchers.setMain(testDispatcher)
    every { mediaRepository.playingBook } returns playingBook
    every { downloadQueueRepository.observeAll() } returns flowOf(emptyList())
    viewModel =
      ContentActionsViewModel(
        mediaChannel = mediaChannel,
        localCacheRepository = localCacheRepository,
        downloadQueueController = downloadQueueController,
        downloadQueueRepository = downloadQueueRepository,
        pendingActionRepository = pendingActionRepository,
        catalogRepository = catalogRepository,
        libraryPreferences = libraryPreferences,
        progressChangeNotifier = progressChangeNotifier,
        mediaRepository = mediaRepository,
        playbackSynchronizationService = playbackSynchronizationService,
      )
  }

  @AfterEach
  fun teardown() {
    Dispatchers.resetMain()
  }

  @Test
  fun `applyProgressMark updates local progress, enqueues outbox and notifies`() =
    runTest {
      viewModel.applyProgressMark(listOf("b1"), isFinished = true)

      coVerify { localCacheRepository.applyMediaProgress(listOf("b1"), 0.0, true, any()) }
      coVerify { pendingActionRepository.enqueueProgressUpdates(listOf(ProgressUpdatePayload("b1", true, 0.0)), any()) }
      verify { progressChangeNotifier.notify(setOf("b1")) }
    }

  @Test
  fun `marking the playing book suspends sync and restarts playback`() =
    runTest {
      playingBook.value = detailedItem("b1")

      viewModel.applyProgressMark(listOf("b1"), isFinished = true)

      verify { playbackSynchronizationService.suspendSyncForExpirySeek() }
      verify { mediaRepository.restartFromBeginning() }
    }

  @Test
  fun `marking another book leaves playback untouched`() =
    runTest {
      playingBook.value = detailedItem("b2")

      viewModel.applyProgressMark(listOf("b1"), isFinished = false)

      verify(exactly = 0) { playbackSynchronizationService.suspendSyncForExpirySeek() }
      verify(exactly = 0) { mediaRepository.restartFromBeginning() }
    }

  @Test
  fun `downloadBook enqueues through the controller`() =
    runTest {
      viewModel.downloadBook(BookActionTarget(bookId = "b1", title = "Dune", libraryId = "lib-1", libraryType = LibraryType.LIBRARY))

      coVerify { downloadQueueController.enqueueBook(BookActionTarget(bookId = "b1", title = "Dune", libraryId = "lib-1", libraryType = LibraryType.LIBRARY)) }
    }
}
```

`BookActionSheetTest.kt`:

```kotlin
package org.grakovne.lissen.ui.screens.common

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.grakovne.lissen.content.cache.persistent.CacheState
import org.grakovne.lissen.domain.BookActionState
import org.grakovne.lissen.domain.BookActionTarget
import org.grakovne.lissen.domain.BookProgressState
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.DownloadQueueState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class BookActionSheetTest {
  @get:Rule val composeRule = createComposeRule()

  private val target = BookActionTarget("b1", "Dune", libraryId = "lib-1")

  private fun show(state: BookActionState, isForceCache: Boolean = false, callbacks: MutableMap<String, Int> = mutableMapOf()) {
    composeRule.setContent {
      BookActionSheet(
        target = target,
        state = state,
        isForceCache = isForceCache,
        onDismissRequest = {},
        onMarkCompleted = { callbacks.merge("completed", 1, Int::plus) },
        onMarkNew = { callbacks.merge("new", 1, Int::plus) },
        onDownload = { callbacks.merge("download", 1, Int::plus) },
        onPauseDownload = { callbacks.merge("pause", 1, Int::plus) },
        onResumeDownload = { callbacks.merge("resume", 1, Int::plus) },
        onStopDownload = { callbacks.merge("stop", 1, Int::plus) },
        onRemoveDownload = { callbacks.merge("remove", 1, Int::plus) },
        onRetryDownload = { callbacks.merge("retry", 1, Int::plus) },
        onOpenSeries = { callbacks.merge("series", 1, Int::plus) },
      )
    }
  }

  @Test
  fun notStartedBookShowsMarkCompletedAndDownload() {
    show(BookActionState(progressState = BookProgressState.NotStarted))
    composeRule.onNodeWithTag("actionMarkCompleted").assertExists()
    composeRule.onNodeWithTag("actionMarkNew").assertDoesNotExist()
    composeRule.onNodeWithTag("actionDownload").assertExists()
  }

  @Test
  fun pausedDownloadShowsResumeStopRemove() {
    show(BookActionState(downloadState = CacheState(CacheStatus.Paused, 0.4), queueState = DownloadQueueState.PAUSED))
    composeRule.onNodeWithTag("actionResumeDownload").assertExists()
    composeRule.onNodeWithTag("actionStopDownload").assertExists()
    composeRule.onNodeWithTag("actionPauseDownload").assertDoesNotExist()
  }

  @Test
  fun forceCacheHidesDownloadActions() {
    show(BookActionState(progressState = BookProgressState.NotStarted), isForceCache = true)
    composeRule.onNodeWithTag("actionDownload").assertDoesNotExist()
    composeRule.onNodeWithTag("actionMarkCompleted").assertExists()
  }

  @Test
  fun errorDownloadShowsRetry() {
    show(BookActionState(downloadState = CacheState(CacheStatus.Error, message = "HTTP 500")))
    composeRule.onNodeWithTag("actionRetryDownload").assertExists()
  }

  @Test
  fun actionClickCallsCallback() {
    val callbacks = mutableMapOf<String, Int>()
    show(BookActionState(progressState = BookProgressState.InProgress(40)), callbacks = callbacks)
    composeRule.onNodeWithTag("actionMarkCompleted").performClick()
    assertEquals(1, callbacks["completed"])
  }
}
```

`SeriesActionSheetTest.kt` (same pattern): `seriesActionsAreShown`, `confirmationIsRequiredForMarkCompleted`, `confirmationIsRequiredForRemoveDownloads`, `confirmCallsCallback`, `dismissDoesNotCallCallback`.

- [ ] **Step 2: Run tests and watch them fail**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.viewmodel.ContentActionsViewModelTest" 2>&1 | tail -c 4000`
Expected: compilation failure for missing `ContentActionsViewModel` / `DownloadQueueController` / targets.

- [ ] **Step 3: Implement**

- `domain/ContentActionTargets.kt`: the three data classes (annotate `@Keep`).
- `DownloadQueueController`:
  - `enqueueBook(target)`: `queue.enqueueBook(itemId = target.bookId, title = target.title, libraryId = target.libraryId, libraryType = target.libraryType, seriesId = target.seriesId, seriesTitle = target.seriesName)` then `startService(ContentCachingService.CACHE_ITEM_ACTION, target.bookId)`.
  - `enqueueSeries(target, books)`: `queue.enqueueSeries(...)` then start service when non-empty.
  - `pause`/`resume`/`stop`/`retry`: call the matching repository method and send `ContentCachingService.ACTION_PAUSE_DOWNLOADS` / `ACTION_RESUME_DOWNLOADS` / `ACTION_DELETE_DOWNLOADS` / `ACTION_RETRY_DOWNLOADS` with `EXTRA_ITEM_ID`.
  - `remove(itemId)`: `queue.stop(itemId)`, send `ACTION_DELETE_DOWNLOADS`, then `contentCachingManager.dropCache(itemId)`.
  - Series variants loop/query queue rows of the series and reuse the above; `removeSeries` first fetches series books to drop cache for every downloaded one (use `queue.fetchBySeries(seriesId)` plus target book ids).
  - `startService(action, itemId)`: build `Intent(context, ContentCachingService::class.java).setAction(action)` (plus `EXTRA_ITEM_ID`) and call `ContentCachingService.requestStart(context, intent)`; if false, log with Timber and leave rows persisted.
- `ContentActionsViewModel`:
  - Constructor deps as above, **plus** `downloadQueueRepository: DownloadQueueRepository` (used for `observeAll()`).
  - `observeBookProgressState`: internal load from `localCacheRepository.fetchBookProgressMap(listOf(bookId))` + `catalogRepository.fetchDurations(listOf(bookId))`; expose `suspend fun bookActionState(bookId: String): BookActionState` and `fun observeBookState(bookId): Flow<BookActionState>` = `merge(flowOf(Unit), progressChangeNotifier.changes.map { Unit }, downloadQueueRepository.observeAll().map { Unit }).map { bookActionState(bookId) }`. Include `pendingSync` from `pendingActionRepository.observeCount("progress:$bookId").first() > 0` (or `fetchAll`). Tests only assert actions.
  - `applyProgressMark(bookIds, isFinished)`:
    1. *(Requires Wave 2C / Task 22 first.)* If `mediaRepository.playingBook.value?.id in bookIds`, call `playbackSynchronizationService.resetForManualMark(bookId)` **before** Room write.
    2. In **one** Room `withTransaction`: upsert `media_progress` (`currentTime = 0.0`, `isFinished = isFinished`, `lastUpdate = now`) + `PROGRESS_UPDATE` outbox rows (omitting `currentTime` when `isFinished = true`; mark new prefers `DELETE /api/me/progress/{id}`, else `isFinished = false` or `currentTime = 0.0, progress = 0.0`) + delete pending `OFFLINE_SESSION` rows for `bookIds`; call `requestDrain()` outside lock.
    3. Call `mediaRepository.restartFromBeginning(isFinished)` if the playing book is marked.
    4. Emit `progressChangeNotifier.notify(bookIds.toSet())`. Use collapsed `DownloadCoordinator` (not `DownloadQueueController`); add defaults on `BookActionTarget`, `pause/resume/stop/retry` + `retrySync` + `isForceCache` + finished/downloaded/queued filter in `downloadSeries`, `Modifier.testTag("bookActionSheet")` / `testTag("seriesActionSheet")`, complete `SeriesActionSheetTest`, `flowOf`/`detailedItem` helpers, and `@OptIn(ExperimentalCoroutinesApi::class)`.
  - `markBookCompleted`/`markBookNew` → `viewModelScope.launch { applyProgressMark(listOf(target.bookId), true/false) }`.
  - `markSeriesCompleted`/`markSeriesNew` → resolve books (`target.bookIds.ifEmpty { seriesBooks(target).map { it.id } }`), then `applyProgressMark(ids, ...)`.
  - `seriesBooks(target)`: `mediaChannel.fetchSeriesItems(libraryId, seriesId, libraryType, includeFinished = true)` or `catalogRepository.fetchSeriesBooks(seriesId)` fallback; default library from preferences.
  - `downloadBook`, `downloadSeries` → `downloadQueueController` inside `viewModelScope.launch`.
  - `resolveSeriesId(seriesName)`: `catalogRepository.findSeriesIdByName(libraryId, seriesName)` with preferred library.
- Action sheets: `LissenModalBottomSheet(onDismissRequest = onDismissRequest, containerColor = colorScheme.surface)` with a title row (`target.title`/`target.seriesName`), `SettingsSheetRows`-style rows (reuse `AdvancedSettingsSimpleItemComposable` or plain `Text` rows with `Modifier.testTag(...)`), and `ConfirmationBottomSheetComposable` for the 3 series-wide confirmations (`actionConfirmMarkSeriesCompleted`, `actionConfirmMarkSeriesNew`, `actionConfirmRemoveSeriesDownloads`). Tags exactly as listed in the File Map/test.

- [ ] **Step 4: Run tests and watch them pass**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.viewmodel.ContentActionsViewModelTest" 2>&1 | tail -c 4000` → `BUILD SUCCESSFUL`.
Then assemble androidTest APKs (`./gradlew $GRADLE_OFFLINE_FLAGS -Pksp.incremental=false :app:assembleDebug :app:assembleDebugAndroidTest 2>&1 | tail -c 4000`), clear KSP caches if needed (`rm -rf app/build/kspCaches/debugAndroidTest app/build/generated/ksp/debugAndroidTest`), and run:
`UI_SHARD=compose COMPOSE_CLASSES="org.grakovne.lissen.ui.screens.common.BookActionSheetTest,org.grakovne.lissen.ui.screens.common.SeriesActionSheetTest" UI_MIN_TESTS=1 UI_MIN_COMPOSE_PNGS=0 bash scripts/ui_emulator_check.sh --skip-build` → all tests pass.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/domain/ContentActionTargets.kt app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/DownloadQueueController.kt app/src/main/kotlin/org/grakovne/lissen/viewmodel/ContentActionsViewModel.kt app/src/main/kotlin/org/grakovne/lissen/ui/screens/common/BookActionSheet.kt app/src/main/kotlin/org/grakovne/lissen/ui/screens/common/SeriesActionSheet.kt app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/ContentCachingService.kt app/src/test/kotlin/org/grakovne/lissen/viewmodel/ContentActionsViewModelTest.kt app/src/androidTest/kotlin/org/grakovne/lissen/ui/screens/common/BookActionSheetTest.kt app/src/androidTest/kotlin/org/grakovne/lissen/ui/screens/common/SeriesActionSheetTest.kt
git commit -m "feat(actions): add book and series action sheets"
```

---

### Task 17: Series screen UI

> **v2 note (F10/F23):** Pass `seriesId` into `SeriesScreenContent`/`SeriesHeaderComposable`, add distinct header title test tag (fixing duplicate match with `TopAppBar`), add `ON_RESUME` `LifecycleEventObserver`, back fallback to `showLibrary(clearHistory = true)`, pass `isForceCache` to sheets, reuse `internal SeriesSequenceLabel`, add missing `SeriesScreenTest` assertions (loading, author/summary, sequence ordering, download badge, retry, catalogue-on-network-failure), and register `ROUTE_SERIES_PATTERN` in `AppNavHost.kt` in **Wave 4.5**.

**Files:**
- Create: `app/src/main/kotlin/org/grakovne/lissen/ui/screens/series/SeriesScreen.kt`, `ui/screens/series/composables/SeriesHeaderComposable.kt`, `ui/screens/series/composables/SeriesBookRowComposable.kt`
- Test: `app/src/androidTest/kotlin/org/grakovne/lissen/ui/screens/series/SeriesScreenTest.kt` (new)

**Interfaces:**
- Consumes: `SeriesViewModel` (Task 15), `ContentActionsViewModel` (Task 16), `BookActionSheet`/`SeriesActionSheet` (Task 16), `AppNavigationService.showSeries/showPlayer` (Task 14), `GroupCoverStack`, `AsyncShimmeringImage`, `BookCoverKey`, `LibraryItemCoverSize`.
- Produces:
  - `@Composable fun SeriesScreen(navController: AppNavigationService, imageLoader: ImageLoader, seriesId: String, seriesName: String, libraryId: String?, libraryType: LibraryType?, viewModel: SeriesViewModel = hiltViewModel(), actionsViewModel: ContentActionsViewModel = hiltViewModel())`
  - `@Composable fun SeriesScreenContent(state: SeriesUiState, imageLoader: ImageLoader, onBack: () -> Unit, onRetry: () -> Unit, onBookClick: (Book) -> Unit, onBookLongClick: (Book) -> Unit, onSeriesLongClick: () -> Unit, onSeriesActionsClick: () -> Unit, modifier: Modifier = Modifier)`
  - Test tags: `seriesScreen`, `seriesBackButton`, `seriesHeader`, `seriesActionsButton`, `seriesBookList`, `seriesBook_<id>`, `seriesBookState_<id>`, `seriesErrorRetry`.

- [ ] **Step 1: Write the failing test**

```kotlin
package org.grakovne.lissen.ui.screens.series

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.BookProgressState
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.content.cache.persistent.CacheState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SeriesScreenTest {
  @get:Rule val composeRule = createComposeRule()
  private val context = ApplicationProvider.getApplicationContext<Context>()
  private val imageLoader = ImageLoader.Builder(context).build()

  private fun bookUi(id: String, title: String, state: BookProgressState) =
    SeriesBookUi(
      book = Book(id, null, "Saga #1", title, "Author"),
      sequence = "1",
      progressState = state,
      progress = 0.4,
      isDownloaded = false,
      downloadState = CacheState(CacheStatus.Idle),
    )

  private fun show(
    state: SeriesUiState,
    onBookClick: (Book) -> Unit = {},
    onBookLongClick: (Book) -> Unit = {},
    onSeriesLongClick: () -> Unit = {},
    onSeriesActionsClick: () -> Unit = {},
  ) {
    composeRule.setContent {
      SeriesScreenContent(
        state = state,
        imageLoader = imageLoader,
        onBack = {},
        onRetry = {},
        onBookClick = onBookClick,
        onBookLongClick = onBookLongClick,
        onSeriesLongClick = onSeriesLongClick,
        onSeriesActionsClick = onSeriesActionsClick,
      )
    }
  }

  @Test
  fun rendersHeaderAndBookStates() {
    show(
      SeriesUiState(
        loading = false,
        title = "Saga",
        books =
          listOf(
            bookUi("b1", "Book One", BookProgressState.Finished),
            bookUi("b2", "Book Two", BookProgressState.InProgress(40)),
            bookUi("b3", "Book Three", BookProgressState.NotStarted),
          ),
      ),
    )

    composeRule.onNodeWithText("Saga").assertIsDisplayed()
    composeRule.onNodeWithTag("seriesBook_b1").assertIsDisplayed()
    composeRule.onNodeWithText("Finished").assertIsDisplayed()
    composeRule.onNodeWithText("40%").assertIsDisplayed()
    composeRule.onNodeWithText("Not started").assertIsDisplayed()
  }

  @Test
  fun tappingABookCallsOnBookClick() {
    var clicked: String? = null
    show(SeriesUiState(loading = false, title = "Saga", books = listOf(bookUi("b1", "Book One", BookProgressState.NotStarted))), onBookClick = { clicked = it.id })

    composeRule.onNodeWithTag("seriesBook_b1").performClick()

    assertEquals("b1", clicked)
  }

  @Test
  fun longPressingABookCallsOnBookLongClick() {
    var longClicked: String? = null
    show(SeriesUiState(loading = false, title = "Saga", books = listOf(bookUi("b1", "Book One", BookProgressState.NotStarted))), onBookLongClick = { longClicked = it.id })

    composeRule.onNodeWithTag("seriesBook_b1").performTouchInput { longClick() }

    assertEquals("b1", longClicked)
  }

  @Test
  fun longPressingTheHeaderCallsOnSeriesLongClick() {
    var calls = 0
    show(SeriesUiState(loading = false, title = "Saga", books = listOf(bookUi("b1", "Book One", BookProgressState.NotStarted))), onSeriesLongClick = { calls++ })

    composeRule.onNodeWithTag("seriesHeader").performTouchInput { longClick() }

    assertEquals(1, calls)
  }

  @Test
  fun overflowButtonCallsOnSeriesActionsClick() {
    var calls = 0
    show(SeriesUiState(loading = false, title = "Saga"), onSeriesActionsClick = { calls++ })

    composeRule.onNodeWithTag("seriesActionsButton").performClick()

    assertEquals(1, calls)
  }

  @Test
  fun errorShowsRetry() {
    show(SeriesUiState(loading = false, title = "Saga", error = true))

    composeRule.onNodeWithTag("seriesErrorRetry").assertIsDisplayed()
  }
}
```

- [ ] **Step 2: Run test and watch it fail**

Run: assemble debug + androidTest APKs and run `UI_SHARD=compose COMPOSE_CLASSES="org.grakovne.lissen.ui.screens.series.SeriesScreenTest" UI_MIN_TESTS=1 UI_MIN_COMPOSE_PNGS=0 bash scripts/ui_emulator_check.sh --skip-build`
Expected: compilation failure for missing `SeriesScreenContent`.

- [ ] **Step 3: Implement**

- `SeriesScreenContent`:
  - `Scaffold` with `modifier = Modifier.testTag("seriesScreen").systemBarsPadding()`;
  - `TopAppBar` with back `IconButton` (`testTag("seriesBackButton")`), title `state.title` (fallback `stringResource(R.string.series_screen_title)`), actions `IconButton(Icons.Outlined.MoreVert, testTag("seriesActionsButton"))`;
  - body: if `state.error` show message + `Button`/clickable text `stringResource(R.string.series_loading_error)` with `testTag("seriesErrorRetry")`; if `state.loading && state.books.isEmpty()` show a centered `CircularProgressIndicator`; if `state.books.isEmpty()` show `stringResource(R.string.series_empty)`; else `LazyColumn(modifier = Modifier.testTag("seriesBookList"))` with `SeriesHeaderComposable` (item 0, `testTag("seriesHeader")`, combinedClickable long-press → `onSeriesLongClick`) + `items(state.books, key = { it.book.id }) { SeriesBookRowComposable(...) }`.
- `SeriesHeaderComposable`: `GroupCoverStack(groupId = seriesId, coverItemIds = coverItemIds, imageLoader, modifier = Modifier.size(72.dp))`, title, author, summary `pluralStringResource(R.plurals.series_books_count, count, count)` and `stringResource(R.string.series_progress_summary, finishedCount, totalCount)`.
- `SeriesBookRowComposable`: `Row` with `testTag("seriesBook_${book.id}")`, `combinedClickable(onClick, onLongClick)`, `SeriesSequenceLabel` (module-level copy of `SeriesSequenceLabel` from `SeriesComposable.kt` or make that composable public and import it), `AsyncShimmeringImage(BookCoverKey(book.id))` 64 dp, title, author, state text (`Finished`/`"${percentage}%"`/`Not started`) with `testTag("seriesBookState_${book.id}")`, plus a thin progress bar for `InProgress` and a download badge icon when `isDownloaded || downloadState.status !is CacheStatus.Idle`.
- `SeriesScreen` stateful wrapper:
  - `LaunchedEffect(seriesId, libraryId) { viewModel.open(seriesId, seriesName, libraryId, libraryType) }`;
  - collects `viewModel.state`; holds `bookActionTarget: BookActionTarget?` and `seriesActionTarget: SeriesActionTarget?`;
  - `onBookClick = { navController.showPlayer(it.id, it.title, it.subtitle, replacePlayer = true) }`;
  - renders `BookActionSheet` / `SeriesActionSheet` when targets are set; book state from `actionsViewModel.observeBookState(target.bookId).collectAsState(initial = BookActionState())`; series action callbacks delegate to `actionsViewModel` and dismiss;
  - book target built from `BookActionTarget(bookId, title, author, libraryId, libraryType, seriesId, seriesName = state.title, seriesSequence = sequence)`.
- `AppNavHost` from Task 14 now resolves and passes the args.

- [ ] **Step 4: Run test and watch it pass**

Run the emulator command from Step 2; Expected: all 6 tests pass.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/ui/screens/series app/src/androidTest/kotlin/org/grakovne/lissen/ui/screens/series/SeriesScreenTest.kt
git commit -m "feat(series): add the series book list screen"
```

---

### Task 18: Series links on Listening now, Info sheet and finished suggestion

> **v2 note (F23):** Wrap `SeriesLinksComposable` in `if (libraryType == LibraryType.LIBRARY)` in both `TrackDetailsComposable` and `PlayerArtworkAndControlsWide` + add podcast assertion.

**Files:**
- Create: `app/src/main/kotlin/org/grakovne/lissen/ui/screens/player/composable/SeriesLinksComposable.kt`
- Modify: `app/src/main/kotlin/org/grakovne/lissen/ui/screens/player/composable/TrackDetailsComposable.kt`, `app/src/main/kotlin/org/grakovne/lissen/ui/screens/player/PlayerScreen.kt` (`PlayerArtworkAndControlsWide`, `onSeeAll`), `app/src/main/kotlin/org/grakovne/lissen/ui/screens/player/composable/MediaDetailComposable.kt`
- Test: `app/src/test/kotlin/org/grakovne/lissen/ui/screens/player/composable/SeriesLinksTest.kt` (new), `app/src/androidTest/kotlin/org/grakovne/lissen/ui/screens/player/composable/MediaDetailComposableTest.kt` (new)

**Interfaces:**
- Produces:
  - `data class SeriesLink(val id: String?, val label: String)`
  - `fun seriesLinks(series: List<BookSeries>): List<SeriesLink>`
  - `@Composable fun SeriesLinksComposable(series: List<BookSeries>, onSeriesClick: (SeriesLink) -> Unit, modifier: Modifier = Modifier)` rendering each link with `testTag("playerSeriesLink_<index>")`, hidden when no non-blank series.

- [ ] **Step 1: Write failing tests**

`SeriesLinksTest.kt`:

```kotlin
package org.grakovne.lissen.ui.screens.player.composable

import org.grakovne.lissen.domain.BookSeries
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SeriesLinksTest {
  @Test
  fun `labels include the sequence when present`() {
    assertEquals(
      listOf(SeriesLink("s1", "Dune #2"), SeriesLink("s2", "Other")),
      seriesLinks(listOf(BookSeries("2", "Dune", "s1"), BookSeries(null, "Other", "s2"))),
    )
  }

  @Test
  fun `blank names are dropped and blank ids become null`() {
    assertEquals(listOf(SeriesLink(null, "Dune #1")), seriesLinks(listOf(BookSeries("1", "Dune", " "), BookSeries(null, "  "))))
  }

  @Test
  fun `no series gives no links`() {
    assertTrue(seriesLinks(emptyList()).isEmpty())
  }
}
```

`MediaDetailComposableTest.kt`:

```kotlin
package org.grakovne.lissen.ui.screens.player.composable

import kotlinx.coroutines.flow.MutableStateFlow
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.grakovne.lissen.domain.BookSeries
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.ui.navigation.AppNavigationService
import org.grakovne.lissen.viewmodel.PlayerViewModel
import org.junit.Rule
import org.junit.Test

class MediaDetailComposableTest {
  @get:Rule val composeRule = createComposeRule()
  private val navController = mockk<AppNavigationService>(relaxed = true)
  private val viewModel = mockk<PlayerViewModel>(relaxed = true) {
    every { totalPosition } returns MutableStateFlow(0.0)
  }

  private fun book(series: List<BookSeries>) =
    DetailedItem(
      id = "b1",
      title = "Book",
      subtitle = null,
      author = "Author",
      narrator = null,
      publisher = null,
      series = series,
      year = null,
      abstract = null,
      files = emptyList(),
      chapters = emptyList(),
      progress = null,
      libraryId = "lib-1",
      libraryType = LibraryType.LIBRARY,
      localProvided = false,
      createdAt = 0L,
      updatedAt = 0L,
    )

  private fun show(series: List<BookSeries>, libraryType: LibraryType = LibraryType.LIBRARY) {
    composeRule.setContent {
      MediaDetailComposable(playingBook = book(series), onDismissRequest = {}, playingViewModel = viewModel, libraryType = libraryType, navController = navController)
    }
  }

  @Test
  fun seriesLinkOpensSeriesScreen() {
    show(listOf(BookSeries("2", "Dune", "ser-1")))
    composeRule.onNodeWithTag("linkedSearchSeries").performClick()
    verify { navController.showSeries("ser-1", "Dune", "lib-1", LibraryType.LIBRARY) }
  }

  @Test
  fun seriesWithoutIdFallsBackToLinkedSearch() {
    show(listOf(BookSeries("2", "Dune", null)))
    composeRule.onNodeWithTag("linkedSearchSeries").performClick()
    verify { navController.showLinkedSearch("Dune") }
  }

  @Test
  fun podcastHidesSeriesLinks() {
    show(listOf(BookSeries("2", "Dune", "ser-1")), LibraryType.PODCAST)
    composeRule.onNodeWithTag("linkedSearchSeries").assertDoesNotExist()
  }
}
```

- [ ] **Step 2: Run tests and watch them fail**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.ui.screens.player.composable.SeriesLinksTest" 2>&1 | tail -c 4000`
Expected: compilation failure for missing `SeriesLink`/`seriesLinks`.

- [ ] **Step 3: Implement**

- `SeriesLinksComposable.kt`: `seriesLinks(series)` filters `name.isNotBlank()`, pairs `label = name + (" #" + serialNumber if non-blank)`, `id = series.id?.takeIf { it.isNotBlank() }`; renders vertically with `Text` and `Modifier.testTag("playerSeriesLink_$index").clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { onSeriesClick(link) }`.
- `TrackDetailsComposable`: after subtitle (and its spacer) and before chapter number, render:
  ```kotlin
  SeriesLinksComposable(
    series = book?.series.orEmpty(),
    onSeriesClick = { link ->
      book?.let { b ->
        link.id?.let { navController.showSeries(it, link.label.substringBefore(" #"), b.libraryId, b.libraryType) }
          ?: navController.showLinkedSearch(link.label.substringBefore(" #"))
      }
    },
  )
  ```
  (`TrackDetailsComposable` needs `navController: AppNavigationService` added as a parameter; update the call in `PlayerScreen.PlayerArtworkAndControls` to pass it.)
- `PlayerArtworkAndControlsWide`: render the same block after the title and before the chapter number; add `navController` parameter and pass from `PlayerScreen`.
- `MediaDetailComposable`: wrap the existing `seriesItems.forEach` in `if (libraryType == LibraryType.LIBRARY)`; change click to `series.id?.takeIf { it.isNotBlank() }?.let { navController.showSeries(it, series.name, playingBook.libraryId, playingBook.libraryType) } ?: navController.showLinkedSearch(series.name)`. Keep `testTag("linkedSearchSeries")`.
- `PlayerScreen` finished suggestion `onSeeAll`: for `FinishedSuggestionSource.SERIES` resolve the first non-blank `book.series` entry with an id; if present call `navController.showSeries(id, name, book.libraryId, book.libraryType)`, else keep `showLinkedSearch(book.seriesName())`.

- [ ] **Step 4: Run tests and watch them pass**

Run the JVM test command from Step 2 → `BUILD SUCCESSFUL`; assemble and run `MediaDetailComposableTest` through the emulator script → all pass.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/ui/screens/player app/src/test/kotlin/org/grakovne/lissen/ui/screens/player/composable/SeriesLinksTest.kt app/src/androidTest/kotlin/org/grakovne/lissen/ui/screens/player/composable/MediaDetailComposableTest.kt
git commit -m "feat(player): link to the series book list from Listening now and the info sheet"
```

---

### Task 19: Continue-listening provider, local derivation and LibraryViewModel state

> **v2 note (F23):** Pass `forceCache` into `LocalCacheRepository.fetchContinueListening(libraryId, forceCache)` so `forceCache = true` uses ONLY downloaded books; collect `ProgressChangeNotifier` in `LibraryViewModel`; stub `localCacheRepository.fetchRecentListenedBooks` in `LissenMediaProviderTest`.

**Files:**
- Modify: `app/src/main/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/AudiobookshelfChannel.kt` (implement `fetchContinueListening`), `app/src/main/kotlin/org/grakovne/lissen/content/LissenMediaProvider.kt` (`fetchContinueListening`, `fetchRecentListenedBooks` unchanged), `app/src/main/kotlin/org/grakovne/lissen/viewmodel/LibraryViewModel.kt`, `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/LocalCacheRepository.kt` (`fetchContinueListening`), `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/dao/CachedBookDao.kt` (filter recent in-progress query), `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/api/CachedBookRepository.kt` (`fetchRecentBooks` filter)
- Test: `app/src/test/kotlin/org/grakovne/lissen/viewmodel/LibraryViewModelTest.kt` (update), `app/src/test/kotlin/org/grakovne/lissen/content/LissenMediaProviderTest.kt` (extend), `app/src/test/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/AudiobookshelfChannelContinueListeningTest.kt` (new), `app/src/androidTest/kotlin/org/grakovne/lissen/ui/screens/library/LibraryGridScreenTest.kt` (update stub)

**Interfaces:**
- Produces:
  - `AudiobookshelfChannel.fetchContinueListening(libraryId): OperationResult<ContinueListening>`
  - `LissenMediaProvider.fetchContinueListening(libraryId): OperationResult<ContinueListening>`
  - `LocalCacheRepository.fetchContinueListening(libraryId): OperationResult<ContinueListening>`
  - `LibraryViewModel.continueListening: StateFlow<ContinueListening>` (replaces `recentBooks`)

- [ ] **Step 1: Write failing tests**

Update `LibraryViewModelTest.RecentListening` (`:128-214`) to use `fetchContinueListening`:

```kotlin
  @Test
  fun `fetchRecentListening updates continueListening on success`() =
    runTest {
      every { preferences.getPreferredLibrary() } returns library
      val feed = ContinueListening(books = listOf(RecentBook("1", "Title", null, null, 50, 1000L)))
      coEvery { mediaChannel.fetchContinueListening("lib-1") } returns OperationResult.Success(feed)

      viewModel.fetchRecentListening()

      assertEquals(feed, viewModel.continueListening.value)
      assertFalse(viewModel.recentBookUpdating.value == true)
    }

  @Test
  fun `fetchRecentListening keeps the previous state on failure`() =
    runTest {
      every { preferences.getPreferredLibrary() } returns library
      val feed = ContinueListening(books = listOf(RecentBook("1", "Title", null, null, 50, 1000L)))
      coEvery { mediaChannel.fetchContinueListening("lib-1") } returns OperationResult.Success(feed)
      viewModel.fetchRecentListening()
      coEvery { mediaChannel.fetchContinueListening("lib-1") } returns OperationResult.Error(OperationError.NetworkError)

      viewModel.fetchRecentListening()

      assertEquals(feed, viewModel.continueListening.value)
      assertFalse(viewModel.recentBookUpdating.value == true)
    }
```

(Keep the existing no-preferred-library, in-flight and cancellation tests with `fetchContinueListening`.)

Add to `LissenMediaProviderTest`:

```kotlin
  @Nested
  inner class FetchContinueListening {
    @Test
    fun `force cache uses the local repository`() =
      runBlocking {
        every { preferences.isForceCache() } returns true
        val local = ContinueListening(books = listOf(recent("b1")))
        coEvery { localCacheRepository.fetchContinueListening("l1") } returns OperationResult.Success(local)

        assertEquals(OperationResult.Success(local), provider.fetchContinueListening("l1"))
        coVerify(exactly = 0) { mediaChannel.fetchContinueListening(any()) }
      }

    @Test
    fun `remote success is returned`() =
      runBlocking {
        every { preferences.isForceCache() } returns false
        val feed = ContinueListening(series = listOf(SeriesInProgress("s1", "Dune", "1", recent("b1"), SeriesInProgressKind.CURRENT)))
        coEvery { mediaChannel.fetchContinueListening("l1") } returns OperationResult.Success(feed)

        assertEquals(OperationResult.Success(feed), provider.fetchContinueListening("l1"))
      }

    @Test
    fun `network failure falls back to the local repository when non-empty`() =
      runBlocking {
        every { preferences.isForceCache() } returns false
        val local = ContinueListening(books = listOf(recent("b1")))
        coEvery { mediaChannel.fetchContinueListening("l1") } returns OperationResult.Error(OperationError.NetworkError)
        coEvery { localCacheRepository.fetchContinueListening("l1") } returns OperationResult.Success(local)

        assertEquals(OperationResult.Success(local), provider.fetchContinueListening("l1"))
      }

    @Test
    fun `network failure keeps the error when nothing is cached locally`() =
      runBlocking {
        every { preferences.isForceCache() } returns false
        coEvery { mediaChannel.fetchContinueListening("l1") } returns OperationResult.Error(OperationError.NetworkError)
        coEvery { localCacheRepository.fetchContinueListening("l1") } returns OperationResult.Success(ContinueListening())

        assertEquals(OperationResult.Error(OperationError.NetworkError), provider.fetchContinueListening("l1"))
      }
  }
```

(`recent(id)` helper returns `RecentBook(id, "Title", null, "Author", 50, 1000L)`.)

Add `AudiobookshelfChannelContinueListeningTest` (construct `LibraryAudiobookshelfChannel` with mocked repository returning a `UserResponse` and personalized feed with a continue-listening item carrying `seriesName = "Saga #2"` and a continue-series item, assert `fetchContinueListening` result; use the existing test constructor pattern from `LibraryAudiobookshelfChannelTest`).

- [ ] **Step 2: Run tests and watch them fail**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.viewmodel.LibraryViewModelTest" --tests "org.grakovne.lissen.content.LissenMediaProviderTest" --tests "org.grakovne.lissen.channel.audiobookshelf.common.AudiobookshelfChannelContinueListeningTest" 2>&1 | tail -c 4000`
Expected: compilation failures for missing `continueListening`, `fetchContinueListening`.

- [ ] **Step 3: Implement**

- `AudiobookshelfChannel.fetchContinueListening`: same as `fetchRecentListenedBooks` (concurrent `fetchUserInfoResponse` progress map + `fetchPersonalizedFeed(libraryId)`) but maps with `recentBookResponseConverter.applyContinueListening(feed, progressMap)`.
- `MediaChannel.fetchContinueListening(libraryId)` default:
  `fetchRecentListenedBooks(libraryId).map { ContinueListening(books = it) }` (keeps podcasts working).
- `AudiobookshelfChannel.fetchContinueListening`: `fetchRecentListenedBooks`'s concurrent progress/feed logic mapped with `applyContinueListening`.
- `LissenMediaProvider` constructor gains `catalogRepository: CatalogRepository` (used by the offline fallbacks in Task 31 and by `invalidateProgressCache` later). `fetchContinueListening(libraryId)`:
  - `forceCache` → `localCacheRepository.fetchContinueListening(libraryId)`;
  - else `providePreferredChannel().fetchContinueListening(libraryId)`; on success merge local optimistic progress into `ContinueListening.books` (reuse `mergeLocalRecentProgress` logic: compare `listenedLastUpdate` with local `media_progress.lastUpdate`; when local is newer use local `currentTime / duration * 100`) and return; on failure return `localCacheRepository.fetchContinueListening(libraryId)` if non-empty (`books` or `series`), else the original error.
  - Keep `fetchRecentListenedBooks` unchanged (shortcuts/Android Auto).
- `CachedBookDao.fetchRecentlyListenedCachedBooks`: add `AND media_progress.isFinished = 0 AND media_progress.currentTime > 0` to the `WHERE`.
- `CachedBookRepository.fetchRecentBooks`: unchanged mapping; now only in-progress rows are returned.
- `LocalCacheRepository` constructor gains `catalogRepository: CatalogRepository` (update `LocalCacheRepositoryTest`). `fetchContinueListening(libraryId)`:
  - books = `cachedBookRepository.fetchRecentBooks(libraryId)` (now filtered) with `seriesName` added (change `CachedBookEntityRecentConverter.apply` to also set `seriesName` from `entity.seriesJson` first entry `title #sequence`).
  - series = `catalogRepository.fetchSeriesInProgress(libraryId)` when it returns entries; otherwise derive from downloaded `detailed_books` via new `CachedBookRepository.fetchDownloadedSeriesProgress(libraryId)` using `detailed_books` + `media_progress` with the same CURRENT/NEXT rules, cap 10.
- `LibraryViewModel`: replace `_recentBooks`/`recentBooks` with `_continueListening`/`continueListening`; `fetchRecentListening()` calls `mediaChannel.fetchContinueListening(preferredLibrary)`; on success `_continueListening.value = it`; on failure keep old value; `finally` updating false (preserve existing behavior).
- Update `LibraryGridScreenTest` stub: `coEvery { media.fetchContinueListening("lib") } returns OperationResult.Success(ContinueListening())`.

- [ ] **Step 4: Run tests and watch them pass**

Run the command from Step 2; Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/AudiobookshelfChannel.kt app/src/main/kotlin/org/grakovne/lissen/content/LissenMediaProvider.kt app/src/main/kotlin/org/grakovne/lissen/viewmodel/LibraryViewModel.kt app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent app/src/test/kotlin/org/grakovne/lissen/viewmodel/LibraryViewModelTest.kt app/src/test/kotlin/org/grakovne/lissen/content/LissenMediaProviderTest.kt app/src/test/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/AudiobookshelfChannelContinueListeningTest.kt app/src/androidTest/kotlin/org/grakovne/lissen/ui/screens/library/LibraryGridScreenTest.kt
git commit -m "feat(continue-listening): fetch books and series in progress"
```

---

### Task 20: Two-section Continue listening UI and long-press carousel support

> **v2 note (F23):** Add `import org.junit.Assert.assertEquals` to `ContinueListeningComposableTest`, align `RecentBooksComposable.kt` vs `ContinueListeningComposable.kt` in `git add`, and assert book long-press, NEXT label, and progress-only-for-current.

**Files:**
- Modify: `app/src/main/kotlin/org/grakovne/lissen/ui/components/BookCoverCarousel.kt`, `app/src/main/kotlin/org/grakovne/lissen/ui/screens/library/composables/RecentBooksComposable.kt`, `app/src/main/kotlin/org/grakovne/lissen/ui/screens/library/LibraryScreen.kt`
- Test: `app/src/androidTest/kotlin/org/grakovne/lissen/ui/components/BookCoverCarouselTest.kt` (new), `app/src/androidTest/kotlin/org/grakovne/lissen/ui/screens/library/composables/ContinueListeningComposableTest.kt` (new)

**Interfaces:**
- Produces:
  - `BookCoverCarousel(..., onLongClick: ((CarouselBook) -> Unit)? = null, itemTestTagProvider: ((CarouselBook) -> String)? = null)` using `combinedClickable`
  - `@Composable fun ContinueListeningComposable(navController, continueListening: ContinueListening, imageLoader, libraryViewModel, modifier = Modifier, onBookLongClick: (RecentBook) -> Unit = {}, onSeriesLongClick: (SeriesInProgress) -> Unit = {})`
  - `@Composable fun ContinueListeningPlaceholderComposable(...)` (or reuse `RecentBooksPlaceholderComposable` twice)

- [ ] **Step 1: Write failing tests**

`BookCoverCarouselTest.kt`:

```kotlin
package org.grakovne.lissen.ui.components

import android.content.Context
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import org.grakovne.lissen.ui.components.BookCoverKey
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class BookCoverCarouselTest {
  @get:Rule val composeRule = createComposeRule()
  private val context = ApplicationProvider.getApplicationContext<Context>()
  private val imageLoader = ImageLoader.Builder(context).build()
  private val books = listOf(CarouselBook(id = "b1", coverModel = BookCoverKey("b1"), title = "One"), CarouselBook(id = "b2", coverModel = BookCoverKey("b2"), title = "Two"))

  @Test
  fun longPressInvokesCallbackForThePressedItem() {
    var pressed: String? = null
    composeRule.setContent {
      BookCoverCarousel(books = books, imageLoader = imageLoader, onClick = {}, onLongClick = { pressed = it.id }, itemTestTagProvider = { "carousel_${it.id}" })
    }

    composeRule.onNodeWithTag("carousel_b2").performTouchInput { longClick() }

    assertEquals("b2", pressed)
  }

  @Test
  fun clickStillInvokesOnClick() {
    var clicked: String? = null
    composeRule.setContent {
      BookCoverCarousel(books = books, imageLoader = imageLoader, onClick = { clicked = it.id }, itemTestTagProvider = { "carousel_${it.id}" })
    }

    composeRule.onNodeWithTag("carousel_b1").performClick()

    assertEquals("b1", clicked)
  }
}
```

`ContinueListeningComposableTest.kt`:

```kotlin
package org.grakovne.lissen.ui.screens.library.composables

import android.content.Context
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.grakovne.lissen.domain.ContinueListening
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.RecentBook
import org.grakovne.lissen.domain.SeriesInProgress
import org.grakovne.lissen.domain.SeriesInProgressKind
import org.grakovne.lissen.ui.navigation.AppNavigationService
import org.grakovne.lissen.viewmodel.LibraryViewModel
import org.junit.Rule
import org.junit.Test

class ContinueListeningComposableTest {
  @get:Rule val composeRule = createComposeRule()
  private val context = ApplicationProvider.getApplicationContext<Context>()
  private val imageLoader = ImageLoader.Builder(context).build()
  private val navController = mockk<AppNavigationService>(relaxed = true)
  private val libraryViewModel = mockk<LibraryViewModel>(relaxed = true) {
    every { fetchPreferredLibraryType() } returns LibraryType.LIBRARY
  }

  private val book = RecentBook("b1", "Black Ops", null, "Author", 35, 1000L)
  private val series =
    SeriesInProgress(
      seriesId = "s1",
      seriesName = "Expeditionary Force",
      sequence = "4",
      book = book,
      kind = SeriesInProgressKind.CURRENT,
    )

  private fun show(feed: ContinueListening, onBookLongClick: (RecentBook) -> Unit = {}, onSeriesLongClick: (SeriesInProgress) -> Unit = {}) {
    composeRule.setContent {
      ContinueListeningComposable(
        navController = navController,
        continueListening = feed,
        imageLoader = imageLoader,
        libraryViewModel = libraryViewModel,
        onBookLongClick = onBookLongClick,
        onSeriesLongClick = onSeriesLongClick,
      )
    }
  }

  @Test
  fun showsBothSectionHeadingsAndSeriesCardLabel() {
    show(ContinueListening(books = listOf(book), series = listOf(series)))

    composeRule.onNodeWithText("Books in progress").assertExists()
    composeRule.onNodeWithText("Series in progress").assertExists()
    composeRule.onNodeWithText("Expeditionary Force").assertExists()
    composeRule.onNodeWithText("Book 4 · 35%").assertExists()
  }

  @Test
  fun hidesTheSeriesSectionWhenEmpty() {
    show(ContinueListening(books = listOf(book)))

    composeRule.onNodeWithText("Books in progress").assertExists()
    composeRule.onNodeWithText("Series in progress").assertDoesNotExist()
  }

  @Test
  fun tappingASeriesCardOpensItsBook() {
    show(ContinueListening(series = listOf(series)))

    composeRule.onNodeWithTag("seriesInProgress_s1").performClick()

    verify { navController.showPlayer("b1", "Black Ops", null) }
  }

  @Test
  fun longPressingASeriesCardCallsTheCallback() {
    var pressed: String? = null
    show(ContinueListening(series = listOf(series)), onSeriesLongClick = { pressed = it.seriesName })

    composeRule.onNodeWithTag("seriesInProgress_s1").performTouchInput { longClick() }

    assertEquals("Expeditionary Force", pressed)
  }
}
```

- [ ] **Step 2: Run tests and watch them fail**

Run: assemble APKs and `UI_SHARD=compose COMPOSE_CLASSES="org.grakovne.lissen.ui.components.BookCoverCarouselTest,org.grakovne.lissen.ui.screens.library.composables.ContinueListeningComposableTest" UI_MIN_TESTS=1 UI_MIN_COMPOSE_PNGS=0 bash scripts/ui_emulator_check.sh --skip-build`
Expected: compilation failure for missing `onLongClick`/`ContinueListeningComposable`.

- [ ] **Step 3: Implement**

- `BookCoverCarousel.kt`:
  - add parameters `onLongClick: ((CarouselBook) -> Unit)? = null` and `itemTestTagProvider: ((CarouselBook) -> String)? = null`;
  - in `BookCoverCarouselItem`, pass `testTag = itemTestTagProvider?.invoke(book) ?: itemTestTag` and use
    ```kotlin
    .combinedClickable(
      onClickLabel = openLabel,
      role = Role.Button,
      onClick = { onClick() },
      onLongClick = onLongClick?.let { { it(book) } },
    )
    ```
  - update `FinishedBookSuggestionComposable` to keep compiling (it still uses `itemTestTag = "finishedCandidate"`).
- `RecentBooksComposable.kt`: replace `RecentBooksComposable` with `ContinueListeningComposable` (keep the file name or rename to `ContinueListeningComposable.kt`; update references in `LibraryScreen`):
  - `showProgress = libraryViewModel.fetchPreferredLibraryType() == LibraryType.LIBRARY`;
  - Books section: header `Text(stringResource(R.string.library_screen_books_in_progress_title), Modifier.testTag("booksInProgressHeader"))`, then `BookCoverCarousel(...)` with items mapped from `continueListening.books`, `progress = (listenedPercentage?.div(100f) ?: 0f).coerceIn(0f, 1f).takeIf { showProgress }`, `onClick` → `navController.showPlayer(book.id, book.title, book.subtitle)`, `onLongClick = { onBookLongClick(it) }`, `itemTestTagProvider = { "bookInProgress_${it.id}" }`.
  - Series section: header `Text(stringResource(R.string.library_screen_series_in_progress_title), Modifier.testTag("seriesInProgressHeader"))`, then `BookCoverCarousel(...)` with `CarouselBook(id = entry.book.id, coverModel = BookCoverKey(entry.book.id), title = entry.seriesName, subtitle = when (entry.kind) { CURRENT -> listOfNotNull(entry.sequence?.let { "Book $it" }, entry.book.listenedPercentage?.let { "$it%" }).joinToString(" · "); NEXT -> "Next: ${entry.book.title}" }, author = entry.book.author, progress = entry.book.listenedPercentage?.div(100f)?.takeIf { showProgress && entry.kind == SeriesInProgressKind.CURRENT })`, `onClick` → `navController.showPlayer(entry.book.id, entry.book.title, entry.book.subtitle)`, `onLongClick` → find `entry` by `it.id` and call `onSeriesLongClick(entry)`, `itemTestTagProvider = { "seriesInProgress_${entryKey(entry)}" }` where `entryKey` = `entry.seriesId ?: entry.seriesName.trim().lowercase().replace(' ', '_')`.
- `LibraryScreen.kt`: update `recentBooks` collection to `continueListening`; `isRecentVisible()`:
  ```kotlin
  val hasContent = continueListening.books.isNotEmpty() || continueListening.series.isNotEmpty()
  return searchRequested.not() && hasContent
  ```
  render `ContinueListeningComposable` when visible; keep `RecentBooksPlaceholderComposable` otherwise; update `recentVisible` references; pass `onBookLongClick`/`onSeriesLongClick` callbacks wired to the action sheets (Task 21).

- [ ] **Step 4: Run tests and watch them pass**

Run the emulator command from Step 2; Expected: all pass.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/ui/components/BookCoverCarousel.kt app/src/main/kotlin/org/grakovne/lissen/ui/screens/library/composables/RecentBooksComposable.kt app/src/main/kotlin/org/grakovne/lissen/ui/screens/library/LibraryScreen.kt app/src/main/kotlin/org/grakovne/lissen/ui/screens/player/composable/FinishedBookSuggestionComposable.kt app/src/androidTest/kotlin/org/grakovne/lissen/ui/components/BookCoverCarouselTest.kt app/src/androidTest/kotlin/org/grakovne/lissen/ui/screens/library/composables/ContinueListeningComposableTest.kt
git commit -m "feat(continue-listening): split books and series in progress"
```

---

### Task 21: Long-press wiring on library list pages

> **v2 note (F22):** Thread `onBookLongClick` through `SeriesComposable -> SeriesBooks`, `LibraryGroupComposable -> GroupBooks`, and `LibraryGridGroupComposable -> ExpandedGroupRow`; resolve nullable `entry.seriesId ?: actionsViewModel.resolveSeriesId(entry.seriesName)` before constructing `SeriesActionTarget` (falling back to book sheet if unresolved); pass `isForceCache` to sheets; add recent-book long-press test.

**Files:**
- Modify: `app/src/main/kotlin/org/grakovne/lissen/ui/screens/library/composables/BookComposable.kt`, `LibraryGroupComposable.kt`, `LibraryGridGroupComposable.kt`, `SeriesComposable.kt`, `app/src/main/kotlin/org/grakovne/lissen/ui/screens/library/LibraryScreen.kt`
- Test: `app/src/androidTest/kotlin/org/grakovne/lissen/ui/screens/library/LibraryGridScreenTest.kt` (extend), `app/src/androidTest/kotlin/org/grakovne/lissen/ui/screens/library/composables/SeriesComposableTest.kt` (extend)

**Interfaces:**
- Produces:
  - `BookComposable(..., onLongClick: (() -> Unit)? = null)`
  - `LibraryItemRowComposable(..., onLongClick: (() -> Unit)? = null)`
  - `LibraryGridItemComposable(..., onLongClick: (() -> Unit)? = null)` (or wrap grid tile with `combinedClickable`)
  - `SeriesComposable(..., onLongClick: (() -> Unit)? = null)`
  - `LibraryGroupComposable(..., onLongClick: (() -> Unit)? = null)`

- [ ] **Step 1: Write failing tests**

Add to `SeriesComposableTest`:

```kotlin
  @Test
  fun longPressOnSeriesHeaderCallsOnLongClick() {
    var longClicks = 0
    composeRule.setContent {
      SeriesComposable(
        series = series(),
        expanded = false,
        loading = false,
        books = emptyList(),
        imageLoader = imageLoader,
        navController = navController,
        onToggle = {},
        onPrefetch = {},
        onLongClick = { longClicks++ },
      )
    }

    composeRule.onNodeWithTag("seriesItem_ser-1").performTouchInput { longClick() }

    assertEquals(1, longClicks)
  }
```

Add to `LibraryGridScreenTest` a test that long-presses the book row in the list view and verifies the book action sheet appears:

```kotlin
  @Test
  fun longPressOnBookOpensBookActionSheet() {
    showLibrary(LibraryViewType.LIST, LibraryGrouping.NONE)
    composeRule.onNodeWithTag("bookItem_b1").performTouchInput { longClick() }
    composeRule.waitUntilAtLeastOneExists(hasTestTag("bookActionSheet"), 5_000)
    composeRule.onNodeWithTag("bookActionSheet").assertIsDisplayed()
  }

  @Test
  fun longPressOnSeriesEntryOpensSeriesActionSheet() {
    showLibrary(LibraryViewType.LIST, LibraryGrouping.SERIES)
    composeRule.onNodeWithTag("seriesItem_s").performTouchInput { longClick() }
    composeRule.waitUntilAtLeastOneExists(hasTestTag("seriesActionSheet"), 5_000)
    composeRule.onNodeWithTag("seriesActionSheet").assertIsDisplayed()
  }
```

(`showLibrary` in `LibraryGridScreenTest` must also stub `media.fetchContinueListening("lib")`, `media.fetchMediaProgress()`, and `downloadQueueRepository` flows if `ContentActionsViewModel` is constructed with real dependencies; pass a mocked `ContentActionsViewModel` as an optional parameter to `LibraryScreen` in the test to avoid constructing the real graph.)

- [ ] **Step 2: Run tests and watch them fail**

Run: assemble APKs and `UI_SHARD=compose COMPOSE_CLASSES="org.grakovne.lissen.ui.screens.library.composables.SeriesComposableTest,org.grakovne.lissen.ui.screens.library.LibraryGridScreenTest" UI_MIN_TESTS=1 UI_MIN_COMPOSE_PNGS=0 bash scripts/ui_emulator_check.sh --skip-build`
Expected: compilation failure for missing `onLongClick` parameters.

- [ ] **Step 3: Implement**

- `LibraryItemRowComposable`: add `onLongClick: (() -> Unit)? = null`; in list `Row` replace `clickable(...)` with:
  ```kotlin
  .combinedClickable(
    onClickLabel = openLabel,
    role = Role.Button,
    onClick = onClick,
    onLongClick = onLongClick,
  )
  ```
  For the grid branch, pass `onLongClick` into `LibraryGridItemComposable`.
- `LibraryGridItemComposable`: add `onLongClick: (() -> Unit)? = null` and apply `combinedClickable` similarly to its clickable root.
- `BookComposable`: add `onLongClick: (() -> Unit)? = null` and forward to `LibraryItemRowComposable`.
- `LibraryGroupComposable`: add `onLongClick: (() -> Unit)? = null`; apply `combinedClickable` on the list header `Row` and forward to `LibraryGridItemComposable` in the grid branch.
- `SeriesComposable`: add `onLongClick: (() -> Unit)? = null` and forward to `LibraryGroupComposable`.
- `LibraryScreen`:
  - add `actionsViewModel: ContentActionsViewModel = hiltViewModel()` parameter (at the end, after `linkedSearchToken`);
  - hold `var bookActionTarget by remember { mutableStateOf<BookActionTarget?>(null) }` and `var seriesActionTarget by remember { mutableStateOf<SeriesActionTarget?>(null) }`;
  - build targets from `Book` (`seriesId = null` unless known from the parent expanded series group, where `SeriesBooks(series, ...)` passes `series.id`; `seriesName = parseSeriesLabels(book.series).firstOrNull()?.name`), plus `libraryId = preferredLibrary?.id`, `libraryType = preferredLibrary?.type`. `BookActionTarget` for `RecentBook` cards uses `seriesId = null`, `seriesName = parseSeriesLabels(book.seriesName).firstOrNull()?.name`;
  - `BookComposable(..., onLongClick = { bookActionTarget = BookActionTarget(...) })`; `SeriesComposable(..., onLongClick = { seriesActionTarget = SeriesActionTarget(entry.id, entry.title, libraryId, libraryType) })`;
  - for `ContinueListeningComposable` callbacks: `onBookLongClick = { book -> bookActionTarget = BookActionTarget(book.id, book.title, book.author, libraryId, libraryType, seriesName = parseSeriesLabels(book.seriesName).firstOrNull()?.name) }`, `onSeriesLongClick = { entry -> seriesActionTarget = SeriesActionTarget(entry.seriesId, entry.seriesName, libraryId, libraryType) }`; if `entry.seriesId == null`, resolve in the sheet callback via `actionsViewModel.resolveSeriesId(entry.seriesName)` (a suspend method using `catalogRepository.findSeriesIdByName`) before navigating or executing series actions;
  - render `BookActionSheet` / `SeriesActionSheet` with state from `actionsViewModel.observeBookState(bookId).collectAsState(initial = BookActionState())`, and callbacks that launch `actionsViewModel` methods in `rememberCoroutineScope()` then set target null. The "Open series" callback resolves `target.seriesId ?: target.seriesName?.let { actionsViewModel.resolveSeriesId(it) }` and navigates via `navController.showSeries(resolvedId, target.seriesName, target.libraryId, target.libraryType)` when non-null.
- `PlaylistComposable` calls `BookComposable` too; keep the default `onLongClick = null` there (or wire it as well through the same action sheet in `LibraryScreen` — if the playlist item callback is not passed, long-press is simply unavailable on playlist rows; document as acceptable or add optional callback).

- [ ] **Step 4: Run tests and watch them pass**

Run the emulator command from Step 2; Expected: all pass.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/ui/screens/library app/src/androidTest/kotlin/org/grakovne/lissen/ui/screens/library
git commit -m "feat(library): add long-press actions to books and series"
```

---

### Task 22: Marking the playing book restarts playback

**Files:**
- Modify: `app/src/main/kotlin/org/grakovne/lissen/playback/MediaRepository.kt`, `app/src/main/kotlin/org/grakovne/lissen/playback/service/PlaybackSynchronizationService.kt`, `app/src/main/kotlin/org/grakovne/lissen/viewmodel/ContentActionsViewModel.kt`, `app/src/main/kotlin/org/grakovne/lissen/content/outbox/PendingActionProcessor.kt` (nothing needed if viewmodel handles)
- Test: `app/src/test/kotlin/org/grakovne/lissen/playback/MediaRepositoryTest.kt` (extend), `ContentActionsViewModelTest.kt` (already covers interaction in Task 16)

**Interfaces:**
- Produces:
  - `MediaRepository.restartFromBeginning()`
  - `PlaybackSynchronizationService.suspendSyncForSeek()` (rename/alias of `suspendSyncForExpirySeek`)
  - `ContentActionsViewModel.applyProgressMark` already calls these when the playing book id is in the marked set

- [ ] **Step 1: Write failing test**

Add to `MediaRepositoryTest`:

```kotlin
  @Nested
  inner class RestartFromBeginning {
    @Test
    fun `pauses and seeks to the first chapter start`() =
      runTest {
        playing(podcast(progress = progress(65.0)))
        player.calls.clear()

        repository.restartFromBeginning()

        assertEquals(listOf("pause", "seekTo(0, 0)"), player.calls)
        assertEquals(0.0, repository.totalPosition.value)
        assertEquals(0, repository.currentChapterIndex.value)
      }

    @Test
    fun `updates the loaded book progress to the start`() =
      runTest {
        playing(podcast(progress = progress(65.0)))

        repository.restartFromBeginning()

        assertEquals(0.0, repository.playingBook.value?.progress?.currentTime)
      }
  }
```

(`playing(...)` and `player` are the existing helpers in `MediaRepositoryTest`; check their exact names at the top of the file and reuse them.)

- [ ] **Step 2: Run test and watch it fail**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.playback.MediaRepositoryTest" 2>&1 | tail -c 4000`
Expected: compilation failure for missing `restartFromBeginning`.

- [ ] **Step 3: Implement**

- `MediaRepository.restartFromBeginning()`:
  ```kotlin
  fun restartFromBeginning(isFinished: Boolean) {
    // Wave 2C (runs before Wave 3.5 ContentActionsViewModel): stop active ambient tail,
    // clear PR #45 ChaptersTimerOption / timerTargetChapterId state, fall back _currentChapterDuration
    // to book.files.firstOrNull()?.duration ?: 0.0 (291/1,943 real zero-chapter books),
    // and set _playingBook progress = MediaProgress(0.0, isFinished, now) — never copy old isFinished.
    val book = _playingBook.value ?: return
    Timber.d("Restarting ${book.id} from the beginning")
    mainThread.run {
      player.pause()
      player.whenConnected { player.seekTo(0, 0L) }
    }
    _totalPosition.value = 0.0
    _currentChapterIndex.value = 0
    _currentChapterPosition.value = 0.0
    _currentChapterDuration.value = book.chapters.firstOrNull()?.duration ?: 0.0
    _finishedBook.value = null
    _playingBook.value = book.copy(progress = MediaProgress(currentTime = 0.0, isFinished = book.progress?.isFinished ?: false, lastUpdate = System.currentTimeMillis()))
  }
  ```
  (If `player.calls` records `pause` then `seekTo(0, 0)` as in `FakePlayer`, the order above matches.)
- `PlaybackSynchronizationService.suspendSyncForSeek()`: add an alias that calls the existing `suspendSyncForExpirySeek()` (or rename the existing method and update `SmartSleepTimerService.kt:687`).
- `ContentActionsViewModel.applyProgressMark` already invokes `suspendSyncForExpirySeek()` then `mediaRepository.restartFromBeginning()` (Task 16). Also, when the user later presses play, `PlaybackSynchronizationService` resumes sync from position 0 (existing `onPlayWhenReadyChanged` clears `syncSuspendedForFlush`).

- [ ] **Step 4: Run tests and watch them pass**

Run the command from Step 2; Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/playback/MediaRepository.kt app/src/main/kotlin/org/grakovne/lissen/playback/service/PlaybackSynchronizationService.kt app/src/main/kotlin/org/grakovne/lissen/playback/smart/SmartSleepTimerService.kt app/src/test/kotlin/org/grakovne/lissen/playback/MediaRepositoryTest.kt
git commit -m "feat(player): restart playback when the playing book is marked completed or new"
```

---

### Task 23: Download speed meter, retry policy and notification content

**Files:**
- Create: `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/DownloadSpeedMeter.kt`, `DownloadRetryPolicy.kt`, `DownloadNotificationContent.kt`
- Test: `app/src/test/kotlin/org/grakovne/lissen/content/cache/persistent/DownloadSpeedMeterTest.kt`, `DownloadRetryPolicyTest.kt`, `DownloadNotificationContentTest.kt` (all new)

**Interfaces:**
- Produces:
  - `class DownloadSpeedMeter(private val windowMillis: Long = 3_000L)` with `fun onBytes(nowMillis: Long, totalBytesDone: Long)`, `fun bytesPerSecond(): Long`, `fun etaSeconds(remainingBytes: Long): Long?`, `fun reset()`
  - `class DownloadRetryPolicy(val maxRetries: Int = 3, val delaysMillis: List<Long> = listOf(2_000L, 5_000L, 15_000L))` with `fun delayForRetry(retryIndex: Int): Long?`, `fun isTransient(error: OperationError): Boolean`
  - `enum class DownloadNotificationAction { PAUSE, RESUME, RETRY }`
  - `data class DownloadNotificationContent(val title: String?, val titleCount: Int, val percent: Int?, val indeterminate: Boolean, val speedText: String?, val etaText: String?, val paused: Boolean, val error: Boolean, val action: DownloadNotificationAction, val showDelete: Boolean = true)`
  - `class DownloadNotificationFormatter` with `fun format(items: List<Pair<DetailedItem, CacheState>>): DownloadNotificationContent`, `fun formatSpeed(bytesPerSecond: Long): String`, `fun formatEta(seconds: Long): String`

- [ ] **Step 1: Write failing tests**

`DownloadSpeedMeterTest.kt`:

```kotlin
package org.grakovne.lissen.content.cache.persistent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class DownloadSpeedMeterTest {
  @Test
  fun `no samples gives zero speed and null eta`() {
    val meter = DownloadSpeedMeter(windowMillis = 3_000)
    assertEquals(0L, meter.bytesPerSecond())
    assertNull(meter.etaSeconds(1_000))
  }

  @Test
  fun `constant speed is measured over the window`() {
    val meter = DownloadSpeedMeter(windowMillis = 3_000)
    meter.onBytes(0, 0)
    meter.onBytes(1_000, 1_000)
    meter.onBytes(2_000, 2_000)
    meter.onBytes(3_000, 3_000)
    assertEquals(1_000L, meter.bytesPerSecond())
    assertEquals(5L, meter.etaSeconds(5_000))
  }

  @Test
  fun `old samples outside the window are dropped`() {
    val meter = DownloadSpeedMeter(windowMillis = 3_000)
    meter.onBytes(0, 0)
    meter.onBytes(1_000, 1_000)
    meter.onBytes(10_000, 11_000)
    assertEquals(0L, meter.bytesPerSecond())
  }

  @Test
  fun `zero elapsed time does not divide by zero`() {
    val meter = DownloadSpeedMeter(windowMillis = 3_000)
    meter.onBytes(1_000, 100)
    meter.onBytes(1_000, 200)
    assertEquals(0L, meter.bytesPerSecond())
  }

  @Test
  fun `non-positive remaining gives zero eta`() {
    val meter = DownloadSpeedMeter(windowMillis = 3_000)
    meter.onBytes(0, 0)
    meter.onBytes(1_000, 1_000)
    assertEquals(0L, meter.etaSeconds(0))
  }

  @Test
  fun `reset clears the window`() {
    val meter = DownloadSpeedMeter(windowMillis = 3_000)
    meter.onBytes(0, 0)
    meter.onBytes(1_000, 1_000)
    meter.reset()
    assertEquals(0L, meter.bytesPerSecond())
  }
}
```

`DownloadRetryPolicyTest.kt`:

```kotlin
package org.grakovne.lissen.content.cache.persistent

import org.grakovne.lissen.channel.common.OperationError
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DownloadRetryPolicyTest {
  private val policy = DownloadRetryPolicy()

  @Test
  fun `retry delays are 2s 5s 15s then null`() {
    assertEquals(2_000L, policy.delayForRetry(0))
    assertEquals(5_000L, policy.delayForRetry(1))
    assertEquals(15_000L, policy.delayForRetry(2))
    assertNull(policy.delayForRetry(3))
  }

  @Test
  fun `io and 408 429 5xx are transient`() {
    assertTrue(policy.isTransient(OperationError.NetworkError))
    assertTrue(policy.isTransient(OperationError.HttpError(408)))
    assertTrue(policy.isTransient(OperationError.HttpError(429)))
    assertTrue(policy.isTransient(OperationError.HttpError(503)))
  }

  @Test
  fun `400 401 403 404 are permanent`() {
    assertFalse(policy.isTransient(OperationError.HttpError(400)))
    assertFalse(policy.isTransient(OperationError.HttpError(401)))
    assertFalse(policy.isTransient(OperationError.HttpError(403)))
    assertFalse(policy.isTransient(OperationError.HttpError(404)))
    assertFalse(policy.isTransient(OperationError.NotFoundError))
  }
}
```

`DownloadNotificationContentTest.kt`:

```kotlin
package org.grakovne.lissen.content.cache.persistent

import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.DetailedItem
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DownloadNotificationContentTest {
  private val formatter = DownloadNotificationFormatter()

  private fun item(id: String = "b1", title: String = "Black Ops") =
    DetailedItem(
      id = id,
      title = title,
      subtitle = null,
      author = null,
      narrator = null,
      publisher = null,
      series = emptyList(),
      year = null,
      abstract = null,
      files = emptyList(),
      chapters = emptyList(),
      progress = null,
      libraryId = "lib-1",
      libraryType = org.grakovne.lissen.domain.LibraryType.LIBRARY,
      localProvided = false,
      createdAt = 0L,
      updatedAt = 0L,
    )

  @Test
  fun `active download exposes percent speed eta and pause action`() {
    val content = formatter.format(
      listOf(item() to CacheState(CacheStatus.Caching, progress = 0.42, bytesDone = 420, bytesTotal = 1_000, bytesPerSecond = 3_200_000, etaSeconds = 725)),
    )

    assertEquals("Black Ops", content.title)
    assertEquals(42, content.percent)
    assertFalse(content.indeterminate)
    assertEquals("3.2 MB/s", content.speedText)
    assertEquals("12 min 05 s", content.etaText)
    assertEquals(DownloadNotificationAction.PAUSE, content.action)
    assertFalse(content.paused)
    assertFalse(content.error)
  }

  @Test
  fun `paused download offers resume`() {
    val content = formatter.format(listOf(item() to CacheState(CacheStatus.Paused, progress = 0.42)))
    assertTrue(content.paused)
    assertEquals(DownloadNotificationAction.RESUME, content.action)
    assertEquals(42, content.percent)
  }

  @Test
  fun `failed download offers retry`() {
    val content = formatter.format(listOf(item() to CacheState(CacheStatus.Error, message = "HTTP 500")))
    assertTrue(content.error)
    assertEquals(DownloadNotificationAction.RETRY, content.action)
  }

  @Test
  fun `active queue aggregates bytes and reports the count`() {
    val content = formatter.format(
      listOf(
        item("b1") to CacheState(CacheStatus.Caching, progress = 0.5, bytesDone = 100, bytesTotal = 200, bytesPerSecond = 500),
        item("b2", "Dune") to CacheState(CacheStatus.Caching, progress = 0.5, bytesDone = 100, bytesTotal = 200, bytesPerSecond = 500),
      ),
    )

    assertEquals(50, content.percent)
    assertEquals(2, content.titleCount)
    assertEquals("1 KB/s", content.speedText)
  }

  @Test
  fun `unknown totals is indeterminate`() {
    val content = formatter.format(listOf(item() to CacheState(CacheStatus.Caching, bytesDone = 0, bytesTotal = 0)))
    assertTrue(content.indeterminate)
    assertNull(content.percent)
  }

  @Test
  fun `speed and eta formatting`() {
    assertEquals("500 B/s", formatter.formatSpeed(500))
    assertEquals("512 KB/s", formatter.formatSpeed(512_000))
    assertEquals("3.2 MB/s", formatter.formatSpeed(3_200_000))
    assertEquals("1.5 GB/s", formatter.formatSpeed(1_500_000_000))
    assertEquals("< 1 min", formatter.formatEta(30))
    assertEquals("12 min 05 s", formatter.formatEta(725))
    assertEquals("1 h 05 min", formatter.formatEta(3_900))
  }
}
```

- [ ] **Step 2: Run tests and watch them fail**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.content.cache.persistent.DownloadSpeedMeterTest" --tests "org.grakovne.lissen.content.cache.persistent.DownloadRetryPolicyTest" --tests "org.grakovne.lissen.content.cache.persistent.DownloadNotificationContentTest" 2>&1 | tail -c 4000`
Expected: compilation failure for missing classes.

- [ ] **Step 3: Implement**

- `DownloadSpeedMeter`: `ArrayDeque<Pair<Long, Long>>`; on each sample drop **every** entry strictly older than `nowMillis - windowMillis` while `size > 1 && first.first < nowMillis - windowMillis` (yielding `0L` when stale); speed `(last.second - first.second) * 1000 / max(1, last.first - first.first)` only when `size >= 2 && elapsed > 0 && deltaBytes > 0`; eta `remaining <= 0 -> 0`, speed `<= 0 -> null`, else `remaining / speed`.
- `DownloadRetryPolicy`: `delayForRetry(index) = delaysMillis.getOrNull(index)`; `isTransient(error) = error.isTransientFailure()` (Task 2).
- `DownloadNotificationFormatter`:
  - `format(items)`: partition into active (`Caching`), paused (`Paused`), errors (`Error`); `active` non-empty → action `PAUSE`; else `paused` non-empty → `RESUME`; else `RETRY`.
  - `title` = `(active + paused + errors).firstOrNull()?.first?.title`; `titleCount` = `active.size + paused.size + errors.size`; expose `activeIndex`/`totalCount` (no hard-coded `1`) and an error title/message branch; when `active` is empty, derive `percent` from the single paused/error item; in the active fallback require `progress > 0.0` so zero-progress unknown totals stay indeterminate.
  - `bytesPerSecond = active.sumOf { it.second.bytesPerSecond }`; `speedText = bytesPerSecond.takeIf { it > 0 }?.let(::formatSpeed)`; `etaText = active.mapNotNull { it.second.etaSeconds }.maxOrNull()?.takeIf { bytesPerSecond > 0 }?.let(::formatEta)`.
  - `paused` = active.isEmpty() && paused.isNotEmpty(); `error` = active.isEmpty() && paused.isEmpty() && errors.isNotEmpty().
  - `formatSpeed` as tested; `formatEta` as tested; use `Locale.US` and `String.format`.

- [ ] **Step 4: Run tests and watch them pass**

Run the command from Step 2; Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/DownloadSpeedMeter.kt app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/DownloadRetryPolicy.kt app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/DownloadNotificationContent.kt app/src/test/kotlin/org/grakovne/lissen/content/cache/persistent/DownloadSpeedMeterTest.kt app/src/test/kotlin/org/grakovne/lissen/content/cache/persistent/DownloadRetryPolicyTest.kt app/src/test/kotlin/org/grakovne/lissen/content/cache/persistent/DownloadNotificationContentTest.kt
git commit -m "feat(downloads): add speed meter, retry policy and notification model"
```

---

### Task 24: CachingSessionRegistry pause / resume / stop / keep-alive

**Files:**
- Modify: `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/CachingSessionRegistry.kt`
- Test: `app/src/test/kotlin/org/grakovne/lissen/content/cache/persistent/CachingSessionRegistryTest.kt` (extend)

**Interfaces:**
- Produces:
  - `fun requestPause(itemId: String): Boolean`, `fun requestPauseSeries(seriesId: String): List<String>`
  - `fun requestResume(itemId: String): Boolean`, `fun requestResumeSeries(seriesId: String): List<String>`
  - `fun requestStop(itemId: String): List<String>`, `fun requestStopSeries(seriesId: String): List<String>`
  - `fun isPaused(itemId: String): Boolean`
  - `fun isTransferring(): Boolean` — any non-paused pending job or any non-paused `CacheStatus.Caching`
  - `fun hasLiveWork(): Boolean` — any pending job, `CacheStatus.Caching` or `CacheStatus.Paused` status
  - `fun snapshot(): List<DownloadQueueSnapshot>` where `data class DownloadQueueSnapshot(val itemId: String, val seriesId: String?, val cacheState: CacheState)`

- [ ] **Step 1: Write failing tests**

Append to `CachingSessionRegistryTest.kt`:

```kotlin
  @Nested
  inner class PauseResume {
    @Test
    fun `paused item is not transferring but is still live work`() {
      val job = Job()
      registry.register("book-1", job, seriesId = "series-1")
      registry.updateStatus(detailedItem("book-1"), CacheState(CacheStatus.Caching, 0.5))

      registry.requestPause("book-1")

      assertTrue(registry.isPaused("book-1"))
      assertFalse(registry.isTransferring())
      assertTrue(registry.hasLiveWork())
      assertEquals(CacheStatus.Paused, registry.snapshot().single().cacheState.status)
    }

    @Test
    fun `resume clears the paused state`() {
      registry.register("book-1", Job(), seriesId = "series-1")
      registry.updateStatus(detailedItem("book-1"), CacheState(CacheStatus.Caching, 0.5))
      registry.requestPause("book-1")

      registry.requestResume("book-1")

      assertFalse(registry.isPaused("book-1"))
      assertTrue(registry.isTransferring())
    }

    @Test
    fun `stopping the last paused item leaves no live work`() {
      registry.register("book-1", Job(), seriesId = "series-1")
      registry.updateStatus(detailedItem("book-1"), CacheState(CacheStatus.Caching, 0.5))
      registry.requestPause("book-1")

      registry.requestStop("book-1")

      assertFalse(registry.hasLiveWork())
      assertTrue(registry.snapshot().isEmpty())
    }

    @Test
    fun `requestStopSeries stops every paused or running book of the series`() {
      registry.register("book-1", Job(), seriesId = "series-1")
      registry.register("book-2", Job(), seriesId = "series-1")
      registry.register("book-3", Job(), seriesId = "series-2")
      registry.requestPause("book-1")

      val stopped = registry.requestStopSeries("series-1")

      assertEquals(setOf("book-1", "book-2"), stopped.toSet())
      assertFalse(registry.isPaused("book-1"))
      assertTrue(registry.hasLiveWork()) // book-3 of series-2 remains
    }
  }
```

- [ ] **Step 2: Run test and watch it fail**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.content.cache.persistent.CachingSessionRegistryTest" 2>&1 | tail -c 4000`
Expected: compilation failure for missing `requestPause`/`isPaused`/etc.

- [ ] **Step 3: Implement**

- Add `private val paused = mutableSetOf<String>()` and `private val lock = Any()`; synchronize all public methods.
- `requestPause(itemId)`: add to `paused`; if status exists, replace its `CacheState` with `.copy(status = CacheStatus.Paused)` and keep bytes/progress; cancel the current job without removing the entry (`jobs.remove(itemId)?.cancel()`); return whether it was scheduled/known.
- `requestPauseSeries(seriesId)`: target ids = `seriesItems[seriesId]` plus any book with that series; pause each.
- `requestResume(itemId)`: remove from `paused`; if a status row exists, set status back to `CacheStatus.Caching` (the runner starts a new job and emits real progress); return true if it had a row.
- `requestResumeSeries(seriesId)`: resume each paused id of the series.
- `requestStop(itemId)`: remove paused entry, cancel job, remove statuses/pending/series membership? (keep series membership for siblings; remove item from `seriesItems[seriesId]`), return list of affected ids (single id).
- `requestStopSeries(seriesId)`: collect ids from `seriesItems[seriesId]` plus paused items known for that series, call stop on each, return list.
- `isTransferring()` = `pending.any { it !in paused } || statuses.any { (id, pair) -> id !in paused && pair.second.status == CacheStatus.Caching }`.
- `hasLiveWork()` = `pending.isNotEmpty() || statuses.values.any { it.second.status == CacheStatus.Caching || it.second.status == CacheStatus.Paused }`.
- `snapshot()` maps `statuses` to `DownloadQueueSnapshot(itemId, itemSeries[itemId], state)`.
- Keep `inProgress()` (used by existing tests) unchanged in meaning for old tests; new service code uses `hasLiveWork()`.

- [ ] **Step 4: Run test and watch it pass**

Run the command from Step 2; Expected: `BUILD SUCCESSFUL` and all existing registry tests green.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/CachingSessionRegistry.kt app/src/test/kotlin/org/grakovne/lissen/content/cache/persistent/CachingSessionRegistryTest.kt
git commit -m "feat(downloads): track pause, resume and stop state in the caching registry"
```

---

### Task 25: ContentCachingManager partial-file Range resume, retries, pause and progress

**Files:**
- Modify: `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/ContentCachingManager.kt`, `app/src/main/kotlin/org/grakovne/lissen/common/InputStreamExtension.kt`, `app/src/main/kotlin/org/grakovne/lissen/channel/common/MediaChannel.kt` (add `refreshAccessToken`), `app/src/main/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/AudiobookshelfChannel.kt` (implement `refreshAccessToken` via `AudioBookShelfApiService`), `app/src/main/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/api/AudioBookShelfApiService.kt` (public `suspend fun refreshAccessToken(): Boolean` wrapping the existing private `refreshToken` logic)
- Test: `app/src/test/kotlin/org/grakovne/lissen/content/cache/persistent/ContentCachingIntegrationTest.kt` (extend + update), `ContentCachingManagerTest.kt` (extend + update), `app/src/androidTest/kotlin/org/grakovne/lissen/content/cache/persistent/ContentCachingRollbackIntegrationTest.kt` (update expectations), `app/src/test/kotlin/org/grakovne/lissen/content/cache/persistent/CacheTempFileTest.kt` (keep or update if temp helper is reused for `.part`)

**Interfaces:**
- Produces:
  - `internal fun partialFile(dest: File): File` (`File(dest.parentFile, dest.name + ".part")`), constant `PARTIAL_SUFFIX = ".part"`
  - `ContentCachingManager` properties for tests: `internal var retryDelay: suspend (Long) -> Unit = { delay(it) }`, `internal var nowMillis: () -> Long = System::currentTimeMillis`
  - `MediaChannel.refreshAccessToken(): OperationResult<Boolean>` default `Error(InternalError)`, implemented in `AudiobookshelfChannel`

- [ ] **Step 1: Write failing integration tests**

Add to `ContentCachingIntegrationTest.kt` (also expose `private lateinit var registry: CachingSessionRegistry` in setUp and pass it to `ContentCachingManager`; set `manager.retryDelay = {}` in tests that trigger retries). The tests use a one-file book `BookFile("f0", "f0.mp3", 10.0, 8, "audio/mpeg")`:

```kotlin
  // Helper used by the tests below: a one-file book whose server bytes are "bytes-f0" (8 bytes).
  private fun singleFileBook(size: Long = 8): DetailedItem = book.copy(
    files = listOf(BookFile("f0", "f0.mp3", 10.0, size, "audio/mpeg")),
    chapters = listOf(PlayingChapter(true, null, 10.0, 0.0, 10.0, "Chapter", "c0")),
  )

  private fun audioDispatcher(
    rangeHeaders: MutableList<String?>,
    respond: (RecordedRequest) -> MockResponse,
  ) = object : Dispatcher() {
    override fun dispatch(request: RecordedRequest): MockResponse =
      when (request.url.encodedPath) {
        "/api/items/book/file/f0" -> {
          rangeHeaders += request.headers["Range"]
          respond(request)
        }
        "/api/items/book/cover" -> notFound()
        "/api/libraries" -> libraries()
        "/api/libraries/lib1/playlists" -> playlists()
        else -> notFound()
      }
  }

  @Test
  fun `resumes a partial file with a Range header and completes`() =
    runBlocking {
      coEvery { bookRepository.fetchBook("book") } returns null
      manager.retryDelay = {}
      val book = singleFileBook(size = 8)
      val dest = properties.provideMediaCachePatch("book", "f0")
      dest.parentFile?.mkdirs()
      partialFile(dest).writeText("byte")
      val rangeHeaders = mutableListOf<String?>()
      server.dispatcher = audioDispatcher(rangeHeaders) {
        MockResponse.Builder()
          .code(206)
          .addHeader("Content-Range", "bytes 4-7/8")
          .body("s-f0")
          .build()
      }

      val states = manager.cacheMediaItem(book, AllItemsDownloadOption, channel, 0.0).toList()

      assertEquals(CacheState(CacheStatus.Completed), states.last())
      assertEquals("bytes-f0", dest.readText())
      assertEquals(listOf("bytes=4-"), rangeHeaders)
      assertFalse(partialFile(dest).exists())
    }

  @Test
  fun `server ignoring Range truncates the partial file and completes`() =
    runBlocking {
      coEvery { bookRepository.fetchBook("book") } returns null
      manager.retryDelay = {}
      val book = singleFileBook(size = 8)
      val dest = properties.provideMediaCachePatch("book", "f0")
      dest.parentFile?.mkdirs()
      partialFile(dest).writeText("byte")
      val rangeHeaders = mutableListOf<String?>()
      server.dispatcher = audioDispatcher(rangeHeaders) {
        MockResponse.Builder().code(200).body("bytes-f0").build()
      }

      val states = manager.cacheMediaItem(book, AllItemsDownloadOption, channel, 0.0).toList()

      assertEquals(CacheState(CacheStatus.Completed), states.last())
      assertEquals("bytes-f0", dest.readText())
      assertEquals(listOf("bytes=4-"), rangeHeaders)
      assertFalse(partialFile(dest).exists())
    }

  @Test
  fun `416 deletes the partial file and retries once from zero`() =
    runBlocking {
      coEvery { bookRepository.fetchBook("book") } returns null
      manager.retryDelay = {}
      val book = singleFileBook(size = 8)
      val dest = properties.provideMediaCachePatch("book", "f0")
      dest.parentFile?.mkdirs()
      partialFile(dest).writeText("byte")
      val rangeHeaders = mutableListOf<String?>()
      server.dispatcher = audioDispatcher(rangeHeaders) { request ->
        when (request.headers["Range"]) {
          null -> MockResponse.Builder().code(200).body("bytes-f0").build()
          else -> MockResponse.Builder().code(416).addHeader("Content-Range", "bytes */8").build()
        }
      }

      val states = manager.cacheMediaItem(book, AllItemsDownloadOption, channel, 0.0).toList()

      assertEquals(CacheState(CacheStatus.Completed), states.last())
      assertEquals("bytes-f0", dest.readText())
      assertEquals(listOf("bytes=4-", null), rangeHeaders)
      assertFalse(partialFile(dest).exists())
    }

  @Test
  fun `transient 500 is retried with backoff and completes`() =
    runBlocking {
      coEvery { bookRepository.fetchBook("book") } returns null
      manager.retryDelay = {}
      val book = singleFileBook(size = 8)
      val rangeHeaders = mutableListOf<String?>()
      var failedOnce = false
      server.dispatcher = audioDispatcher(rangeHeaders) {
        when (failedOnce) {
          false -> {
            failedOnce = true
            MockResponse.Builder().code(500).build()
          }
          else -> MockResponse.Builder().code(200).body("bytes-f0").build()
        }
      }

      val states = manager.cacheMediaItem(book, AllItemsDownloadOption, channel, 0.0).toList()

      assertEquals(CacheState(CacheStatus.Completed), states.last())
      assertEquals(2, rangeHeaders.size)
    }

  @Test
  fun `permanent 404 fails without retrying`() =
    runBlocking {
      coEvery { bookRepository.fetchBook("book") } returns null
      manager.retryDelay = {}
      val book = singleFileBook(size = 8)
      val rangeHeaders = mutableListOf<String?>()
      server.dispatcher = audioDispatcher(rangeHeaders) {
        MockResponse.Builder().code(404).build()
      }

      val states = manager.cacheMediaItem(book, AllItemsDownloadOption, channel, 0.0).toList()

      assertEquals(CacheState(CacheStatus.Error), states.last())
      assertEquals(1, rangeHeaders.size)
    }

  @Test
  fun `pausing keeps the partial file and emits Paused instead of Error`() =
    runBlocking {
      coEvery { bookRepository.fetchBook("book") } returns null
      manager.retryDelay = {}
      val book = singleFileBook(size = 8)
      val dest = properties.provideMediaCachePatch("book", "f0")
      dest.parentFile?.mkdirs()
      val rangeHeaders = mutableListOf<String?>()
      server.dispatcher = audioDispatcher(rangeHeaders) {
        val body = pauseAfterBytes("bytes-f0", 4) { registry.requestPause("book") }
        MockResponse.Builder().code(200).body(body).build()
      }

      val states = manager.cacheMediaItem(book, AllItemsDownloadOption, channel, 0.0).toList()

      assertEquals(CacheStatus.Paused, states.last().status)
      assertEquals(4L, partialFile(dest).length())
      assertFalse(dest.exists())
    }

  @Test
  fun `a book with unknown file sizes falls back to file-count progress`() =
    runBlocking {
      coEvery { bookRepository.fetchBook("book") } returns null
      manager.retryDelay = {}
      val book = book.copy(
        files = listOf(BookFile("f0", "f0.mp3", 5.0, 0, "audio/mpeg"), BookFile("f1", "f1.mp3", 5.0, 0, "audio/mpeg")),
        chapters = listOf(PlayingChapter(true, null, 10.0, 0.0, 10.0, "Chapter", "c0")),
      )
      server.dispatcher =
        object : Dispatcher() {
          override fun dispatch(request: RecordedRequest): MockResponse =
            when (request.url.encodedPath) {
              "/api/items/book/file/f0", "/api/items/book/file/f1" -> MockResponse.Builder().code(200).body("data").build()
              "/api/items/book/cover" -> notFound()
              "/api/libraries" -> libraries()
              "/api/libraries/lib1/playlists" -> playlists()
              else -> notFound()
            }
        }

      val states = manager.cacheMediaItem(book, AllItemsDownloadOption, channel, 0.0).toList()

      assertTrue(states.any { it.status == CacheStatus.Caching && it.progress == 0.5 })
    }
```

`pauseAfterBytes(content: String, threshold: Int, onThreshold: () -> Unit): mockwebserver3.MockResponseBody` (not `okhttp3.ResponseBody` — MockWebServer3 5.5.1) caps the first read at `threshold` bytes, invokes `onThreshold`, and returns a
custom `ResponseBody` whose `source()` wraps a `Buffer` and calls `onThreshold()` once when read bytes
pass the threshold; `registry` is the `CachingSessionRegistry` instance passed to
`ContentCachingManager` in `setUp`.

Also add to `ContentCachingManagerTest`:
- `pause flag aborts with Paused and keeps the partial file`
- `delete removes partial file` (`manager.removePartialFiles("book")` / `dropCache`)
- `progress includes bytesDone and bytesTotal` (assert the emitted Caching states carry
  `bytesDone = 4L` and `bytesTotal = 4L` for a 4-byte "bytes" body with `BookFile.size = 4`).

- [ ] **Step 2: Run tests and watch them fail**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.content.cache.persistent.ContentCachingIntegrationTest" 2>&1 | tail -c 4000`
Expected: compilation failure for missing `partialFile` and new behavior; existing tests fail on exact `CacheState` assertions.

- [ ] **Step 3: Implement**

- `InputStreamExtension.copyTo`: add `bufferSize: Int = 64 * 1024` parameter and use `ByteArray(bufferSize)`.
- `ContentCachingManager`:
  - `internal fun partialFile(dest: File) = File(dest.parentFile, dest.name + ".part")`.
  - `cacheMediaItem`: change `cacheBookMedia` callback to `suspend (CacheState) -> Unit`, emit full states. Handle results from `cacheBookMedia`:
    - `DownloadPausedException` (thrown by pause check) → emit `CacheState(CacheStatus.Paused, progress, bytesDone, bytesTotal)`, keep `.part`, do not run cover/info/rollback.
    - `CancellationException` → rethrow (keep `.part`).
    - `CacheStatus.Completed` → existing cover/info/libraries + emit Completed.
    - `CacheStatus.Error` → existing rollback path (never delete `.part` files) + emit Error with message.
  - `cacheBookMedia`:
    - check pause flag via `registry` (inject a callback `isPaused: (String) -> Boolean` parameter? It already has `registry: CachingSessionRegistry`; call `registry.isPaused(bookId)`).
    - free-space check via injected pure-Kotlin `@Singleton StorageSpaceProvider` (Android impl calls `properties.provideActiveStorage().apply { mkdirs() }` then `StatFs(root.absolutePath).availableBytes`; stubbed in JVM tests so no unmocked `StatFs` error); required = `pendingFiles.sumOf { ((it.size ?: 0L) - partialFile(it).length()).coerceAtLeast(0L) } + 100L * 1024 * 1024` (resuming `Wind and Truth` 5.75 GB with 3 GB `.part` passes); on failure return `CacheState(CacheStatus.Error, message = "Not enough free space")` (no retry).
    - validate `Content-Range` on `206` against `bytes <offset>-<end>/<expectedTotal>` (discard `.part` & restart from 0 on mismatch); cancel active OkHttp `Call` via `invokeOnCancellation { call.cancel() }` + pre-`fetchBook`/pre-`execute`/pre-`renameTo` pause checks; expose `AudioBookshelfRepository.refreshAccessToken()`; update `ContentCachingIntegrationTest.kt:300-315,356-375` and `ContentCachingManagerTest` (`size` param, 4-byte `"byte"` body).
    - per file: use `partialFile(dest)`; resume with Range; handle 206/200/416; retry transient with `DownloadRetryPolicy`; `retryDelay(delay)`; `401` → `channel.refreshAccessToken()` then retry once; on pause → throw `DownloadPausedException`; on cancellation rethrow.
    - emit at most every 500 ms with `CacheState(CacheStatus.Caching, progress, bytesDone, bytesTotal, bytesPerSecond, etaSeconds)`; `DownSpeedMeter` per book task; `allSizesKnown` check for indeterminate fallback.
    - rename `.part` to `dest` only if not paused/cancelled.
  - Keep `cacheTempFile` function and `TEMP_FILE_SUFFIX` for the stale `.tmp` cleanup tests; new downloads use `.part`.
  - Add `fun partialFiles(bookId: String): List<File>` / `fun removePartialFiles(bookId: String)` to delete `.part` siblings.
- `AudioBookShelfApiService.refreshAccessToken()`: expose `suspend fun refreshAccessToken(): Boolean` that calls the existing private `refreshToken(session.getAccessToken())` and returns whether a token exists afterwards; `AudiobookshelfChannel.refreshAccessToken()` wraps it.
- Update existing tests:
  - `ContentCachingIntegrationTest.kt:230` → `assertTrue(states.any { it.status == CacheStatus.Caching })`.
  - Tests that enqueue one 500 response: set `manager.retryDelay = {}` and enqueue 4 responses (or a dispatcher returning 500) or use 404 for permanent failure; update request-count expectations.
  - `ContentCachingRollbackIntegrationTest`: set `manager.retryDelay = {}`; `simulatedChannel(failingFileIds)` returning 500 now retries 4 times, so either expect repeated file ids in `servedFileIds` or make the simulated failure 404 for permanent-failure tests; use 404 where the test wants a failed download and 500 where it wants transient recovery. Update assertions accordingly.
  - `ContentCachingManagerTest.kt:366` always-500 interceptor: set `manager.retryDelay = {}` and adjust `verify` counts if any.
- Commit.

- [ ] **Step 4: Run tests and watch them pass**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.content.cache.persistent.ContentCachingIntegrationTest" --tests "org.grakovne.lissen.content.cache.persistent.ContentCachingManagerTest" --tests "org.grakovne.lissen.content.cache.persistent.CacheTempFileTest" 2>&1 | tail -c 4000`
Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/ContentCachingManager.kt app/src/main/kotlin/org/grakovne/lissen/common/InputStreamExtension.kt app/src/main/kotlin/org/grakovne/lissen/channel/common/MediaChannel.kt app/src/main/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/AudiobookshelfChannel.kt app/src/main/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/api/AudioBookShelfApiService.kt app/src/test/kotlin/org/grakovne/lissen/content/cache/persistent app/src/androidTest/kotlin/org/grakovne/lissen/content/cache/persistent/ContentCachingRollbackIntegrationTest.kt
git commit -m "feat(downloads): resume partial files, retry transient failures and keep partial data on pause"
```

---

### Task 26: DownloadCoordinator (collapsed), DownloadActionReceiver, Android 15/16 FGS lifecycle & rich notification

> **v2 note (F6/F16/F17):** Collapse `DownloadQueueController`, `DownloadQueueRunner`, `CachingSessionRegistry`, `ContentCachingProgress`, `DownloadStatusStore`, and dead `ContentCachingExecutor.kt` into `@Singleton DownloadCoordinator` (`runnerMutex`, `StateFlow<Map<String, CacheState>>`, `stopAllAndJoin(suppressPersist = true)`, `clear()`, `clearAllAndDropCache()`, distinct `pause(itemId)`/`pauseSeries(seriesId)`/`pauseAll()`, late-emission guard). Detach FGS (`STOP_FOREGROUND_DETACH` + non-ongoing notification + `stopSelf()`) whenever `!isTransferring()`; `onTimeout` detaches immediately and persists `PAUSED` on `DownloadCoordinator`'s singleton scope (`NonCancellable`). Route Pause/Delete via non-exported `DownloadActionReceiver : BroadcastReceiver` (`goAsync()`); `CACHE_ITEM_ACTION` drains DB queue directly (remove `CACHING_TASK_EXTRA`). Trigger `DownloadQueueRecoveryComponent` on `ProcessLifecycleOwner ON_START` + `networkAvailable` + `authenticated`. Use single test name `ContentCachingNotificationServiceTest.kt` with `GrantPermissionRule.grant(POST_NOTIFICATIONS)` and polling; stateful fake queue in `DownloadCoordinatorTest` (`@OptIn(ExperimentalCoroutinesApi::class)`).

**Files:**
- Create: `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/DownloadQueueRunner.kt`
- Modify: `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/ContentCachingService.kt`, `ContentCachingNotificationService.kt`, `ContentCachingProgress.kt`, `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/api/DownloadQueueRepository.kt` (add `markActive`, `markPaused`, `markError`, `checkpoint`)
- Test: `app/src/test/kotlin/org/grakovne/lissen/content/cache/persistent/DownloadQueueRunnerTest.kt` (new), `app/src/androidTest/kotlin/org/grakovne/lissen/content/cache/persistent/ContentCachingServiceIntegrationTest.kt` (new)

**Interfaces:**
- Produces:
  - `class DownloadQueueRunner @Inject constructor(queue: DownloadQueueRepository, manager: ContentCachingManager, registry: CachingSessionRegistry, progress: ContentCachingProgress, mediaProvider: LissenMediaProvider)` with:
    - `fun startQueued(scope: CoroutineScope)`
    - `suspend fun pause(itemId: String?)`, `suspend fun resume(itemId: String?)`, `suspend fun stop(itemId: String?)`, `suspend fun retryErrors()`
    - `fun isIdle(): Boolean` — `!registry.hasLiveWork() && queue has no QUEUED/ACTIVE rows`
  - `ContentCachingService` actions: `CACHE_ITEM_ACTION`, `ACTION_PAUSE_DOWNLOADS`, `ACTION_RESUME_DOWNLOADS`, `ACTION_DELETE_DOWNLOADS`, `ACTION_RETRY_DOWNLOADS` and extra `EXTRA_ITEM_ID`.

- [ ] **Step 1: Write failing tests**

`DownloadQueueRunnerTest.kt` (JVM with MockK, `runTest`):

```kotlin
class DownloadQueueRunnerTest {
  private val queue = mockk<DownloadQueueRepository>(relaxed = true)
  private val manager = mockk<ContentCachingManager>(relaxed = true)
  private val registry = CachingSessionRegistry()
  private val progress = mockk<ContentCachingProgress>(relaxed = true)
  private val mediaProvider = mockk<LissenMediaProvider>(relaxed = true)
  private val runner = DownloadQueueRunner(queue, manager, registry, progress, mediaProvider)

  private fun item(id: String, state: DownloadQueueState = DownloadQueueState.QUEUED, seriesId: String? = null) =
    DownloadQueueItem(id, "Title $id", seriesId, null, AllItemsDownloadOption, 0.0, "lib", LibraryType.LIBRARY, state, seriesId != null, 0, 0, 0, null, 1, 1)

  @Test
  fun `startQueued runs queued items sequentially and deletes completed rows`() = runTest {
    coEvery { queue.fetchAll() } returns listOf(item("b1", seriesId = "s1"), item("b2", seriesId = "s1"))
    coEvery { mediaProvider.fetchBook("b1", any()) } returns OperationResult.Success(detailedItem("b1"))
    coEvery { mediaProvider.fetchBook("b2", any()) } returns OperationResult.Success(detailedItem("b2"))
    coEvery { manager.cacheMediaItem(any(), any(), any(), any()) } returns flowOf(CacheState(CacheStatus.Completed, 1.0))
    val scope = TestScope(UnconfinedTestDispatcher())
    runner.startQueued(scope)
    scope.advanceUntilIdle()
    coVerifyOrder {
      queue.updateState("b1", DownloadQueueState.ACTIVE, any(), any(), any(), any(), any())
      queue.updateState("b2", DownloadQueueState.ACTIVE, any(), any(), any(), any(), any())
    }
    coVerify { queue.complete("b1") }
    coVerify { queue.complete("b2") }
    assertTrue(runner.isIdle())
  }

  @Test
  fun `pause marks the item paused and emits paused state`() = runTest {
    coEvery { queue.fetchAll() } returns listOf(item("b1"))
    runner.pause("b1")
    coVerify { queue.updateState("b1", DownloadQueueState.PAUSED, any(), any(), any(), any(), any()) }
    coVerify { progress.emit("b1", match { it.status == CacheStatus.Paused }) }
  }

  @Test
  fun `queue error persists the error state and continues with the next item`() = runTest {
    coEvery { queue.fetchAll() } returns listOf(item("b1"), item("b2"))
    coEvery { mediaProvider.fetchBook("b1", any()) } returns OperationResult.Success(detailedItem("b1"))
    coEvery { mediaProvider.fetchBook("b2", any()) } returns OperationResult.Success(detailedItem("b2"))
    coEvery { manager.cacheMediaItem(match { it.id == "b1" }, any(), any(), any()) } returns flowOf(CacheState(CacheStatus.Error, message = "HTTP 500"))
    coEvery { manager.cacheMediaItem(match { it.id == "b2" }, any(), any(), any()) } returns flowOf(CacheState(CacheStatus.Completed, 1.0))
    val scope = TestScope(UnconfinedTestDispatcher())
    runner.startQueued(scope)
    scope.advanceUntilIdle()
    coVerify { queue.updateState("b1", DownloadQueueState.ERROR, any(), any(), any(), "HTTP 500", any()) }
    coVerify { queue.complete("b2") }
  }
}
```

`ContentCachingServiceIntegrationTest.kt` (instrumented, Room in-memory + mock server): starts a real `ContentCachingService` via `context.startForegroundService` against `scripts/mock_abs_server.py`-like local `MockWebServer`? The service uses Hilt-injected real providers (host from prefs), too heavy; instead keep the service tests as the JVM runner tests above and add an instrumentation test for `ContentCachingNotificationService`:
- `updateCachingNotification builds a notification with percent speed eta and pause action` using real `NotificationManager` and reading the notification via `ShadowNotification`? No Robolectric; on device use `NotificationManager.activeNotifications` to inspect extras (`Notification.EXTRA_TEXT`, `EXTRA_TITLE`, `Actions`). Test calls the service with a mocked app context? `NotificationManager` requires real app context; use `ApplicationProvider.getApplicationContext()`, clear notifications, call `service.updateCachingNotification(items)`, then `notificationManager.activeNotifications.single().notification` and assert `extras.getString(Notification.EXTRA_TEXT)` contains `"42%"`, `"3.2 MB/s"`, `"12 min 05 s"`, `actions.size == 2`.

- [ ] **Step 2: Run tests and watch them fail**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.content.cache.persistent.DownloadQueueRunnerTest" 2>&1 | tail -c 4000`
Expected: compilation failure for missing `DownloadQueueRunner`.

- [ ] **Step 3: Implement**

- `DownloadQueueRunner`:
  - `startQueued(scope)`: fetch `queue.fetchAll().filter { it.state == QUEUED && !registry.isScheduled(it.itemId) }`; for each: `queue.updateState(id, ACTIVE, ...)`, `registry.register(id, job, seriesId)`, launch job; if `item.sequential` wrap execution in a shared `Mutex` (sequential series), else run directly. On completion:
    - collect `manager.cacheMediaItem(item.toTask().toDetailedItemForCaching?)` — `ContentCachingManager.cacheMediaItem` needs `DetailedItem`; the runner calls `mediaProvider.fetchBook(item.itemId, item.libraryType)` first (with retry policy; on failure state ERROR), then `manager.cacheMediaItem(detailedItem, item.option, channel, item.currentPosition)` and collects states, updating registry/progress/notification/queue checkpoints (≤1 Hz) and final outcome:
      - `Completed` → `queue.complete(itemId)`, emit Completed, notify.
      - `Paused` → `queue.updateState(itemId, PAUSED, ...)`.
      - `Error` → `queue.updateState(itemId, ERROR, ..., message)`; do not stop other queued items.
    - after completion call `startQueued(scope)` again; `onAllIdle` callback stops the service/notification when `isIdle()`.
  - `pause(itemId)`: `registry.requestPause(itemId)` or `requestPauseSeries` if the item is part of a series; update DB rows; emit paused states.
  - `resume(itemId)`: `registry.requestResume(itemId)`; update DB PAUSED→QUEUED; `startQueued`.
  - `stop(itemId)`: `registry.requestStop(itemId)`; cancel and join jobs; `manager.removePartialFiles(itemId)`; `queue.stop(itemId)`; emit Idle.
  - `retryErrors()`: `queue` ERROR rows → QUEUED, attempts 0; startQueued.
- `ContentCachingService`:
  - inject `DownloadQueueRunner`, `ContentCachingNotificationService`, `CachingSessionRegistry`, `DownloadQueueRepository`, `ContentCachingProgress`.
  - `onStartCommand`: handle all actions; after every action call `updateNotification()` and `finishIfIdle()`. `startForegroundWithProgress` uses current statuses; if no statuses yet, use a default "downloading" notification so the service can start.
  - `finishIfIdle`: if `!registry.hasLiveWork()` → `stopForeground(STOP_FOREGROUND_REMOVE)`, `notificationService.cancel()`, `stopSelf()`.
  - `onTimeout`: persist active/queued rows as PAUSED, emit Paused states, `stopForeground(STOP_FOREGROUND_DETACH)` + `notificationService.updatePausedNotification()` (non-ongoing) + `stopSelf()`. Do not mark Error.
  - `rejectStart`: do not `drainAll`; log, keep rows, `stopSelf()`.
  - `onDestroy`: persist active rows as QUEUED (unless stopping because idle), cancel jobs without emitting Error.
  - Notification updates throttled by `ContentCachingNotificationService` (signature + 1 s).
- `ContentCachingNotificationService`:
  - `updateCachingNotification(items)`: use `DownloadNotificationFormatter().format(items)`; title = if `content.title != null` `context.getString(R.string.notification_content_caching_title_item, content.title)` else `context.getString(R.string.notification_content_caching_title)`; if `titleCount > 1` append ` · ` + `context.getString(R.string.notification_download_queue_suffix, 1, content.titleCount)`; text built from percent/speed/eta strings; `setProgress(100, percent ?: 0, indeterminate)`; actions built with `Notification.Action.Builder(null, title, pendingIntent)` and `PendingIntent.getForegroundService` for `ACTION_PAUSE_DOWNLOADS` / `ACTION_RESUME_DOWNLOADS` / `ACTION_RETRY_DOWNLOADS` / `ACTION_DELETE_DOWNLOADS`. Cache `channelId` in a lazily created field.
  - Remove the hardcoded `items.provideCachingTitles()` usage; keep `NOTIFICATION_ID = 2042025`.
- `ContentCachingProgress`: `MutableSharedFlow<Pair<String, CacheState>>(replay = 1, extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)`.
- Strings: add the notification strings listed in the File Map.
- Update `ContentCachingRollbackIntegrationTest` if it constructs `ContentCachingManager` with new default params (no change needed if defaults are internal vars).

- [ ] **Step 4: Run tests and watch them pass**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.content.cache.persistent.DownloadQueueRunnerTest" --tests "org.grakovne.lissen.content.cache.persistent.ContentCachingIntegrationTest" 2>&1 | tail -c 4000`
Expected: `BUILD SUCCESSFUL`. Also build and run `ContentCachingNotificationServiceTest` via the emulator script.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent app/src/main/res/values/strings.xml app/src/test/kotlin/org/grakovne/lissen/content/cache/persistent/DownloadQueueRunnerTest.kt app/src/androidTest/kotlin/org/grakovne/lissen/content/cache/persistent/ContentCachingNotificationServiceTest.kt
git commit -m "feat(downloads): persist and run the download queue with pause, resume and delete"
```

---

### Task 27: CachingModelView, download UI and removal paths

**Files:**
- Modify: `app/src/main/kotlin/org/grakovne/lissen/viewmodel/CachingModelView.kt`, `app/src/main/kotlin/org/grakovne/lissen/ui/screens/player/composable/DownloadsComposable.kt`, `DownloadsComposable` caller in `NavigationBarComposable.kt`, `app/src/main/kotlin/org/grakovne/lissen/ui/screens/settings/advanced/cache/CachedItemsSettingsScreen.kt`, `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/ContentAutoCachingService.kt`, `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/ContentCachingManager.kt` (`removeAllPartialFiles`), `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/api/CachedBookRepository.kt` (`removeBook`, `dropCache`), `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/dao/CachedBookDao.kt`
- Test: `app/src/test/kotlin/org/grakovne/lissen/viewmodel/CachingModelViewTest.kt` (extend), `app/src/androidTest/kotlin/org/grakovne/lissen/ui/screens/player/composable/DownloadsComposableTest.kt` (extend), `app/src/androidTest/kotlin/org/grakovne/lissen/content/cache/persistent/ContentCachingRollbackIntegrationTest.kt` (add removal test)

**Interfaces:**
- Produces:
  - `CachingModelView.cache(mediaItem, currentPosition, option)` persists via `DownloadQueueRepository` and starts `ContentCachingService`
  - `CachingModelView.cacheSeries(mediaItem: DetailedItem)` and `cacheSeries(seriesId, seriesTitle, libraryId, libraryType)` enqueue unfinished books (`includeFinished = true` + finished set)
  - `CachingModelView.pause(itemId)`, `resume(itemId)`, `stop(itemId)`, `remove(itemId)`, `pauseSeries(seriesId)`, `resumeSeries(seriesId)`, `stopSeries(seriesId)`, `removeSeries(seriesId)`, `retry(itemId)`
  - `ContentCachingManager.removeAllPartialFiles()`
  - `CachedBookRepository.removeBook(bookId)` keeps `media_progress` when `catalog_books` contains the book; `CachedBookDao.dropCache()` deletes only `media_progress` rows not present in `catalog_books`

- [ ] **Step 1: Write failing tests**

Add to `CachingModelViewTest.CacheSeries`:

```kotlin
    @Test
    fun `enqueues unfinished books of the series and skips finished ones`() {
      coEvery { mediaProvider.fetchSeriesItems("lib-1", "series-1", LibraryType.LIBRARY, includeFinished = true) } returns
        OperationResult.Success(listOf(book("book-1", "Saga #1"), book("book-2", "Saga #2"), book("book-3", "Saga #3")))
      coEvery { localCacheRepository.fetchFinishedBookIds(any()) } returns setOf("book-2")

      viewModel.cacheSeries(detailedItem(series = listOf(BookSeries("1", "Saga", "series-1"))))

      coVerify {
        downloadQueueRepository.enqueueSeries(
          seriesId = "series-1",
          seriesTitle = "Saga",
          libraryId = "lib",
          libraryType = LibraryType.LIBRARY,
          books = listOf("book-1" to "Book book-1", "book-3" to "Book book-3"),
        )
      }
    }
```

Add to `CachingModelViewTest`:

```kotlin
    @Test
    fun `pause delegates to the download queue controller`() =
      runTest {
        viewModel.pause("book-1")
        coVerify { downloadQueueController.pause("book-1") }
      }

    @Test
    fun `remove delegates to the download queue controller`() =
      runTest {
        viewModel.remove("book-1")
        coVerify { downloadQueueController.remove("book-1") }
      }
```

Add to `DownloadsComposableTest`:

```kotlin
  @Test
  fun pauseResumeDeleteControlsCallBack() {
    var paused = 0
    var resumed = 0
    var deleted = 0
    composeRule.setContent {
      DownloadsComposable(
        isForceCache = false, libraryType = LibraryType.LIBRARY, hasCachedEpisodes = true,
        cachingInProgress = true, downloadState = CacheState(CacheStatus.Caching, 0.4),
        chaptersCount = 1, maxChaptersCount = 5, onChaptersCountChanged = {},
        onRequestedDownload = {}, onRequestedStop = { deleted++ }, onRequestedDrop = { deleted++ },
        onRequestedPause = { paused++ }, onRequestedResume = { resumed++ }, onDismissRequest = {},
      )
    }
    composeRule.onNodeWithTag("downloadPauseButton").performClick()
    assertEquals(1, paused)
  }
```

Add to `ContentCachingRollbackIntegrationTest` (or a new `CachedBookRepositoryTest` unit case):

```kotlin
  @Test
  fun removeBookKeepsProgressWhenBookIsInCatalog() = runBlocking {
    // CachedBookRepositoryTest with mocked dao:
    coEvery { bookDao.fetchBook("b1") } returns entity("b1")
    coEvery { catalogDao.exists("b1") } returns true
    repository.removeBook("b1")
    coVerify(exactly = 0) { bookDao.deleteMediaProgress("b1") }
    coVerify { bookDao.deleteBook(any()) }
  }
```

- [ ] **Step 2: Run tests and watch them fail**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.viewmodel.CachingModelViewTest" 2>&1 | tail -c 4000`
Expected: compilation failure for new constructor/methods.

- [ ] **Step 3: Implement**

- `CachingModelView`:
  - add `private val downloadQueueRepository: DownloadQueueRepository` and `private val downloadQueueController: DownloadQueueController` to the constructor (update `CachingModelViewTest` setup and any production callers);
  - `cache(mediaItem, currentPosition, option)`: call `downloadQueueController.enqueueBook(BookActionTarget(bookId = mediaItem.id, title = mediaItem.title, libraryId = mediaItem.libraryId, libraryType = mediaItem.libraryType))` with the chosen option/position (extend `DownloadQueueController.enqueueBook` with `option` and `currentPosition` params).
  - `cacheSeries(mediaItem)` → `cacheSeries(series.id, series.name, mediaItem.libraryId, mediaItem.libraryType)`;
  - `cacheSeries(seriesId, seriesTitle, libraryId, libraryType)`: fetch `mediaProvider.fetchSeriesItems(libraryId, seriesId, libraryType, includeFinished = true)`, filter out `fetchFinishedBookIds(ordered)` and already queued; call `downloadQueueController.enqueueSeries(SeriesActionTarget(seriesId, seriesTitle, libraryId, libraryType), books)` (or repository + service start); on empty result emit Error as today.
  - `pause`/`resume`/`stop`/`remove` and series variants delegate to `DownloadQueueController`.
  - `getProgress(bookId)` seeds from `ContentCachingProgress` latest state if present, else `CacheState(Idle)`; expose `observeStatus(bookId): StateFlow<CacheState>` backed by `_bookCachingProgress`.
  - observe singleton `DownloadCoordinator.statuses` directly (remove `_bookCachingProgress` and impossible `@HiltViewModel` call from `AccountDataResetter`; rewrite `CachingModelViewTest.kt:306-397` and fix title assertions `"book-1" to "book-1"`; route `dropAllCache()` through `DownloadCoordinator.clearAllAndDropCache()`; preserve `"Download book"`, `"Entire book"`, and `testTag("downloadOptionEntireSeries")` for R8 `PlayerTabsFlowE2ETest`).
- `ContentCachingManager.removeAllPartialFiles()`: walk the active storage root and delete files ending with `.part`.
- `CachedBookRepository.removeBook`: call `bookDao.isInCatalog(bookId)` (`SELECT EXISTS(SELECT 1 FROM catalog_books WHERE id = :bookId)`) — do NOT inject `CatalogDao` (avoids churn across `CachedBookRepositoryTest`/`CachedBookGroupingTest`/`ContentCachingRollbackIntegrationTest`). `CachedBookDao.dropCache()`: replace `dropMediaProgress()` with `DELETE FROM media_progress WHERE bookId NOT IN (SELECT id FROM catalog_books)`.
- `CachedItemsSettingsScreen`: per-item row shows `Paused`/error message/speed when present; `dropCache` item action routes through `cachingModelView.remove(item.id)`; add pause/resume controls when a queue row exists.
- `DownloadsComposable`: add optional params `downloadState: CacheState = CacheState(CacheStatus.Idle)`, `onRequestedPause: () -> Unit = {}`, `onRequestedResume: () -> Unit = {}`; show a progress/status row with percent (and speed/ETA when present) with `testTag("downloadProgressText")`; show Pause (`testTag("downloadPauseButton")`) while `Caching`, Resume (`testTag("downloadResumeButton")`) while `Paused`, Retry (`testTag("downloadRetryButton")`) on `Error`, and Delete (`testTag("downloadDeleteButton")`) on `Paused`/`Error`/`Completed`; `NavigationBarComposable` passes `cacheProgress` and the new callbacks.
- `ContentAutoCachingService`: replace the raw `ContentCachingService` intent with `downloadQueueController.enqueueBook(...)` (with the chosen auto-download option and current position) so auto-cache is persisted and controllable.
- `CachedItemsSettingsScreen` and `NavigationBarComposable` removal calls route through `CachingModelView.remove(...)`/`stop(...)` so `.part`/queue/service state are cleaned up.

- [ ] **Step 4: Run tests and watch them pass**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.viewmodel.CachingModelViewTest" 2>&1 | tail -c 4000` → `BUILD SUCCESSFUL`.
Assemble APKs and run `UI_SHARD=compose COMPOSE_CLASSES="org.grakovne.lissen.ui.screens.player.composable.DownloadsComposableTest" UI_MIN_TESTS=1 UI_MIN_COMPOSE_PNGS=0 bash scripts/ui_emulator_check.sh --skip-build` → all pass.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/viewmodel/CachingModelView.kt app/src/main/kotlin/org/grakovne/lissen/ui/screens/player/composable/DownloadsComposable.kt app/src/main/kotlin/org/grakovne/lissen/ui/screens/player/composable/NavigationBarComposable.kt app/src/main/kotlin/org/grakovne/lissen/ui/screens/settings/advanced/cache/CachedItemsSettingsScreen.kt app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent app/src/test/kotlin/org/grakovne/lissen/viewmodel/CachingModelViewTest.kt app/src/androidTest/kotlin/org/grakovne/lissen/ui/screens/player/composable/DownloadsComposableTest.kt app/src/androidTest/kotlin/org/grakovne/lissen/content/cache/persistent/ContentCachingRollbackIntegrationTest.kt
git commit -m "feat(downloads): expose queue controls in the downloads UI"
```

---

## Phase 5 — Caching and offline

### Task 28: Disk HTTP cache, TTL interceptors, offline fallback and refresh scope

**Files:**
- Create: `app/src/main/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/api/ApiHttpCache.kt`, `ApiCachePolicy.kt`, `ResponseCacheInterceptor.kt`, `OfflineFallbackInterceptor.kt`, `RefreshScope.kt`, `RefreshInterceptor.kt`
- Modify: `app/src/main/kotlin/org/grakovne/lissen/channel/common/OkHttpClient.kt`, `app/src/main/kotlin/org/grakovne/lissen/channel/common/ApiClient.kt`, `app/src/main/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/api/AudioBookShelfApiService.kt` (clients + `ChannelClients.downloadHttp`), `app/src/main/kotlin/org/grakovne/lissen/content/LissenMediaProvider.kt` (`refreshScope`, `apiHttpCache`, `revalidating`), `app/src/main/kotlin/org/grakovne/lissen/ui/screens/library/LibraryScreen.kt` (`refreshContent` wraps `refreshLibraryContent` in `libraryViewModel.revalidating`), `app/src/main/kotlin/org/grakovne/lissen/viewmodel/LibraryViewModel.kt` (`suspend fun <T> revalidating(block: suspend () -> T): T`), `app/src/main/kotlin/org/grakovne/lissen/content/LissenMediaProvider.kt` (`fetchBookFromServer` wraps its channel calls in `refreshScope.revalidating`), `app/src/main/kotlin/org/grakovne/lissen/content/outbox/AccountDataResetter.kt` (`apiHttpCache.evictAll()`)
- Test: `app/src/test/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/api/ApiCachePolicyTest.kt` (new), `HttpCacheIntegrationTest.kt` (new), `app/src/test/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/api/AudioBookShelfApiServiceClientCacheTest.kt` (update + assert download client has no cache)

**Interfaces:**
- Produces:
  - `@Singleton class ApiHttpCache` with `val cache: Cache`, `fun evictAll()`, `fun evictProgressPaths(): Int` (removes URLs whose path is `/api/me`, starts with `/api/me/progress/`, or ends with `/personalized`); `internal constructor(cache: Cache)` for tests; constants `CACHE_DIR = "http_cache"`, `MAX_SIZE_BYTES = 64L * 1024 * 1024`.
  - `object ApiCachePolicy { const val METADATA_TTL_SECONDS = 3_600; const val PROGRESS_TTL_SECONDS = 60; fun ttlSeconds(path: String): Int; fun isProgressPath(path: String): Boolean }`
  - `class ResponseCacheInterceptor : Interceptor` (network interceptor)
  - `class OfflineFallbackInterceptor(private val networkAvailable: () -> Boolean) : Interceptor` (application interceptor)
  - `@Singleton class RefreshScope` with `val isActive: Boolean` and `suspend fun <T> revalidating(block: suspend () -> T): T`
  - `class RefreshInterceptor(private val refreshScope: RefreshScope) : Interceptor` (application interceptor adding `Cache-Control: max-age=0` when active and request is `Cacheable` GET)
  - `AudioBookShelfApiService.ChannelClients(api, http, downloadHttp = http.newBuilder().cache(null).build())`; `provideHttpClient()` returns `downloadHttp`.

- [ ] **Step 1: Write failing tests**

`ApiCachePolicyTest.kt`:

```kotlin
package org.grakovne.lissen.channel.audiobookshelf.common.api

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ApiCachePolicyTest {
  @Test
  fun `library metadata paths use the metadata ttl`() {
    assertEquals(3_600, ApiCachePolicy.ttlSeconds("/api/libraries"))
    assertEquals(3_600, ApiCachePolicy.ttlSeconds("/api/libraries/lib-1/items"))
    assertEquals(3_600, ApiCachePolicy.ttlSeconds("/api/items/book-1"))
  }

  @Test
  fun `progress carrying paths use the progress ttl`() {
    assertEquals(60, ApiCachePolicy.ttlSeconds("/api/me"))
    assertEquals(60, ApiCachePolicy.ttlSeconds("/api/me/progress/book-1"))
    assertEquals(60, ApiCachePolicy.ttlSeconds("/api/libraries/lib-1/personalized"))
  }

  @Test
  fun `progress path predicate`() {
    assertTrue(ApiCachePolicy.isProgressPath("/api/me"))
    assertTrue(ApiCachePolicy.isProgressPath("/api/me/progress/book-1"))
    assertTrue(ApiCachePolicy.isProgressPath("/api/libraries/lib-1/personalized"))
    assertFalse(ApiCachePolicy.isProgressPath("/api/libraries/lib-1/items"))
  }
}
```

`HttpCacheIntegrationTest.kt`:

```kotlin
package org.grakovne.lissen.channel.audiobookshelf.common.api

import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Cache
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException

class HttpCacheIntegrationTest {
  private val server = MockWebServer()

  @TempDir lateinit var cacheDir: File

  private var online = true
  private val refreshScope = RefreshScope()
  private lateinit var client: OkHttpClient

  @BeforeEach
  fun setUp() {
    server.start()
    client =
      OkHttpClient
        .Builder()
        .cache(Cache(File(cacheDir, "http_cache"), 10L * 1024 * 1024))
        .addInterceptor(RefreshInterceptor(refreshScope))
        .addInterceptor(OfflineFallbackInterceptor { online })
        .addNetworkInterceptor(ResponseCacheInterceptor())
        .build()
  }

  @AfterEach
  fun tearDown() {
    runCatching { server.close() }
  }

  private fun request(path: String = "/api/libraries") =
    Request
      .Builder()
      .url(server.url(path))
      .tag(Cacheable::class.java, Cacheable())
      .build()

  private fun ok(
    body: String = "body",
    cacheControl: String? = null,
  ) = MockResponse
    .Builder()
    .code(200)
    .addHeader("ETag", "\"v1\"")
    .apply { cacheControl?.let { addHeader("Cache-Control", it) } }
    .body(body)
    .build()

  @Test
  fun `second get is served from the disk cache without a network call`() =
    runBlocking {
      server.enqueue(ok())

      val first = client.newCall(request()).execute().use { it.body.string() }
      val second = client.newCall(request()).execute().use { it.body.string() }

      assertEquals("body", first)
      assertEquals("body", second)
      assertEquals(1, server.requestCount)
    }

    @Test
  fun `metadata response gets a 3600 second cache control header`() =
    runBlocking {
      server.enqueue(ok())

      val response = client.newCall(request()).execute()
      response.use { assertEquals("private, max-age=3600", it.headers["Cache-Control"]) }
    }

  @Test
  fun `personalized response gets a 60 second cache control header`() =
    runBlocking {
      server.enqueue(ok())

      val response = client.newCall(request("/api/libraries/lib-1/personalized")).execute()
      response.use { assertEquals("private, max-age=60", it.headers["Cache-Control"]) }
    }

  @Test
  fun `expired entry revalidates with etag and returns the cached body`() =
    runBlocking {
      server.enqueue(ok(cacheControl = "max-age=0"))
      server.enqueue(MockResponse.Builder().code(304).addHeader("ETag", "\"v1\"").build())

      client.newCall(request()).execute().use { it.body.string() }
      val second = client.newCall(request()).execute().use { it.body.string() }

      assertEquals("body", second)
      assertEquals(null, server.takeRequest().headers["If-None-Match"])
      assertEquals("W/\"v1\"", server.takeRequest().headers["If-None-Match"])
    }

  @Test
  fun `offline serves a stale cached response when network is unavailable`() =
    runBlocking {
      server.enqueue(ok(cacheControl = "max-age=0"))
      client.newCall(request()).execute().use { it.body.string() }

      online = false
      val second = client.newCall(request()).execute().use { it.body.string() }

      assertEquals("body", second)
      assertEquals(1, server.requestCount)
    }

  @Test
  fun `offline cache miss throws IOException`() {
    online = false
    assertThrows(IOException::class.java) { client.newCall(request()).execute() }
  }

  @Test
  fun `network failure falls back to the cached response`() =
    runBlocking {
      server.enqueue(ok(cacheControl = "max-age=0"))
      client.newCall(request()).execute().use { it.body.string() }
      server.close()

      val second = client.newCall(request()).execute().use { it.body.string() }

      assertEquals("body", second)
    }

  @Test
  fun `refresh scope revalidates a fresh entry`() =
    runBlocking {
      server.enqueue(ok(body = "old"))
      server.enqueue(ok(body = "new"))

      client.newCall(request()).execute().use { it.body.string() }
      val refreshed = refreshScope.revalidating { client.newCall(request()).execute().use { it.body.string() } }

      assertEquals("new", refreshed)
      assertEquals(2, server.requestCount)
    }

  @Test
  fun `evicting the cache forces the next call to hit the network`() =
    runBlocking {
      server.enqueue(ok(body = "first"))
      server.enqueue(ok(body = "second"))

      client.newCall(request()).execute().use { it.body.string() }
      client.cache?.evictAll()
      val second = client.newCall(request()).execute().use { it.body.string() }

      assertEquals("second", second)
      assertEquals(2, server.requestCount)
    }
}
```

Update `AudioBookShelfApiServiceClientCacheTest` to pass `apiHttpCache = ApiHttpCache(Cache(tempDir...))` and `refreshScope = RefreshScope()`, and add to the download-client test:

```kotlin
  @Test
  fun `download client does not use the api http cache`() =
    runTest {
      makeSuccessfulRequest()
      assertNull(service.provideHttpClient()?.cache)
    }
```

- [ ] **Step 2: Run tests and watch them fail**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.channel.audiobookshelf.common.api.ApiCachePolicyTest" --tests "org.grakovne.lissen.channel.audiobookshelf.common.api.HttpCacheIntegrationTest" 2>&1 | tail -c 4000`
Expected: compilation failure for missing classes.

- [ ] **Step 3: Implement**

- **2-file HTTP cache (`ApiHttpCache.kt` + `ApiCacheInterceptors.kt`):** Hilt constructor creates `Cache(File(context.cacheDir, "http_cache"), 64 MB)`; `evictProgressPaths()` runs under a lock on `Dispatchers.IO` inside `runCatching` and removes matching entries via `cache.urls()` **`MutableIterator.remove()`** (OkHttp 5.5.1 has no public `remove(String)`), parsing `encodedPath` with `toHttpUrlOrNull()` and matching subpath-safe `endsWith("/api/me") || contains("/api/me/progress/") || endsWith("/personalized")`; bypass `ConditionalCache.put` on the disk-cached client; guard `OfflineFallbackInterceptor` with `!hostProvider.hasAlternateHost()` so dead LAN URLs still fail over; inject `NetworkService` into `AudioBookShelfApiService` (update all 4 test constructors + `git add ContentCachingIntegrationTest.kt`); set `.cache(null).readTimeout(30, SECONDS).connectTimeout(20, SECONDS)` on `downloadHttp` + real `createClients` cache-isolation test; test weak `ETag: W/"..."` + `Authorization: Bearer ...`.
- `ApiCachePolicy`: TTL rules above; `MCachePolicy.isProgressPath`.
- `ResponseCacheInterceptor`: network interceptor; only for requests tagged `Cacheable` and successful responses without a `Cache-Control` header; rewrites with `private, max-age=<ttl>`.
- `OfflineFallbackInterceptor`: as in design §11.1; on `only-if-cached` 504 response close it and throw `IOException("Offline cache miss")` (or rethrow the original `IOException` on the retry path).
- `RefreshScope` + `RefreshInterceptor`: application interceptor adds `Cache-Control: max-age=0` when `refreshScope.isActive && request.tag(Cacheable::class.java) != null && request.method == "GET"` and the request has no `Cache-Control` header yet.
- `OkHttpClient.createOkHttpClient`: add optional parameters `cache: Cache? = null, refreshScope: RefreshScope? = null, networkAvailable: (() -> Boolean)? = null, cacheResponses: Boolean = false`; apply `.cache(cache)` and the three interceptors when `cacheResponses` is true.
- `ApiClient`: add the same optional parameters and pass them to `createOkHttpClient`.
- `AudioBookShelfApiService`:
  - constructor gains `apiHttpCache: ApiHttpCache` and `refreshScope: RefreshScope`;
  - `createClients` creates `ApiClient(..., cache = apiHttpCache.cache, refreshScope = refreshScope, networkAvailable = { networkService.isNetworkAvailable() }, cacheResponses = true)` and drops `ConditionalCacheInterceptor` from the interceptors list;
  - `ChannelClients` gains `downloadHttp: OkHttpClient = http.newBuilder().cache(null).build()`; `provideHttpClient()` returns `downloadHttp`.
- `LissenMediaProvider`: constructor gains `catalogRepository: CatalogRepository`, `refreshScope: RefreshScope`, `apiHttpCache: ApiHttpCache`; add `suspend fun <T> revalidating(block: suspend () -> T): T = refreshScope.revalidating { block() }`; `invalidateProgressCache()` = `conditionalCache.invalidateAll(); apiHttpCache.evictProgressPaths()`; update `fetchBookFromServer` to `refreshScope.revalidating { ... }`.
- `LibraryViewModel`: add `suspend fun <T> revalidating(block: suspend () -> T): T = mediaChannel.revalidating(block)`; `LibraryScreen.refreshContent` wraps `refreshLibraryContent` in `libraryViewModel.revalidating { ... }`.
- `AccountDataResetter`: constructor gains `apiHttpCache: ApiHttpCache`; `reset()` calls `apiHttpCache.evictAll()` after `conditionalCache.invalidateAll()`; update `AccountDataResetterTest` constructor and verify `apiHttpCache.evictAll()`.
- Update `LissenMediaProviderTest`, `AudioBookshelfRepositoryIntegrationTest`, `AudioBookShelfApiServiceClientCacheTest`, `ConditionalCacheIntegrationTest`, `ContentCachingIntegrationTest` for the new `AudioBookShelfApiService` / `LissenMediaProvider` constructor parameters (use `RefreshScope()` and `ApiHttpCache(Cache(tmpDir, ...))`).

- [ ] **Step 4: Run tests and watch them pass**

Run the command from Step 2 plus `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.channel.audiobookshelf.common.api.*" --tests "org.grakovne.lissen.content.LissenMediaProviderTest" 2>&1 | tail -c 4000`
Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/api app/src/main/kotlin/org/grakovne/lissen/channel/common/OkHttpClient.kt app/src/main/kotlin/org/grakovne/lissen/channel/common/ApiClient.kt app/src/main/kotlin/org/grakovne/lissen/content/LissenMediaProvider.kt app/src/main/kotlin/org/grakovne/lissen/ui/screens/library/LibraryScreen.kt app/src/main/kotlin/org/grakovne/lissen/viewmodel/LibraryViewModel.kt app/src/main/kotlin/org/grakovne/lissen/content/outbox/AccountDataResetter.kt app/src/test/kotlin/org/grakovne/lissen/channel/audiobookshelf/common/api app/src/test/kotlin/org/grakovne/lissen/content/LissenMediaProviderTest.kt
git commit -m "feat(cache): add a disk-backed conditional HTTP cache with offline fallback"
```

---

### Task 29: Persistent cover cache and pruning

> **v2 note (F23/F25):** Annotate `@Singleton class CoverCachePruner @Inject constructor(...)` (update `GroupCoverProviderTest`), pass `@TempDir` to debounce test, and keep full-res cover keys unchanged (or key resized thumbnails by `"${itemId}_w$width"`).

**Files:**
- Create: `app/src/main/kotlin/org/grakovne/lissen/content/cache/temporary/CoverCachePruner.kt`
- Modify: `app/src/main/kotlin/org/grakovne/lissen/content/cache/temporary/ShortTermCacheStorageProperties.kt`, `CachedCoverProvider.kt`, `GroupCoverProvider.kt`
- Test: `app/src/test/kotlin/org/grakovne/lissen/content/cache/temporary/CoverCachePrunerTest.kt` (new), `ShortTermCacheStoragePropertiesTest.kt` (update), `GroupCoverProviderTest.kt` (update)

**Interfaces:**
- Produces:
  - `class CoverCachePruner(private val maxBytes: Long = 200L * 1024 * 1024, private val pruneToRatio: Double = 0.9, private val debounceBytes: Long = 4L * 1024 * 1024, private val debounceMillis: Long = 60_000L)` with:
    - `fun shouldPrune(folder: File, bytesWrittenSincePrune: Long, lastPruneAt: Long, now: Long): Boolean`
    - `fun prune(folder: File): Int` — returns number of deleted files
- `CachedCoverProvider` / `GroupCoverProvider` use one shared `Mutex` and the pruner after successful cache writes.

- [ ] **Step 1: Write failing tests**

`CoverCachePrunerTest.kt`:

```kotlin
package org.grakovne.lissen.content.cache.temporary

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class CoverCachePrunerTest {
  @Test
  fun `prunes oldest files until under the cap`(
    @TempDir dir: File,
  ) {
    val pruner = CoverCachePruner(maxBytes = 100, pruneToRatio = 0.5)
    val old = File(dir, "old").apply { writeBytes(ByteArray(40)); setLastModified(1_000L) }
    val middle = File(dir, "middle").apply { writeBytes(ByteArray(40)); setLastModified(2_000L) }
    val newest = File(dir, "newest").apply { writeBytes(ByteArray(40)); setLastModified(3_000L) }

    val deleted = pruner.prune(dir)

    assertEquals(2, deleted)
    assertFalse(old.exists())
    assertFalse(middle.exists())
    assertTrue(newest.exists())
  }

  @Test
  fun `does not prune under the cap`(
    @TempDir dir: File,
  ) {
    CoverCachePruner(maxBytes = 100).prune(dir).let { assertEquals(0, it) }
  }

  @Test
  fun `waits for the debounce bytes or time`() {
    val pruner = CoverCachePruner(debounceBytes = 4 * 1024 * 1024, debounceMillis = 60_000L)
    val folder = File("/tmp/any")
    assertFalse(pruner.shouldPrune(folder, bytesWrittenSincePrune = 1_000L, lastPruneAt = 0L, now = 1_000L))
    assertTrue(pruner.shouldPrune(folder, bytesWrittenSincePrune = 4 * 1024 * 1024, lastPruneAt = 0L, now = 1_000L))
    assertTrue(pruner.shouldPrune(folder, bytesWrittenSincePrune = 1_000L, lastPruneAt = 0L, now = 60_001L))
  }
}
```

Update `ShortTermCacheStoragePropertiesTest`: replace `externalCacheDir` with `cacheDir`; add `externalCacheDirIsNotUsed`; drop the old fallback test. Update `GroupCoverProviderTest` to inject a mocked or real `CoverCachePruner` that deletes nothing (`every { properties.provideGroupCoverCacheFolder() } returns dir` etc.).

- [ ] **Step 2: Run tests and watch them fail**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.content.cache.temporary.CoverCachePrunerTest" --tests "org.grakovne.lissen.content.cache.temporary.ShortTermCacheStoragePropertiesTest" 2>&1 | tail -c 4000`
Expected: compilation failure for missing `CoverCachePruner`.

- [ ] **Step 3: Implement**

- `ShortTermCacheStorageProperties.baseFolder()` → `context.cacheDir` (keep the same folder names).
- `CoverCachePruner.prune(folder)`: sum file sizes; if `<= maxBytes` return 0; sort files ascending by `lastModified()` (tie by name), delete until size `<= maxBytes * pruneToRatio`; return deleted count; skip missing files.
- `CachedCoverProvider`/`GroupCoverProvider`: add a companion/process-wide `Mutex` (or inject a `CoverCachePruner` and `Mutex`), call `shouldPrune` after a successful write and run `prune(folder)` inside `withContext(Dispatchers.IO)` under the mutex; update `lastPruneAt` and `bytesWrittenSincePrune` fields.
- Optional: pass a thumbnail width (`width = 256`) when fetching list/series covers (`CachedCoverProvider.provideCover(..., width = null)` → `channel.fetchBookCover(itemId, width)`), keeping `null` for player/group covers; if included, add a `width` parameter to `LissenMediaProvider.fetchBookCover`.
- Update `ShortTermCacheStoragePropertiesTest` to mock `cacheDir`, assert path starts with it and file name matches `[0-9a-f]{64}`; remove `externalCacheDir` expectations.

- [ ] **Step 4: Run tests and watch them pass**

Run the command from Step 2 plus `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.content.cache.temporary.*" 2>&1 | tail -c 4000`
Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/content/cache/temporary app/src/test/kotlin/org/grakovne/lissen/content/cache/temporary
git commit -m "feat(cache): keep covers in app storage with a size-capped pruner"
```

---

### Task 30: CatalogSyncService and opportunistic catalogue upserts

> **v2 note (F20/F23):** Inject `RefreshScope` (wrap forced sync in `revalidating`), use `AtomicLong` for `sessionGeneration` re-checked inside `mutex.withLock` before commit, call `catalogRepository.markSynced(libraryId, now)`, fix `CatalogSyncServiceTest` (`flowOf(true)` for `authenticatedFlow`, `getPreferredLibrary()` returning `PODCAST`, `testScheduler.runCurrent()` before `cancel()`, `resetMain` import, `@OptIn(ExperimentalCoroutinesApi::class)`), guard opportunistic upserts against podcasts and merge non-destructively (plus `fetchContinueListening` upsert), update `LibraryGridScreenTest.kt:113`, and include `LibraryViewModel.kt`, `LibraryScreen.kt`, `LibraryViewModelTest.kt`, `LibraryGridScreenTest.kt` in `git add`.

**Files:**
- Create: `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/CatalogSyncService.kt`, `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/CatalogSyncModule.kt`
- Modify: `app/src/main/kotlin/org/grakovne/lissen/content/LissenMediaProvider.kt` (add `fetchAllLibraryItems`, `fetchAllLibrarySeriesCollapsed`, opportunistic upserts hooks), `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/api/CatalogRepository.kt` (`applyRemoteProgress(libraryId, progress, pendingBookIds)`), `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/dao/CatalogDao.kt` (needed queries), `app/src/main/kotlin/org/grakovne/lissen/viewmodel/LibraryViewModel.kt` (inject `CatalogSyncService`, add `fun requestCatalogSync() { catalogSyncService.requestSync(force = true) }`), `app/src/main/kotlin/org/grakovne/lissen/ui/screens/library/LibraryScreen.kt` (`refreshContent` calls `libraryViewModel.requestCatalogSync()`)
- Test: `app/src/test/kotlin/org/grakovne/lissen/content/cache/persistent/CatalogSyncServiceTest.kt` (new), `app/src/test/kotlin/org/grakovne/lissen/content/LissenMediaProviderTest.kt` (extend), `app/src/test/kotlin/org/grakovne/lissen/viewmodel/LibraryViewModelTest.kt` (constructor update)

**Interfaces:**
- Produces:
  - `@Singleton class CatalogSyncService @Inject constructor(mediaProvider: LissenMediaProvider, catalogRepository: CatalogRepository, libraryPreferences: LibraryPreferences, networkService: NetworkService, sessionPreferences: SessionPreferences, pendingActionRepository: PendingActionRepository) : RunningComponent`:
    - `fun onCreate()`
    - `fun requestSync(force: Boolean = false)`
    - `suspend fun syncOnce(force: Boolean = false): Boolean` — true when a sync completed
    - `suspend fun cancel()`
  - `LissenMediaProvider.fetchAllLibraryItems(libraryId): OperationResult<PagedItems<Book>>`
  - `LissenMediaProvider.fetchAllLibrarySeriesCollapsed(libraryId): OperationResult<PagedItems<LibraryEntry>>`
  - `LibraryViewModel.catalogSyncService` injection (constructor gains `catalogSyncService: CatalogSyncService`) and `LibraryViewModel.requestCatalogSync()`

- [ ] **Step 1: Write failing test**

```kotlin
package org.grakovne.lissen.content.cache.persistent

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.common.NetworkService
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.cache.persistent.api.CatalogRepository
import org.grakovne.lissen.content.cache.persistent.api.PendingActionRepository
import org.grakovne.lissen.domain.Library
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class CatalogSyncServiceTest {
  private val mediaProvider = mockk<LissenMediaProvider>()
  private val catalogRepository = mockk<CatalogRepository>(relaxed = true)
  private val libraryPreferences = mockk<LibraryPreferences>(relaxed = true)
  private val networkService = mockk<NetworkService>(relaxed = true)
  private val sessionPreferences = mockk<SessionPreferences>(relaxed = true)
  private val pendingActionRepository = mockk<PendingActionRepository>(relaxed = true)

  private lateinit var service: CatalogSyncService

  @BeforeEach
  fun setUp() {
    Dispatchers.setMain(UnconfinedTestDispatcher())
    every { libraryPreferences.getPreferredLibrary() } returns Library("lib-1", "Audiobooks", LibraryType.LIBRARY)
    every { libraryPreferences.getPreferredLibraryType() } returns LibraryType.LIBRARY
    coEvery { catalogRepository.lastSyncedAt("lib-1") } returns null
  }

  @AfterEach
  fun tearDown() = Dispatchers.resetMain()

  @Test
  fun `sync fetches collapsed series before items and replaces the catalogue`() = runTest {
    service = CatalogSyncService(mediaProvider, catalogRepository, libraryPreferences, networkService, sessionPreferences, pendingActionRepository)
    coEvery { mediaProvider.fetchAllLibrarySeriesCollapsed("lib-1") } returns OperationResult.Success(org.grakovne.lissen.domain.PagedItems(emptyList(), 0, 0))
    coEvery { mediaProvider.fetchAllLibraryItems("lib-1") } returns OperationResult.Success(org.grakovne.lissen.domain.PagedItems(emptyList(), 0, 0))
    coEvery { mediaProvider.fetchMediaProgress() } returns OperationResult.Success(emptyList())

    assertTrue(service.syncOnce(force = true))

    coVerifyOrder {
      mediaProvider.fetchAllLibrarySeriesCollapsed("lib-1")
      mediaProvider.fetchAllLibraryItems("lib-1")
      mediaProvider.fetchMediaProgress()
      catalogRepository.replaceCatalog("lib-1", any(), any(), any())
    }
  }

  @Test
  fun `fresh catalogue is skipped unless forced`() = runTest {
    service = CatalogSyncService(mediaProvider, catalogRepository, libraryPreferences, networkService, sessionPreferences, pendingActionRepository)
    coEvery { catalogRepository.lastSyncedAt("lib-1") } returns System.currentTimeMillis()

    assertFalse(service.syncOnce(force = false))
    coVerify(exactly = 0) { mediaProvider.fetchAllLibraryItems(any()) }
  }

  @Test
  fun `podcast library is skipped`() = runTest {
    every { libraryPreferences.getPreferredLibraryType() } returns LibraryType.PODCAST
    service = CatalogSyncService(mediaProvider, catalogRepository, libraryPreferences, networkService, sessionPreferences, pendingActionRepository)

    assertFalse(service.syncOnce(force = true))
    coVerify(exactly = 0) { mediaProvider.fetchAllLibraryItems(any()) }
  }

  @Test
  fun `failure keeps existing catalogue`() = runTest {
    service = CatalogSyncService(mediaProvider, catalogRepository, libraryPreferences, networkService, sessionPreferences, pendingActionRepository)
    coEvery { mediaProvider.fetchAllLibrarySeriesCollapsed("lib-1") } returns OperationResult.Error(org.grakovne.lissen.channel.common.OperationError.NetworkError)

    assertFalse(service.syncOnce(force = true))
    coVerify(exactly = 0) { catalogRepository.replaceCatalog(any(), any(), any(), any()) }
  }

  @Test
  fun `cancelled sync does not commit`() = runTest {
    service = CatalogSyncService(mediaProvider, catalogRepository, libraryPreferences, networkService, sessionPreferences, pendingActionRepository)
    val deferred = CompletableDeferred<OperationResult<org.grakovne.lissen.domain.PagedItems<org.grakovne.lissen.domain.LibraryEntry>>>()
    coEvery { mediaProvider.fetchAllLibrarySeriesCollapsed("lib-1") } coAnswers { deferred.await() }
    coEvery { mediaProvider.fetchAllLibraryItems("lib-1") } returns OperationResult.Success(org.grakovne.lissen.domain.PagedItems(emptyList(), 0, 0))
    coEvery { mediaProvider.fetchMediaProgress() } returns OperationResult.Success(emptyList())

    val job = async { service.syncOnce(force = true) }
    service.cancel()
    deferred.complete(OperationResult.Success(org.grakovne.lissen.domain.PagedItems(emptyList(), 0, 0)))
    job.await()

    coVerify(exactly = 0) { catalogRepository.replaceCatalog(any(), any(), any(), any()) }
  }
}
```

Add to `LissenMediaProviderTest`:

```kotlin
  @Test
  fun `fetchAllLibraryItems delegates to the channel`() = runBlocking {
    coEvery { mediaChannel.fetchAllLibraryItems("l1") } returns OperationResult.Success(PagedItems(emptyList(), 0, 0))
    assertTrue(provider.fetchAllLibraryItems("l1") is OperationResult.Success)
  }
```

- [ ] **Step 2: Run test and watch it fail**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.content.cache.persistent.CatalogSyncServiceTest" 2>&1 | tail -c 4000`
Expected: compilation failure for missing `CatalogSyncService`.

- [ ] **Step 3: Implement**

- `LissenMediaProvider.fetchAllLibraryItems(libraryId)` / `fetchAllLibrarySeriesCollapsed(libraryId)`: delegate to `providePreferredChannel()` with `libraryType`; on success, do **not** mutate catalogue here (sync service does).
- `CatalogSyncService`:
  - fields: `private val mutex = Mutex()`, `private var currentJob: Job? = null`, `private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)`, `private var sessionGeneration = 0L` (increment on cancel).
  - `onCreate`: launch scope collecting `combine(networkService.networkAvailable, sessionPreferences.authenticatedFlow, libraryPreferences.forceCacheFlow) { online, authed, force -> online && authed && !force }.distinctUntilChanged().collect { ready -> if (ready) { delay(CATALOG_SYNC_START_DELAY_MS = 2_000L); requestSync(force = false) } }`.
  - `requestSync(force)`: launch `syncOnce(force)` if no active job (single-flight).
  - `syncOnce(force)`:
    1. `mutex.withLock` entire body.
    2. `val library = libraryPreferences.getPreferredLibrary() ?: return false`; skip if `library.type != LibraryType.LIBRARY`; if `!force && (now - (catalogRepository.lastSyncedAt(library.id) ?: 0L)) < CATALOG_STALE_MS` return false.
    3. capture `generation = sessionGeneration`; if `!sessionPreferences.authenticatedFlow.first()` or `libraryPreferences.isForceCache()` return false.
    4. Fetch collapsed series, items and progress; if any fails → return false without touching catalogue.
    5. after fetches, if `generation != sessionGeneration` or not authenticated → return false.
    6. `catalogRepository.replaceCatalog(library.id, items, collapsedSeries, now)` and `catalogRepository.applyRemoteProgress(library.id, progress, pendingActionRepository.pendingBookIds())`.
    7. return true.
  - `cancel()`: increment `sessionGeneration`, cancel the job, join it (suspend) or expose `suspend fun cancel()`.
- `CatalogRepository.applyRemoteProgress(libraryId, progress, pendingBookIds)`: for each `BookProgress` with `libraryItemId` not in `pendingBookIds`, upsert `media_progress` only if existing row is absent or `progress.lastUpdate >= existing.lastUpdate`. (Reuse `MediaProgressEntity` and `CachedBookRepository.fetchBookProgressMap`.)
- Opportunistic upserts: in `LissenMediaProvider.fetchLibrary` success → `catalogRepository.upsertLibraryEntries(data.items, libraryId, now)`; `fetchSeriesItems` success → `catalogRepository.upsertBooks(books, libraryId, now, seriesId)`; `fetchBook` success → `catalogRepository.upsertDetailedItem(item, now)`; `searchBooks` success → `catalogRepository.upsertBooks(books, libraryId, now)`. All launched in `Dispatchers.IO` or awaited without failing the primary call (`runCatching`).
- `CatalogSyncModule` binds `CatalogSyncService` into `Set<RunningComponent>`.

- [ ] **Step 4: Run test and watch it pass**

Run the command from Step 2 (correct package) → `BUILD SUCCESSFUL`.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/CatalogSyncService.kt app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/CatalogSyncModule.kt app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/api/CatalogRepository.kt app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/dao/CatalogDao.kt app/src/main/kotlin/org/grakovne/lissen/content/LissenMediaProvider.kt app/src/test/kotlin/org/grakovne/lissen/content/cache/persistent/CatalogSyncServiceTest.kt app/src/test/kotlin/org/grakovne/lissen/content/LissenMediaProviderTest.kt
git commit -m "feat(catalog): sync the full library catalogue in the background"
```

---

### Task 31: Offline fallbacks and catalogue-first series/continue listening

**Files:**
- Modify: `app/src/main/kotlin/org/grakovne/lissen/content/LissenMediaProvider.kt`, `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/LocalCacheRepository.kt`, `app/src/main/kotlin/org/grakovne/lissen/ui/screens/series/SeriesViewModel.kt`, `app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/api/CatalogRepository.kt` (`fetchContinueListening`)
- Test: `app/src/test/kotlin/org/grakovne/lissen/content/LissenMediaProviderTest.kt` (extend — use 2-arg `mediaChannel.fetchSeriesItems("l1", "s1")` + `forceCache = true` populated-catalogue test), `app/src/test/kotlin/org/grakovne/lissen/ui/screens/series/SeriesViewModelTest.kt` (extend), `app/src/androidTest/kotlin/org/grakovne/lissen/content/cache/persistent/api/CatalogRepositoryTest.kt` (instrumented, extend)

**Interfaces:**
- Produces:
  - `LissenMediaProvider.fetchLibrary` falls back to `CatalogRepository.fetchLibraryPage` on failure when `!forceCache` and catalogue has items;
  - `LissenMediaProvider.fetchSeriesItems` falls back to `CatalogRepository.fetchSeriesBooks` on failure when non-empty;
  - `LissenMediaProvider.searchBooks` falls back to `CatalogRepository.searchBooks` on failure when non-empty;
  - `CatalogRepository.fetchSeriesInProgress(libraryId, limit = 10): List<SeriesInProgress>` (CURRENT/NEXT derivation);
  - `LocalCacheRepository.fetchContinueListening(libraryId): OperationResult<ContinueListening>` uses catalogue series-in-progress when catalogue has data, otherwise downloaded `detailed_books`.

- [ ] **Step 1: Write failing tests**

Add to `LissenMediaProviderTest`:

```kotlin
  @Test
  fun `fetchLibrary falls back to the catalogue when the network fails`() = runBlocking {
    every { preferences.getPreferredLibrary() } returns Library("l1", "Books", LibraryType.LIBRARY)
    every { preferences.getLibraryGrouping("l1") } returns LibraryGrouping.NONE
    every { preferences.getLibraryOrdering() } returns LibraryOrderingConfiguration.default
    every { preferences.getHideCompleted() } returns false
    coEvery { mediaChannel.fetchLibrary("l1", any(), any(), any()) } returns OperationResult.Error(OperationError.NetworkError)
    val entry = LibraryEntry.BookEntry(Book("b1", null, null, "Dune", "Frank Herbert"))
    coEvery { catalogRepository.fetchLibraryPage("l1", LibraryGrouping.NONE, any(), false, 0, 20) } returns PagedItems(listOf(entry), 0, 1)

    val result = provider.fetchLibrary(libraryId = "l1", pageSize = 20, pageNumber = 0, grouping = LibraryGrouping.NONE, libraryType = LibraryType.LIBRARY)

    assertEquals(OperationResult.Success(PagedItems(listOf(entry), 0, 1)), result)
  }

  @Test
  fun `fetchSeriesItems falls back to the catalogue when the network fails`() = runBlocking {
    coEvery { mediaChannel.fetchSeriesItems("l1", "s1", LibraryType.LIBRARY) } returns OperationResult.Error(OperationError.NetworkError)
    coEvery { catalogRepository.fetchSeriesBooks("s1") } returns listOf(Book("b1", null, "Saga #1", "Dune", "Author"))

    val result = provider.fetchSeriesItems("l1", "s1", LibraryType.LIBRARY)

    assertEquals(OperationResult.Success(listOf(Book("b1", null, "Saga #1", "Dune", "Author"))), result)
  }

  @Test
  fun `searchBooks falls back to the catalogue when the network fails`() = runBlocking {
    coEvery { mediaChannel.searchBooks("l1", "dune", 20) } returns OperationResult.Error(OperationError.NetworkError)
    coEvery { catalogRepository.searchBooks("l1", "dune", 20) } returns listOf(Book("b1", null, null, "Dune", "Author"))

    assertEquals(OperationResult.Success(listOf(Book("b1", null, null, "Dune", "Author"))), provider.searchBooks("l1", "dune", 20))
  }
```

Add to `SeriesViewModelTest`:

```kotlin
  @Test
  fun `catalogue is rendered when the network fails before any response`() = runTest {
    coEvery { catalogRepository.fetchSeriesBooks("ser-1") } returns listOf(book("b1", "Saga #01"))
    coEvery { catalogRepository.fetchDurations(any()) } returns mapOf("b1" to 100.0)
    coEvery { mediaChannel.fetchSeriesItems("lib-1", "ser-1", LibraryType.LIBRARY, includeFinished = true) } returns OperationResult.Error(OperationError.NetworkError)

    viewModel.open("ser-1", "Saga", null, null)
    testScheduler.advanceUntilIdle()

    assertEquals(listOf("b1"), viewModel.state.value.books.map { it.book.id })
    assertEquals(false, viewModel.state.value.error)
  }
```

Add to `CatalogRepositoryTest` (Room in-memory):

```kotlin
  @Test
  fun fetchSeriesInProgressChoosesTheCurrentBookAndNextUnreadBook() = runBlocking {
    val dao = database.catalogDao()
    dao.upsertSeries(
      listOf(
        CatalogSeriesEntity("s1", "lib-1", "Saga One", "Author", 3, "[\"b1\",\"b2\",\"b3\"]", null, 0L, 0L),
        CatalogSeriesEntity("s2", "lib-1", "Saga Two", "Author", 2, "[\"b4\",\"b5\"]", null, 0L, 0L),
      ),
    )
    dao.upsertBooks(
      listOf(
        catalogBook("b1", "lib-1", "s1", "Saga One #1"),
        catalogBook("b2", "lib-1", "s1", "Saga One #2"),
        catalogBook("b3", "lib-1", "s1", "Saga One #3"),
        catalogBook("b4", "lib-1", "s2", "Saga Two #1"),
        catalogBook("b5", "lib-1", "s2", "Saga Two #2"),
      ),
    )
    database.cachedBookDao().upsertMediaProgress(
      listOf(
        MediaProgressEntity("b1", 100.0, true, 1000L),
        MediaProgressEntity("b2", 50.0, false, 2000L),
        MediaProgressEntity("b4", 100.0, true, 500L),
      ),
    )

    val result = repository.fetchSeriesInProgress("lib-1")

    assertEquals(2, result.size)
    assertEquals(SeriesInProgressKind.CURRENT, result[0].kind)
    assertEquals("b2", result[0].book.id)
    assertEquals(SeriesInProgressKind.NEXT, result[1].kind)
    assertEquals("b5", result[1].book.id)
  }
```

(`catalogBook(id, libraryId, seriesId, seriesName)` builds a `CatalogBookEntity` with title "Title $id", `seriesNames = seriesName`, `seriesJson` from `parseSeriesLabels(seriesName)`, `duration = 100.0`; `MediaProgressEntity` is the existing Room entity.)

- [ ] **Step 2: Run tests and watch them fail**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.content.LissenMediaProviderTest" --tests "org.grakovne.lissen.viewmodel.SeriesViewModelTest" 2>&1 | tail -c 4000`
Expected: failures for missing fallbacks / methods.

- [ ] **Step 3: Implement**

- `LissenMediaProvider.fetchLibrary`: wrap the remote branch result; when `is OperationResult.Error` and `!preferences.isForceCache()`: call `catalogRepository.fetchLibraryPage(libraryId, grouping, preferences.getLibraryOrdering(), preferences.getHideCompleted(), pageNumber, pageSize)`, return `OperationResult.Success(page)` if `page.items.isNotEmpty()` else the original error. Note: `fetchLibrary` currently chooses local/remote via `cacheOrChannel`; add a new `tryRemoteOrCatalogue`.
- `LissenMediaProvider.fetchSeriesItems`: same fallback to `catalogRepository.fetchSeriesBooks(seriesId)` when non-empty.
- `LissenMediaProvider.searchBooks`: same fallback to `catalogRepository.searchBooks(libraryId, query, limit)` when non-empty.
- `LissenMediaProvider.fetchContinueListening`: remote failure fallback now uses `localCacheRepository.fetchContinueListening(libraryId)` which itself uses catalogue when available (§8.4).
- `CatalogRepository.fetchSeriesInProgress(libraryId, limit = 10)`: one join query over `catalog_books LEFT JOIN media_progress` for the library (plus `catalog_series` names), group in Kotlin, CURRENT/NEXT rules from design §8.4, order by max lastUpdate desc, take limit.
- `LocalCacheRepository.fetchContinueListening(libraryId)`:
  - books = `cachedBookRepository.fetchRecentBooks(libraryId)` (already filtered to `isFinished = 0 AND currentTime > 0` by Task 19);
  - series = `catalogRepository.fetchSeriesInProgress(libraryId)` when it returns entries; otherwise derive from downloaded `detailed_books` (same CURRENT/NEXT rules);
  - returns `OperationResult.Success(ContinueListening(books, series))`.
- `SeriesViewModel`: keep catalogue-first behavior from Task 15; ensure it reads `fetchSeriesBooks` + `fetchDurations` before network and uses `mediaChannel.fetchSeriesItems(... includeFinished = true)` after. Add `libraryPreferences.getPreferredLibrary()` fallback already specified.
- Ensure `CatalogRepository.fetchLibraryPage` for SERIES returns `catalog_series` + standalone `catalog_books WHERE seriesId IS NULL` (Task 9).

- [ ] **Step 4: Run tests and watch them pass**

Run the command from Step 2 plus the Room invariant test via the emulator script (`CatalogRepositoryTest`) → all pass.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/kotlin/org/grakovne/lissen/content/LissenMediaProvider.kt app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/LocalCacheRepository.kt app/src/main/kotlin/org/grakovne/lissen/ui/screens/series/SeriesViewModel.kt app/src/main/kotlin/org/grakovne/lissen/content/cache/persistent/api/CatalogRepository.kt app/src/test/kotlin/org/grakovne/lissen/content/LissenMediaProviderTest.kt app/src/test/kotlin/org/grakovne/lissen/ui/screens/series/SeriesViewModelTest.kt app/src/androidTest/kotlin/org/grakovne/lissen/content/cache/persistent/api/CatalogRepositoryTest.kt
git commit -m "feat(cache): serve catalogue fallbacks and offline continue listening"
```

---

### Task 32: Backup exclusions and final account reset coverage

**Files:**
- Modify: `app/src/main/res/xml/backup_rules.xml`, `app/src/main/res/xml/data_extraction_rules.xml`, `app/src/main/kotlin/org/grakovne/lissen/content/outbox/AccountDataResetter.kt`, `app/src/main/kotlin/org/grakovne/lissen/ui/navigation/AppNavigationService.kt` (no-op check)
- Test: `app/src/test/kotlin/org/grakovne/lissen/common/BackupRulesTest.kt` (new), `app/src/test/kotlin/org/grakovne/lissen/content/outbox/AccountDataResetterTest.kt` (extend)

- [ ] **Step 1: Write failing test**

`BackupRulesTest.kt`:

```kotlin
package org.grakovne.lissen.common

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class BackupRulesTest {
  @Test
  fun `backup rules exclude the local cache database`() {
    val backup = File("src/main/res/xml/backup_rules.xml").readText()
    val extraction = File("src/main/res/xml/data_extraction_rules.xml").readText()
    listOf(backup, extraction).forEach { xml ->
      assertTrue(xml.contains("lissen_local_cache_storage"), "Room database must not be backed up")
    }
  }
}
```

Extend `AccountDataResetterTest` to verify `contentCachingManager.removeAllPartialFiles()`, `apiHttpCache.evictAll()` and `downloadQueue.clearAll()` as well.

- [ ] **Step 2: Run test and watch it fail**

Run: `./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest --tests "org.grakovne.lissen.common.BackupRulesTest" 2>&1 | tail -c 4000`
Expected: assertion failure (database not excluded).

- [ ] **Step 3: Implement**

- Add to both XML files under `<full-backup-content>` and `<cloud-backup>`/`<device-transfer>`:
  ```xml
  <exclude domain="database" path="lissen_local_cache_storage" />
  <exclude domain="database" path="lissen_local_cache_storage-wal" />
  <exclude domain="database" path="lissen_local_cache_storage-shm" />
  <exclude domain="database" path="lissen_local_cache_storage-journal" />
  ```
- `AccountDataResetter.reset()` final order: `processor.cancelDrain()`, `contentCachingManager.removeAllPartialFiles()`, `downloadQueue.clearAll()`, `catalogRepository.clearAll()`, `pendingActions.dropAll()`, `bookmarks.dropPending()`, `localCache.dropAllMediaProgress()`, `conditionalCache.invalidateAll()`, `apiHttpCache.evictAll()`, `progressChangeNotifier.clear()`.

- [ ] **Step 4: Run test and watch it pass**

Run the command from Step 2 plus `AccountDataResetterTest` → `BUILD SUCCESSFUL`.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/res/xml/backup_rules.xml app/src/main/res/xml/data_extraction_rules.xml app/src/main/kotlin/org/grakovne/lissen/content/outbox/AccountDataResetter.kt app/src/test/kotlin/org/grakovne/lissen/common/BackupRulesTest.kt app/src/test/kotlin/org/grakovne/lissen/content/outbox/AccountDataResetterTest.kt
git commit -m "fix(privacy): exclude the local cache database from backups"
```

---

## Phase 6 — E2E, real server verification, docs and gate

### Task 33: Mock-server E2E tests and emulator gate update

**Files:**
- Create: `app/src/androidTest/kotlin/org/grakovne/lissen/ui/SeriesE2ETest.kt`, `app/src/androidTest/kotlin/org/grakovne/lissen/ui/ContinueListeningE2ETest.kt`, `app/src/androidTest/kotlin/org/grakovne/lissen/ui/DownloadControlE2ETest.kt`
- Modify: `scripts/ui_emulator_check.sh` (`COMPOSE_CLASSES`, minimum test count `UI_MIN_TESTS`), `scripts/mock_abs_server.py` (selftest already in Task 6)
- Test: these E2E classes against the mock server

**Interfaces:**
- Consumes: `E2ESession`, `loginToLibrary`, `bookItemMatcher`, `waitUntilBookItemsExist`, `TIMEOUT_MS`, `AppActivity` from `ui/E2ETestConfig.kt`; mock server fixtures (`book-1` series `Midnight Tales #1`, `book-2` `#2`, `book-4` `#3`, `book-3` `Midnight Tales II #1`; personalized continue-listening `book-1` with `seriesName`; continue-series `book-3`; download env hooks).

- [ ] **Step 1: Write failing E2E tests**

`SeriesE2ETest.kt` (key test bodies):

```kotlin
@OptIn(ExperimentalTestApi::class)
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class SeriesE2ETest {
  // rules copied from LinkedSearchE2ETest (GrantPermissionRule, HiltAndroidRule,
  // setupRule clearing preferences + E2ESession.restore(), createAndroidComposeRule<AppActivity>)

  private fun openSeriesFromPlayer() {
    composeRule.loginToLibrary()
    composeRule.waitUntilBookItemsExist()
    composeRule.onNodeWithText("A Sleepy Hollow Journey").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("playerScreen"), TIMEOUT_MS)
    composeRule.waitUntilAtLeastOneExists(hasTestTag("trackControls"), TIMEOUT_MS)
    composeRule.onNodeWithTag("playerSeriesLink_0").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("seriesScreen"), TIMEOUT_MS)
  }

  @Test
  fun seriesLinkFromPlayerListsTheWholeSeriesInOrder() {
    openSeriesFromPlayer()
    composeRule.onNodeWithTag("seriesHeader").assertIsDisplayed()
    composeRule.onNodeWithText("Midnight Tales").assertIsDisplayed()
    composeRule.onNodeWithTag("seriesBook_book-1").assertIsDisplayed()
    composeRule.onNodeWithTag("seriesBook_book-2").assertIsDisplayed()
    composeRule.onNodeWithTag("seriesBook_book-4").assertIsDisplayed()
    composeRule.onNodeWithTag("seriesBook_book-3").assertDoesNotExist()
  }

  @Test
  fun tappingASeriesBookOpensItInThePlayer() {
    openSeriesFromPlayer()
    composeRule.onNodeWithTag("seriesBook_book-2").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("playerScreen"), TIMEOUT_MS)
    composeRule.waitUntil(TIMEOUT_MS) {
      composeRule.onAllNodes(hasText("Zephyr Night Stories")).fetchSemanticsNodes().isNotEmpty()
    }
  }

  @Test
  fun infoSheetSeriesLinkOpensTheSeriesScreen() {
    composeRule.loginToLibrary()
    composeRule.waitUntilBookItemsExist()
    composeRule.onNodeWithText("A Sleepy Hollow Journey").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("trackControls"), TIMEOUT_MS)
    composeRule.onNodeWithTag("playerInfoButton").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("linkedSearchSeries"), TIMEOUT_MS)
    composeRule.onNodeWithTag("linkedSearchSeries").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("seriesScreen"), TIMEOUT_MS)
  }

  @Test
  fun longPressBookMarkCompletedUpdatesRow() {
    openSeriesFromPlayer()
    composeRule.onNodeWithTag("seriesBook_book-1").performTouchInput { longClick() }
    composeRule.waitUntilAtLeastOneExists(hasTestTag("bookActionSheet"), TIMEOUT_MS)
    composeRule.onNodeWithTag("actionMarkCompleted").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("seriesBookState_book-1"), TIMEOUT_MS)
    composeRule.onNodeWithTag("seriesBookState_book-1").assert(hasText("Finished"))
  }
}
```

`ContinueListeningE2ETest.kt`:

```kotlin
@Test
fun continueListeningShowsBooksAndSeriesSections() {
  composeRule.loginToLibrary()
  composeRule.waitUntilAtLeastOneExists(hasTestTag("booksInProgressHeader"), TIMEOUT_MS)
  composeRule.onNodeWithTag("booksInProgressHeader").assertIsDisplayed()
  composeRule.onNodeWithTag("seriesInProgressHeader").assertIsDisplayed()
  composeRule.onNodeWithText("Expeditionary Force").assertDoesNotExist() // mock series is Midnight Tales
  composeRule.onNodeWithText("Midnight Tales").assertIsDisplayed()
}

@Test
fun tappingASeriesCardOpensItsBookDirectly() {
  composeRule.loginToLibrary()
  composeRule.waitUntilAtLeastOneExists(hasTestTag("seriesInProgress_midnight_tales"), TIMEOUT_MS)
  composeRule.onNodeWithTag("seriesInProgress_midnight_tales").performClick()
  composeRule.waitUntilAtLeastOneExists(hasTestTag("playerScreen"), TIMEOUT_MS)
  composeRule.waitUntilAtLeastOneExists(hasTestTag("trackControls"), TIMEOUT_MS)
}

@Test
fun longPressOnABookCardOpensBookActionSheet() {
  composeRule.loginToLibrary()
  composeRule.waitUntilAtLeastOneExists(hasTestTag("bookInProgress_book-1"), TIMEOUT_MS)
  composeRule.onNodeWithTag("bookInProgress_book-1").performTouchInput { longClick() }
  composeRule.waitUntilAtLeastOneExists(hasTestTag("bookActionSheet"), TIMEOUT_MS)
}
```

`DownloadControlE2ETest.kt`:

```kotlin
@OptIn(ExperimentalTestApi::class)
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class DownloadControlE2ETest {
  // rules copied from LinkedSearchE2ETest

  @Test
  fun downloadPauseResumeDeleteFromPlayerSheet() {
    composeRule.loginToLibrary()
    composeRule.waitUntilBookItemsExist()
    composeRule.onNodeWithText("A Sleepy Hollow Journey").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("trackControls"), TIMEOUT_MS)
    composeRule.onNodeWithContentDescription("Downloads", useUnmergedTree = true).performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("downloadOptionEntireSeries"), TIMEOUT_MS)
    composeRule.onNodeWithText("Entire book").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("downloadProgressText"), TIMEOUT_MS)
    composeRule.onNodeWithTag("downloadPauseButton").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("downloadResumeButton"), TIMEOUT_MS)
    composeRule.onNodeWithTag("downloadResumeButton").performClick()
    composeRule.waitUntilAtLeastOneExists(hasTestTag("downloadPauseButton"), TIMEOUT_MS)
    composeRule.onNodeWithTag("downloadDeleteButton").performClick()
  }
}
```

*(Wave-Exit E2E verification — not fake Red-first TDD.)* Call `pendingActionProcessor.onCreate()` in `@Before` and `cancelDrain()` in `@After` (since `HiltTestApplication` skips `initRunningComponents()`). Configure slow downloads per-test via **`/__download_config`** (reset in `/__reset`), reopen the Downloads sheet after clicking `"Entire book"`, and click Delete while paused. Also add **`SeriesExperienceUxVisualAndroidTest.kt`** (`18_`–`25_` across Light/Dark/OLED, Portrait/Landscape, OS `1.3x` font scale via `UiAuditScreenshotHelper`) and **`minifiedTest/.../SeriesExperienceE2ETest.kt`** (all 5 features under R8).

- [ ] **Step 2: Run E2E tests and watch them fail**

Run:
```bash
./gradlew $GRADLE_OFFLINE_FLAGS -Pksp.incremental=false :app:assembleDebug :app:assembleDebugAndroidTest 2>&1 | tail -c 4000
rm -rf app/build/kspCaches/debugAndroidTest app/build/generated/ksp/debugAndroidTest
./gradlew $GRADLE_OFFLINE_FLAGS -Pksp.incremental=false :app:assembleDebug :app:assembleDebugAndroidTest 2>&1 | tail -c 4000
UI_SHARD=compose COMPOSE_CLASSES="org.grakovne.lissen.ui.SeriesE2ETest,org.grakovne.lissen.ui.ContinueListeningE2ETest,org.grakovne.lissen.ui.DownloadControlE2ETest" UI_MIN_TESTS=1 UI_MIN_COMPOSE_PNGS=0 bash scripts/ui_emulator_check.sh --skip-build
```
Expected: failures because `seriesScreen`, two-section headers and action sheets don't appear until all tasks are done. (Run this after Tasks 1–32.)

- [ ] **Step 3: Update `scripts/ui_emulator_check.sh`**

Register ALL new/extended `androidTest` classes (including `SeriesExperienceUxVisualAndroidTest`) in `COMPOSE_CLASSES`, register `SeriesExperienceE2ETest` in `MINIFIED_CORE_CLASSES`, and sync `min_tests` / `min_compose_pngs` floors in **both** `scripts/ui_emulator_check.sh` and `.github/workflows/instrumented_smoke.yml`.

- [ ] **Step 4: Run all Compose E2E classes and watch them pass**

Run the command from Step 2 → all pass.

- [ ] **Step 5: Commit**

```bash
git add app/src/androidTest/kotlin/org/grakovne/lissen/ui/SeriesE2ETest.kt app/src/androidTest/kotlin/org/grakovne/lissen/ui/ContinueListeningE2ETest.kt app/src/androidTest/kotlin/org/grakovne/lissen/ui/DownloadControlE2ETest.kt scripts/ui_emulator_check.sh
git commit -m "test(e2e): cover series links, continue listening and download controls"
```

---

### Task 34: Real ABS server emulator verification

> **v2 note (F1/F2/F19):** Verify `Fred, the Vampire Accountant` (comma-series vs `(GraphicAudio)`), `Night Fall` (`#12` in `Secret Histories (Eddie Drood)` and `#13` in `Nightside`), float-collision series (`Star Wars: The New Jedi Order`), mark-completed keeping `isFinished = true` on `/api/me` (not reverted by `MediaProgress.js:245`), and mark-new clearing `progress = 0.0` on `/api/me` (`tester` account only).

**Prerequisite:** the `tester` account on `http://127.0.0.1:13378` (username `tester`; password supplied at run time, never stored). The emulator `emulator-5584` (Android 14) must be running; `http://10.0.2.2:13378/status` must return 200.

- [ ] **Step 1: Clear the emulator app and install the debug build**

```bash
source /home/palak/Documents/.android-worktrees/env/activate-env.sh
adb -s emulator-5584 shell pm clear com.triplicatebio.lissen.debug
./gradlew $GRADLE_OFFLINE_FLAGS :app:assembleDebug 2>&1 | tail -c 4000
adb -s emulator-5584 install -r app/build/outputs/apk/debug/app-debug.apk
```

- [ ] **Step 2: Verify the real server is reachable from the emulator**

```bash
adb -s emulator-5584 shell 'echo test | toybox nc -w 3 10.0.2.2 13378; echo rc=$?'
```
Expected: an HTTP response from ABS (non-empty) and `rc=0`.

- [ ] **Step 3: Run the real-server smoke flows**

Use the app UI on the emulator (UiAutomator/adb input or a temporary instrumentation driver with `-e e2eHost http://10.0.2.2:13378 -e e2eUsername tester -e e2ePassword <password>`). Log in as `tester` and verify, capturing a screenshot after each step into `build/real-server-audit/`:

1. Library loads; switch grouping to "By Series"; series entries render.
2. Search for a series (e.g. "Expeditionary Force"), open a book from the results → Listening now shows `playerSeriesLink_0`; tap it → Series screen lists that series' books in sequence order (verify decimals/leading zeros/ranges from the design), with progress states.
3. Info sheet (`playerInfoButton`) shows the series link; tapping it opens the Series screen.
4. Open a series book and play for ~15 s, return to the library: "Books in progress" shows the book; if the series has no other in-progress book, "Series in progress" shows the series card (or the in-progress series card); tapping a series card opens the book directly.
5. On the `tester` account only: long-press an in-progress book → "Mark as completed" → row shows Finished; verify `GET /api/me/progress/<id>` from the host shows `isFinished: true` (use the tester login token read via `/login`, never printing credentials). Then "Mark as new" → `isFinished: false`, `currentTime: 0`.
6. Long-press a series → "Download entire series" → verify notification shows percent/speed/ETA; pause, resume and delete from the notification; verify downloaded files are removed on delete.
7. Enable airplane mode / turn off Wi-Fi in the emulator, force-stop and reopen the app: previously loaded library/series metadata still renders from the catalogue/HTTP cache; a downloaded book plays. Restore network.
8. Capture logcat: `adb -s emulator-5584 logcat -d > build/real-server-audit/logcat.txt`.

- [ ] **Step 4: Record evidence**

Save screenshots + logcat under `build/real-server-audit/` (gitignored build output; do not commit credentials or screenshots with personal data). If any flow fails, fix the implementation and re-run the affected task's tests plus this verification.

---

### Task 35: Documentation, full gate and PR readiness

**Files:**
- Modify: `docs/e2e-test-plan.md`, `docs/minified-e2e-business-cases.md`, `AGENTS.md` (only if a new non-obvious pitfall is discovered)

- [ ] **Step 1: Update the E2E docs**

Add the Series screen, Continue listening two-row, action sheets/outbox, download pause/resume/delete/retries, disk/catalogue cache and offline flows to `docs/e2e-test-plan.md`, `docs/minified-e2e-business-cases.md`, and `docs/minified-e2e-coverage-map.md` (separating debug `androidTest` from R8 `minifiedTest` coverage). Run **4 scoped `/adversarial-review` slices (`<= 2,000` LOC/slice) + cross-slice integration pass**, `/ponytail-review`, `/caveman-review`, and Independent Visual Screenshot Auditor before opening the single unified PR (`scripts/check_pr_template.py`).

- [ ] **Step 2: Format and run the full unit test suite**

```bash
./gradlew $GRADLE_OFFLINE_FLAGS formatKotlin lintKotlin 2>&1 | tail -c 4000
./gradlew $GRADLE_OFFLINE_FLAGS :app:testDebugUnitTest 2>&1 | tail -c 4000
```
Expected: `BUILD SUCCESSFUL`, zero lint issues.

- [ ] **Step 3: Run the mandatory 7-stage gate**

```bash
LISSEN_ENV_ACTIVATE=/home/palak/Documents/.android-worktrees/env/activate-env.sh bash scripts/pr_check.sh
```
Expected: `=== [pr_check] ALL 7/7 STAGES PASSED ===` and all `build/ui-audit/screenshots/*.png` visually audited (Light/Dark/OLED Black, portrait/landscape, 1.3x font scale) with no clipping/overlap/contrast defects.

- [ ] **Step 4: Commit docs and check the branch**

```bash
git add docs/e2e-test-plan.md docs/minified-e2e-business-cases.md AGENTS.md
git commit -m "docs: describe series, outbox, download and caching flows"
git status --short --branch
```
Expected: clean tree on `feat/series-experience`, ahead of `origin/main`, no secrets/artifacts tracked.

---

## Traceability: design requirement → task

| Design section / requirement | Task(s) |
| --- | --- |
| §6.1 domain models, labels, ordering, payload DTOs | 1, 2, 3, 10 |
| §6.2 `CacheState` / `CacheStatus.Paused` | 2 |
| §6.3 Room v27 six tables (incl. `catalog_book_series`) + atomic migration + backup XML | Wave 0, 4 (Wave 1B) |
| §7.1 navigation & back-stack semantics | 14 |
| §7.2 Listening now series link | 18 |
| §7.3 Info sheet series link | 18 |
| §7.4 Series screen + catalogue-first + force-cache + progress | 9, 15, 17, 31 |
| §7.5 strings (single `action_open_series`) | Wave 0 |
| §8.1–8.3 feed models, converter, channel/provider | 3, 5, 19 |
| §8.4 local derivation | 19, 31 |
| §8.5 LibraryViewModel + two-section UI | 19, 20 |
| §9.1 action catalogue | 16, 24, 27 |
| §9.2 action sheets + long-press surfaces | 16, 17, 21 |
| §9.3 outbox + bookmarks/offline absorption + account reset | 10, 11, 12, 13 |
| §9.4 optimistic local mark + playing-book restart | 16, 22 |
| §10.1 persisted download queue | 7, 26 |
| §10.1–10.4 collapsed `DownloadCoordinator`, `DownloadActionReceiver`, `DownloadQueueRecoveryComponent`, Android 15/16 FGS detach | 7, 24, 26 (Wave 3B) |
| §10.3 Range resume, `Content-Range` check, `StorageSpaceProvider`, retries, speed/ETA, `Call.cancel()` | 23, 25 (Wave 1C/3B) |
| §10.5 notification content (`activeIndex/totalCount`, error branch) | 23, 26 |
| §10.6 in-app download UI + R8 selectors + `CachedBookDao.isInCatalog` | 27 (Wave 4D) |
| §11.1 disk HTTP cache + invalidation | 28 |
| §11.2 persistent cover cache + pruner | 29 |
| §11.3 catalogue mirror + sync + offline fallbacks | 9, 30, 31 |
| §11.4 instant series page | 15, 17, 31 |
| §12 testing: unit, instrumentation, mock ABS, E2E, real server, gates | 1–35 (see each task) |
| §13 phases / single PR | all, delivered on `feat/series-experience` |
| §14 risks / §17 review resolutions | incorporated in tasks 2–32 |