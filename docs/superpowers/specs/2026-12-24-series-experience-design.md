# Design: Series experience, action outbox, download manager and client-side caching

- **Repository:** `palakpsheth/lissen-android-smart` (MIT fork of `GrakovNe/lissen-android`)
- **Branch:** `feat/series-experience` (one unified plan, one PR)
- **Date:** 2026-12-24
- **Status:** revised after 4-lens plan & live-ABS provenance audit (v3) — ready for post-PR-#45 rebase & Swarm SDD

## 1. Intent and why

The Audiobookshelf collection this app is used against is organized around **series**, but the app
treats series as a secondary label. The user asked for five things, to be delivered together and
verified on an emulator connected to the real ABS server:

1. On the per-book **Listening now** page, a link to the series book list when the book belongs to
   a series.
2. On the **Continue listening** area, separate listings for **books in progress** and
   **series in progress**.
3. Long-press actions on books and whole series on the list pages: mark as new, mark as
   completed, preemptively download, and any other useful per-book / per-series action.
4. Richer **download notifications** (percent complete, speed, ETA) and **pause / resume / delete**
   for every download, with graceful error, timeout, lag handling and retries.
5. More **client/Android-side caching** so metadata loads fast even with an active server session,
   and offline mode gets better.

### What the collection looks like (read-only check of the live ABS database)

Checked read-only on 2026-12-24 against
`/mnt/media_nvme/app_configs/audiobookshelf/config/absdatabase.sqlite`:

- 1 library (`Audiobooks`, `mediaType = book`), 1943 books, 265 series, 1881 `bookSeries` rows.
- 63 books are not in any series; 1 book (`Night Fall`, `aaf3c755-4065-42ea-8538-32c7e97754c4`) is
  in two series (`Secret Histories (Eddie Drood) #12` and `Nightside #13`) and appears in **both**
  collapsed series' `libraryItemIds`.
- 3 series (19 books total) contain `", "` in their name: `Fred, the Vampire Accountant` (9),
  `Fred, the Vampire Accountant (GraphicAudio)` (8), and `Have Sword, Will Travel` (2).
- 3 series have `CAST(sequence AS FLOAT)` collisions (`Star Wars: The New Jedi Order` `'01'`/`'1-19'`,
  `Descendants of War` `'4'`/`'04'`, `Star Wars: Rise of the Empire Era (Legends)` `'01'`/`'01'`).
- 265 series have between 1 and 77 books (e.g. `Adventures in Odyssey` 77 books / 19.76 GB,
  `Rogue Angel (GraphicAudio)` 65 / 20.99 GB, `Discworld` 41 / 24.07 GB); largest series by bytes is
  `The Wandering Inn` (19 books / 29.51 GB); largest single book is `Wind and Truth` (5.75 GB).
- 291/1,943 books have 0 chapters (valid `audioFiles`); 75 books are multi-file (max 26 files);
  2,807/2,807 `audioFiles` carry positive `metadata.size`; 157/157 distinct sequences match
  `^(\d+(?:\.\d+)?)(?:-\d+(?:\.\d+)?)?$` (`"1"`, `"01"`, `"08"`, `"5.6"`, `"39.5"`, and 14 ranges
  like `"1-4"`, `"1-19"`, `"15-16"`).
- Special characters across the 265 series names: 3 `,`, 3 `&` (`Carter & Lovecraft`,
  `Hawthorne & Horowitz`, `Monk & Robot`), 15 `'`, 44 `(...)`, 41 `:`, 1 non-ASCII (`Portal to Xibalbá`),
  0 `#`/`/`/`?`/`%`.
- Real `mediaProgresses` includes a zero-duration anomaly row (`duration = 0.0, currentTime = 145.2,
  isFinished = 0, extraData.progress = 0.0035`).
- The library has 141 collections (author / series collections built outside the app); the app has no
  collections UI today.

### What the running server provides (verified live, read-only GETs)

Server `http://127.0.0.1:13378`, Audiobookshelf **2.37.1** (Docker container `audiobookshelf`,
`network_mode: host`). Responses below were checked with a read-only GET using a temporary bearer
token read from the local DB; nothing was written.

- `GET /api/libraries/{id}` → 200, `ETag` present, **no `Cache-Control`**, no `Last-Modified`.
- `GET /api/libraries/{id}/items?limit=0&page=0&sort=title&desc=0&minified=1&collapseseries=0` →
  200, **1943 results, 3,147,897 bytes, ~0.5 s** (one request returns the entire book catalogue).
- `GET /api/libraries/{id}/items?limit=0&page=0&sort=title&desc=0&minified=1&collapseseries=1` →
  200, **328 results** (265 collapsed series + 63 standalone books), 668,190 bytes, ~0.39 s.
  `collapsedSeries` = `{ id, name, nameIgnorePrefix, sequence, numBooks, libraryItemIds }`.
- `GET /api/libraries/{id}/items?...&filter=series.<base64(seriesId)>&sort=sequence&desc=0&limit=0`
  → 200, returns the whole series in one response (22 books for Expeditionary Force, 39,867 bytes,
  0.02 s), ordered by sequence.
- `GET /api/libraries/{id}/personalized` → 200 with shelves:
  - `LabelContinueListening` entities `media.metadata` contain `seriesName` (e.g.
    `"Expeditionary Force #04"`), **no** series object.
  - `LabelContinueSeries` entities have `media.metadata.seriesName == ""` and
    `media.metadata.series == { id, name, sequence }` (e.g. `{id, "James Bond", "01"}`).
  - `LabelRecentSeries` entities are series objects with a `books` array; `LabelRecentlyAdded`,
    `LabelDiscover`, `LabelListenAgain`, `LabelNewestAuthors` also exist.
- `GET /api/me` → `mediaProgress[]` with `libraryItemId`, `episodeId`, `currentTime`, `isFinished`,
  `lastUpdate`, `progress` (0..1), `duration`, `finishedAt`.
- `GET /api/libraries/{id}/series?limit=N` returns full books per series (800 KB for 50 series); not
  needed because `collapseseries=1` is cheaper.
- All responses carry `ETag` (Express default); none carries `Cache-Control` or `Last-Modified`.
- Mutations verified against live ABS 2.37.1 (`/app/server/controllers/MeController.js:268-320` and
  `/app/server/models/MediaProgress.js:155-268`):
  - Both `PATCH /api/me/progress/{libraryItemId}` and `PATCH /api/me/progress/batch/update` return
    **`200 OK` with `text/plain` body `"OK"`** (empty batch array returns `400`). Note `batch/update`
    skips per-item errors and still returns `200`.
  - **Mark as completed:** MUST send `{ "isFinished": true }` and **omit `currentTime`**. Sending
    `currentTime: 0.0` alongside `isFinished: true` triggers `MediaProgress.js:245`
    (`this.isFinished && this.changed('currentTime') && !shouldMarkAsFinished`), which silently
    reverts `isFinished` back to `false` and clears `finishedAt` on every existing in-progress book
    while returning `200 OK`.
  - **Mark as new:** Add `val id: String? = null` (and nullable `val libraryItemId: String? = null`)
    to `MediaProgressResponse` and prefer `DELETE /api/me/progress/{mediaProgressId}` (matching the
    ABS web client `clearProgress`; 404 counts as success). Fallback when the progress row id is
    unknown: send `{ "isFinished": false }` for a finished book, or `{ "currentTime": 0.0,
    "progress": 0.0 }` (omitting `isFinished`) for an in-progress book — sending `{ "isFinished":
    false, "currentTime": 0.0 }` on an already-unfinished book skips `MediaProgress.js:206` and
    leaves `extraData.progress` stale on `GET /api/me`.
  - `POST /api/session/{itemId}/sync` and `POST /api/session/local-all` as already used.

## 2. Goals, non-goals, anti-goals

### Goals

- **G1 Series page:** a dedicated Series screen, reachable from both the Listening now player screen
  and the Info sheet, listing every book of the series in sequence order with progress and download
  state; tapping a book opens it in the player.
- **G2 Continue listening split:** two sections at the top of the library screen:
  - **Books in progress** — every in-progress book (existing behaviour).
  - **Series in progress** — one card per series, covering both series with a book currently in
    progress and series waiting for their next unread book. Tapping the card opens the book directly.
- **G3 Long-press actions** on:
  - the Series screen (book rows and the series header),
  - the library list pages (book rows/tiles, expanded series group books, `By Series` series entries),
  - the Continue listening carousel cards (book cards and series cards).
  Per book: Mark as completed, Mark as new, Download / Pause download / Resume download / Stop
  download / Remove download, Open series.
  Per series: Download entire series, Pause / Resume downloads, Stop downloads, Remove downloads,
  Open series, Mark series as completed, Mark series as new.
- **G4 Offline-first action queue (outbox):** mark actions are applied locally immediately and sent
  to the server through a general persisted outbox with retries. The outbox absorbs the existing
  bookmark queue and offline playback-session queue.
- **G5 Download manager:** a persisted download queue; every download (single book, chapter range,
  entire series, auto-cache) can be paused, resumed and deleted; retries with backoff on transient
  failures, timeouts and stalls; the notification shows book/series context, percent complete, speed
  and ETA, with Pause/Resume and Delete/Retry actions.
- **G6 Caching and offline:**
  - Disk-backed conditional HTTP cache for all cacheable GET requests, surviving process death,
    serving stale cached responses when offline.
  - Persistent, size-capped cover cache.
  - Full Room catalogue mirror of the library (all books, series, progress) filled by a background
    sync, enabling offline browsing/search/series pages and instant series pages.
- **G7 Delivery:** one implementation plan, one PR on `feat/series-experience`, verified with the
  debug and minified builds on an emulator against the mock ABS server and against the real ABS
  server where appropriate.

### Non-goals

- No changes to the Audiobookshelf server, its database or its plugins.
- No changes to podcast UI or podcast flows; shared code paths must keep `LibraryType.PODCAST`
  working.
- No collections browsing UI, tag editing, metadata editing, or RSS feeds.
- No new third-party libraries; use the existing OkHttp, Room, Coil, Moshi, Hilt, Compose stack.
- No changes to release/Play Store configuration, OAuth schemes, or signing.
- No change to the existing "Downloaded only" (`forceCache`) semantics: it still lists only
  downloaded books. Automatic offline fallback is separate and only applies when the network is
  unavailable/fails and `forceCache` is off.

### Anti-goals (failure conditions even if it "works")

- Never mark progress only locally or only remotely. Either both agree, or an outbox row exists and
  will retry.
- Never delete downloaded audio as a side effect of marking progress.
- Never silently drop pending actions on a transient error; never process queued rows from a
  previous account after logout/login.
- Never cache responses across accounts (HTTP cache and catalogue are cleared on login/logout).
- Never block the main thread with Room, file, or network work.
- Never weaken existing tests or `@Suppress` warnings to get green.

## 3. Decisions made by the user

These were explicitly chosen in the interview and are binding:

1. Series link appears **both** on the Listening now player screen and in the Info sheet, and both
   open the dedicated Series book list.
2. Continue listening shows **two listings**: books in progress and series in progress. The series
   row merges both cases (a series with a book in progress, and a series where a book was finished
   and the next unread book is waiting). Tapping a series card opens the book directly.
3. Long-press scope is **C**: Series page, existing library list pages, and Continue listening
   cards.
4. Per-book and per-series action set is as listed for G3.
5. Mark actions are **enabled for the currently playing book**; playback follows the action — both
   mark as completed and mark as new return playback to the start.
6. Offline handling is **queued**, and the queue is the mechanism for other server actions too.
   The existing bookmark and offline-session queues are **absorbed** into it.
7. All downloads must support **pause, resume and delete** with graceful error/timeout/lag handling
   and retries.
8. Caching approach is **C**: disk HTTP cache **and** full Room catalogue mirror.
9. One unified plan and one PR; the emulator connected to the real ABS server may be used for
   verification.

## 4. Decisions made by the designer (calls to check)

- **In-progress series books stay in "Books in progress" too.** The new row groups them by series;
  the existing row keeps every in-progress book so nothing disappears.
- **Series-in-progress ordering:** series with an active book first, sorted by that book's
  `lastUpdate` descending; then series waiting for their next book, in the server's
  `LabelContinueSeries` order.
- **A series with several in-progress books** shows the book with the greatest `/api/me`
  `lastUpdate` as the card and opens that book (feed order is not used as a proxy for recency).
- **Marking the playing book completed/new:** pause playback, seek to chapter 0 position 0, suspend
  playback sync until play resumes, reset local progress, enqueue the server update, and notify all
  screens to refresh.
- **Series page always shows finished books** (dimmed/check-marked) and does not obey the "Hide
  finished" filter; the summary reads `X of Y listened`.
- **Long-press also has accessible/discoverable alternatives** where it would otherwise be invisible:
  an overflow button (`MoreVert`) on the series header and the same action sheet from the series
  group header menu item.
- **Series-wide destructive/bulk actions ask for confirmation** via the existing
  `ConfirmationBottomSheetComposable` (`Mark all N books as completed/new?`, `Remove downloads for
  this series?`); single-book actions do not.
- **Outbox payloads use generated Moshi adapters.** Payload DTOs (`ProgressUpdatePayload`,
  `BookmarkPayload`, `OfflineSessionPayload`) are annotated `@JsonClass(generateAdapter = true)`; the
  project's `common/moshi` has no reflective Kotlin adapter and none is added.
- **Outbox row state:** each `pending_actions` row is `PENDING` or `BLOCKED`. A permanent server
  error marks it `BLOCKED` and automatic drains skip it until an explicit Retry, login or app
  restart. Transient failures stay `PENDING` with exponential backoff. Successful handlers delete a
  row only if its `updatedAt` still matches the version that was sent.
- **The outbox excludes the active local playback session** (`SyncStateStore.value.localSession`
  id) from `OFFLINE_SESSION` uploads, matching the existing
  `OfflineSessionSyncServiceTest` guarantee.
- **Account reset clears every account-scoped store** on logout and login: outbox, download queue,
  catalogue tables and sync state, `media_progress`, pending bookmarks, in-memory status maps,
  ConditionalCache and the OkHttp disk cache; active downloads are stopped and partial files removed
  first.
- **Retry policy for downloads:** 3 automatic retries after the first attempt (4 attempts total) with
  2 s / 5 s / 15 s backoff, 30 s read timeout as stall detection, HTTP 408/429/5xx and IO/timeout
  errors are transient; 401/403/404 and other 4xx are permanent and stop retries. A manual Retry
  resets attempts.
- **Notification actions act on the whole persisted download queue** (`download_queue` holds only
  unfinished work because a row is deleted on completion): Pause pauses all active/queued rows,
  Resume resumes all paused rows, Delete cancels all rows and removes their `.part` files; already
  completed downloads are untouched.
- **HTTP cache TTLs:** 3600 s for library metadata endpoints including `GET /api/items/{id}`);
  60 s for `/personalized`, `/api/me` and `/api/me/progress/{id}`. Explicit refresh and
  `fetchBookFromServer` send `Cache-Control: max-age=0` to revalidate with ETags; only login/logout
  evicts the whole cache.
- **Catalogue sync request shape:** one `limit=0` items request + one `limit=0` collapsed-series
  request + `/api/me` per library, run on `Dispatchers.IO` after the first library frame (or from
  pull-to-refresh / login) when online and not in `forceCache`, with a staleness window of 6 hours.
  Collapsed series are written before books so `seriesId` resolves from `collapsedSeries.libraryItemIds`.
- **Cover cache location:** app-private `context.cacheDir` with a 200 MB cap, pruned with a single
  mutex, debounced and to ~90% of the cap.

## 5. Current code map (facts the implementation touches)

- **Listening now player:** `ui/screens/player/PlayerScreen.kt` (`player_screen_title` =
  "Listening now", test tag `playerScreen`), `TrackDetailsComposable.kt` (cover, title, subtitle,
  chapter number), `MediaDetailComposable.kt` (Info sheet; series lines with test tag
  `linkedSearchSeries`, currently calling `navController.showLinkedSearch(series.name)`).
- **Navigation:** `ui/navigation/Route.kt`, `AppNavHost.kt`, `AppNavigationService.kt`
  (`showLinkedSearch`, `showPlayer`, `showLibrary`, `showSettings`; no series route).
- **Series helpers:** `common/SeriesOrdering.kt` (`Book.seriesSequence`, `sortedBySeriesPosition`),
  `common/SeriesAuthors.kt` (`mergeAuthorNames`), `domain/DetailedItem.kt`
  (`BookSeries(serialNumber, name, id)`, `DetailedItem.downloadableSeries()`).
- **Series in the library:** `LibraryGrouping.SERIES`, `LibraryEntry.SeriesEntry`, `SeriesComposable.kt`,
  `LibraryGroupComposable.kt`, `LibraryGridGroupComposable.kt`, `LibraryViewModel.fetchGroupBooks`,
  `LibraryAudiobookshelfChannel.fetchSeriesItems` (paged 20 at a time through
  `AudioBookshelfRepository.fetchSeriesItems`, filter `series.<base64(id)>`, sort `sequence`).
- **Continue listening:** `LibraryViewModel.recentBooks` / `fetchRecentListening`,
  `LissenMediaProvider.fetchRecentListenedBooks`, `LissenMediaProvider.mergeLocalRecentProgress`,
  `AudiobookshelfChannel.fetchRecentListenedBooks` (feed + `/api/me` progress),
  `RecentListeningResponseConverter`, `PersonalizedFeedResponse` /
  `PersonalizedFeedItemMetadataResponse` (only title, subtitle, authorName, author),
  `RecentBook`, `ui/screens/library/composables/RecentBooksComposable.kt`, `BookCoverCarousel.kt`,
  `RecentBooksPlaceholderComposable.kt`.
- **Local Room cache (`LocalCacheStorage`, version 26):** `detailed_books` (+ files, chapters, genres,
  playlists), `media_progress`, `libraries`, `cached_bookmark`, `offline_playback_session`.
  Migrations in `Migrations.kt`, exported schemas in `app/schemas/.../26.json`, tests in
  `androidTest/.../LocalCacheStorageMigrationTest.kt`.
- **Bookmarks queue:** `content/cache/temporary/CachedBookmarkProvider.kt` (`PENDING_CREATE` /
  `PENDING_DELETE` rows in `cached_bookmark`, uploaded opportunistically in `fetchBookmarks`).
- **Offline playback sessions:** `content/cache/persistent/api/OfflineSessionRepository.kt` +
  `playback/service/OfflineSessionSyncService.kt` (batch upload to `/api/session/local-all`, exponential
  backoff `retryDelayMillis`, triggered by `networkAvailable && !forceCache && authenticated`).
- **Downloads:** `ContentCachingService` (foreground `dataSync` service, `CACHE_ITEM_ACTION`,
  sequential mutex for series), `ContentCachingManager.cacheMediaItem` / `cacheBookMedia`
  (streams files, reports fraction only), `CachingSessionRegistry` (in-memory jobs/statuses),
  `ContentCachingProgress` (`MutableSharedFlow(replay = 1)`), `ContentCachingNotificationService`,
  `CachingModelView.cache()` / `cacheSeries(DetailedItem)`, `CachedBookRepository.fetchFinishedBookIds`.
- **API caching:** `ConditionalCache` (in-memory `LruCache`, 32 entries) +
  `ConditionalCacheInterceptor` + `SafeApiCall` (`If-None-Match` / 304); `Cacheable` is an empty
  class used as a Retrofit `@Tag` default parameter; `app/src/main/kotlin/org/grakovne/lissen/channel/common/OkHttpClient.kt`
  builds OkHttp with no `Cache`; `app/src/main/kotlin/org/grakovne/lissen/channel/common/ApiClient.kt`
  builds Retrofit with its own `Moshi.Builder().build()` (separate from `common/Moshi.kt`) and
  `AudioBookShelfApiService.kt` builds the client per config; logout calls
  `conditionalCache.invalidateAll()` in `ConnectionSettingsViewModel`; login calls it in
  `LissenMediaProvider.onPostLogin`.
- **Account/offline queues today:** `OfflineSessionSyncService` (triggered by
  `networkAvailable && forceCache.not() && authenticated`, `excluding = syncState.value.localSession?.sessionId`),
  `LibraryPreferences.isForceCache()` ("Downloaded only"), `PreferencesReset.clearAll()` (session,
  connection, active library, playing items), `SyncStateStore.localSession`.

## 6. Domain model and Room schema v27

### 6.1 Domain changes

- `domain/RecentBook.kt`: append `val seriesName: String? = null` **as the last field** (a positional
  constructor call exists in `LocalCacheRepositoryTest.kt:523`).
- `domain/BookProgress.kt` (new, also hosts `BookProgressState` and `mergeBookProgress`):
  `data class BookProgress(val libraryItemId: String, val currentTime: Double, val progress: Double,
  val isFinished: Boolean, val lastUpdate: Long, val progressId: String? = null)` — used by `/api/me`
  and local progress merges (the existing domain `MediaProgress` has no book id or progress row id).
- Outbox payload DTOs (new, each `@Keep @JsonClass(generateAdapter = true)`):
  - `ProgressUpdatePayload(libraryItemId: String, isFinished: Boolean? = null, currentTime: Double? = null, progress: Double? = null, deleteProgressId: String? = null)`
    (Mark completed sends `isFinished = true` with `currentTime = null`; Mark new prefers
    `deleteProgressId` via `DELETE /api/me/progress/{id}`, else `isFinished = false` when un-finishing
    a finished book or `currentTime = 0.0, progress = 0.0` with `isFinished = null` when resetting an
    in-progress book — matching ABS 2.37.1 `MediaProgress.js:190-248`).
  - `BookmarkPayload(libraryItemId: String, title: String, totalPosition: Double, createdAt: Long)`
  - `domain/OfflineSession.kt` carries `@Keep @JsonClass(generateAdapter = true)` directly
    (matching Tasks 4, 10, and 12 — no duplicate `OfflineSessionPayload` DTO).
- `domain/ContinueListening.kt` (new):
  ```kotlin
  @Keep
  data class ContinueListening(
    val books: List<RecentBook> = emptyList(),
    val series: List<SeriesInProgress> = emptyList(),
  )

  @Keep
  data class SeriesInProgress(
    val seriesId: String?,
    val seriesName: String,
    val sequence: String?,
    val book: RecentBook,
    val kind: SeriesInProgressKind,
  )

  enum class SeriesInProgressKind { CURRENT, NEXT }
  ```
- `common/SeriesLabels.kt` (new):
  - `data class SeriesLabel(val name: String, val sequence: String?)`
  - `fun parseSeriesLabels(raw: String?): List<SeriesLabel>`: matches comma-safe segments
    `(.+?)\s+#([^\s,]+)(?:,\s+|$)` iteratively so series names containing `", "` (e.g.
    `"Fred, the Vampire Accountant #01"`, `"Have Sword, Will Travel #01"`) stay intact, and preserves
    any non-blank unmatched trailing text after the last match as `SeriesLabel(tail.trim(), null)`.
    When the raw string has no ` #`, returns one label with `sequence = null`. Empty/blank → empty list.
    Verified 0/1,880 mismatches against the live ABS database.
- `common/SeriesOrdering.kt`:
  - `fun seriesSequenceValue(sequence: String?): Double?` parses `"1"`, `"01"`, `"5.6"`, `"39.5"`,
    `"1-4"` (first number before `-`), and returns `null` for blank, negative, non-finite
    (`"1e309"`), or malformed (`"abc"`, `"1.2.3"`) input.
  - `sortedBySeriesPosition(seriesName)` precomputes each book's sequence key once (no `Regex`
    compile inside the comparator) and sorts deterministically by
    `(numericValue nullsLast, isRangeSequence [single before range], title.lowercase(), id)` so
    float collisions (`'01'`/`'1-19'`, `'4'`/`'04'`, `'01'`/`'01'`) never jump between catalogue-first
    and live ABS network renders.
- `BookProgressState` (co-located inside `domain/BookProgress.kt`):
  ```kotlin
  sealed interface BookProgressState {
    data object NotStarted : BookProgressState
    data class InProgress(val percentage: Int) : BookProgressState
    data object Finished : BookProgressState
  }
  ```
  Derived from `MediaProgress` plus a duration or progress fraction (see §7.4).

### 6.2 `CacheState` and `CacheStatus`

- `domain/CacheStatus.kt`: add `data object Paused : CacheStatus` (keep `Idle`, `Caching`,
  `Completed`, `Error` as data objects so existing equality tests keep passing).
- `content/cache/persistent/CacheState.kt`:
  ```kotlin
  @Keep
  data class CacheState(
    val status: CacheStatus,
    val progress: Double = 0.0,
    val bytesDone: Long = 0L,
    val bytesTotal: Long = 0L,
    val bytesPerSecond: Long = 0L,
    val etaSeconds: Long? = null,
    val message: String? = null,
  )
  ```
  All new fields default so existing `CacheState(CacheStatus.X)` constructors and equality
  assertions keep compiling.

### 6.3 Room tables (version 26 → 27)

`LocalCacheStorage` version becomes 27, with the entities registered in `LocalCacheStorage.kt`,
`MIGRATION_26_27` in `Migrations.kt` **and** added in `LocalCacheModule.provideAppDatabase`
(`.addMigrations(MIGRATION_26_27)`), and the exported schema written to `app/schemas/.../27.json`.

1. **`pending_actions`** (`PendingActionEntity`):
   ```sql
   CREATE TABLE IF NOT EXISTS pending_actions (
     id TEXT NOT NULL PRIMARY KEY,
     type TEXT NOT NULL,
     payload TEXT NOT NULL,
     createdAt INTEGER NOT NULL,
     updatedAt INTEGER NOT NULL,
     attempts INTEGER NOT NULL,
     lastError TEXT,
     state TEXT NOT NULL
   )
   ```
   Indices on `type` (`index_pending_actions_type`) and `state`
   (`index_pending_actions_state`). `state` is `PENDING` or `BLOCKED` (§9.3).
2. **`download_queue`** (`DownloadQueueEntity`):
   ```sql
   CREATE TABLE IF NOT EXISTS download_queue (
     itemId TEXT NOT NULL PRIMARY KEY,
     title TEXT NOT NULL,
     seriesId TEXT,
     seriesTitle TEXT,
     optionId TEXT NOT NULL,
     currentPosition REAL NOT NULL,
     libraryId TEXT,
     libraryType TEXT,
     state TEXT NOT NULL,
     sequential INTEGER NOT NULL,
     bytesDone INTEGER NOT NULL,
     bytesTotal INTEGER NOT NULL,
     attempts INTEGER NOT NULL,
     lastError TEXT,
     enqueuedAt INTEGER NOT NULL,
     updatedAt INTEGER NOT NULL
   )
   ```
   Index on `seriesId` (`index_download_queue_seriesId`). `sequential` mirrors
   `ContentCachingTask.sequential` so a recovered series download stays serial.
3. **`catalog_books`** (`CatalogBookEntity`):
   ```sql
   CREATE TABLE IF NOT EXISTS catalog_books (
     id TEXT NOT NULL PRIMARY KEY,
     title TEXT NOT NULL,
     subtitle TEXT,
     author TEXT,
     narrator TEXT,
     publisher TEXT,
     year TEXT,
     description TEXT,
     duration REAL NOT NULL,
     libraryId TEXT,
     seriesJson TEXT,
     seriesNames TEXT,
     seriesId TEXT,
     genresJson TEXT,
     addedAt INTEGER NOT NULL,
     updatedAt INTEGER NOT NULL,
     syncedAt INTEGER NOT NULL
   )
   ```
   Indices on `libraryId` and `seriesId`, plus composite `(libraryId, title)` and
   `(libraryId, author)` for paged ordering (`index_catalog_books_libraryId_title`,
   `index_catalog_books_libraryId_author`).
4. **`catalog_series`** (`CatalogSeriesEntity`):
   ```sql
   CREATE TABLE IF NOT EXISTS catalog_series (
     id TEXT NOT NULL PRIMARY KEY,
     libraryId TEXT,
     name TEXT NOT NULL,
     author TEXT,
     bookCount INTEGER NOT NULL,
     coverItemIds TEXT,
     description TEXT,
     addedAt INTEGER NOT NULL,
     updatedAt INTEGER NOT NULL
   )
   ```
   Index on `libraryId`.
5. **`catalog_state`** (`CatalogStateEntity`): `libraryId TEXT NOT NULL PRIMARY KEY,
lastSyncedAt INTEGER NOT NULL`. Records the 6-hour staleness window and is cleared with the
   catalogue.
6. **`catalog_book_series`** (`CatalogBookSeriesEntity`):
   ```sql
   CREATE TABLE IF NOT EXISTS catalog_book_series (
     bookId TEXT NOT NULL,
     seriesId TEXT NOT NULL,
     sequence TEXT,
     PRIMARY KEY(bookId, seriesId)
   )
   ```
   Index on `seriesId` (`index_catalog_book_series_seriesId`). Stores every `(bookId, seriesId)`
   membership from `collapsedSeries.libraryItemIds` plus the series-specific `sequence` matched via
   `parseSeriesLabels(item.media.metadata.seriesName)`, so multi-series books (`Night Fall`:
   `Secret Histories (Eddie Drood) #12` and `Nightside #13`) appear in every series offline in the
   right reading order.

Migration `MIGRATION_26_27` lands atomically in Wave 1B (dropping `offline_playback_session` and
removing `OfflineSessionEntity`, `OfflineSessionDao`, and `OfflineSessionEntityMapping*` in the same
step so `27.json` is generated once cleanly and passes `MigrationTestHelper.runMigrationsAndValidate`):

- create the six tables and indices above;
- copy every row of `offline_playback_session` into `pending_actions` with
  `id = "offline_session:" || id`, `type = "OFFLINE_SESSION"`, `payload` = JSON of
  `OfflineSessionPayload` (a `@JsonClass(generateAdapter = true)` DTO), `createdAt = startedAt`,
  `updatedAt = updatedAt`, `attempts = 0`, `state = 'PENDING'`;
- copy every `cached_bookmark` row with `syncState = 2` (`PENDING_CREATE`) or `3` (`PENDING_DELETE`)
  into `pending_actions` with the **single runtime id scheme**
  `bookmark:create:<libraryItemId>:<positionSeconds>` or
  `bookmark:delete:<libraryItemId>:<positionSeconds>` (the `cached_bookmark.totalPosition` column
  is already `Long` seconds; `type` is `BOOKMARK_CREATE` / `BOOKMARK_DELETE`), `payload` = JSON of
  `BookmarkPayload`, `createdAt = createdAt`, `updatedAt = createdAt`, `attempts = 0`,
  `state = 'PENDING'`;
- `DROP TABLE offline_playback_session`.

`media_progress` is reused unchanged as the single local progress store for downloaded and
catalogued books (it has no foreign key to `detailed_books`).

DELETE operations on downloaded books (`CachedBookRepository.removeBook`) keep deleting the
`media_progress` row as today, but the catalogue row and its progress stay usable offline until the
next sync: `removeBook` deletes the `detailed_books` row (and its child rows) and only clears the
`media_progress` row if `CachedBookDao.isInCatalog(bookId)` (`SELECT EXISTS(SELECT 1 FROM
catalog_books WHERE id = :bookId)`) is false — avoiding injecting `CatalogDao` into
`CachedBookRepository`. `CachedBookDao.dropCache()` does not delete `media_progress` rows for books
present in `catalog_books`. Catalogue rows are kept.

Both `backup_rules.xml` and `data_extraction_rules.xml` exclude all four Room SQLite files in Wave 0:
`lissen_local_cache_storage`, `lissen_local_cache_storage-wal`, `lissen_local_cache_storage-shm`,
and `lissen_local_cache_storage-journal`.

Account reset (§9.3, §11.3) clears all six tables (`pending_actions`, `download_queue`,
`catalog_books`, `catalog_book_series`, `catalog_series`, `catalog_state`) plus `media_progress` and
pending bookmarks on logout and login.

## 7. Feature 1 — Series link on Listening now and the Series screen

### 7.1 Navigation

- `Route.kt`:
  - `const val ROUTE_SERIES = "series_screen"`
  - `ARG_SERIES_ID = "seriesId"`, `ARG_SERIES_NAME = "seriesName"`,
    `ARG_SERIES_LIBRARY_ID = "seriesLibraryId"`, `ARG_SERIES_LIBRARY_TYPE = "seriesLibraryType"`
  - `ROUTE_SERIES_PATTERN = "$ROUTE_SERIES/{$ARG_SERIES_ID}?$ARG_SERIES_NAME={$ARG_SERIES_NAME}&$ARG_SERIES_LIBRARY_ID={$ARG_SERIES_LIBRARY_ID}&$ARG_SERIES_LIBRARY_TYPE={$ARG_SERIES_LIBRARY_TYPE}"`
  - `fun seriesRoute(seriesId, seriesName, libraryId, libraryType): String` (URI-encoding every
    argument, same style as `playerRoute`).
- `AppNavigationService.showSeries(seriesId: String, seriesName: String, libraryId: String?,
  libraryType: LibraryType?)` → no-op on a blank `seriesId`, otherwise
  `host.navigate(seriesRoute(...)) { launchSingleTop = true }`. Every caller passes the four
  positional/named arguments explicitly; `libraryId` defaults to
  `preferences.getPreferredLibrary()?.id` inside `SeriesViewModel.open`, and `libraryType` is parsed
  defensively (`runCatching { LibraryType.valueOf(...) }.getOrNull()`).
- Add `AppNavigationService.showPlayerFromSeries(seriesRoute: String, bookId: String, title: String, subtitle: String?)`:
  in Navigation 2.10.2, `popUpTo(ROUTE_PLAYER)` silently no-ops (registered route is
  `ROUTE_PLAYER_PATTERN`), and `popUpTo(ROUTE_PLAYER_PATTERN) { inclusive = true }` from
  `[Library, Player(A), Series(S)]` would destroy `Series(S)` too. Instead, check
  `runCatching { host.getBackStackEntry(ROUTE_PLAYER_PATTERN) }.isSuccess`; when true, navigate to
  `seriesRoute` with `popUpTo(ROUTE_PLAYER_PATTERN) { inclusive = true }; launchSingleTop = true`
  then navigate to `playerRoute(...)` with `launchSingleTop = true` (producing exact back stack
  `[Library, Series(S), Player(B)]`); `SeriesScreen`'s back action falls back to
  `showLibrary(clearHistory = true)` when `host.previousBackStackEntry == null` (e.g.
  `CONTINUE_PLAYBACK` launches where `Player(A)` was the start destination).
- `AppNavHost.kt` registers the `ROUTE_SERIES_PATTERN` composable (args: seriesId required string,
  others nullable strings) and passes them to `SeriesScreen`.
- Navigating from the player to the series screen and back must leave playback state intact (the
  player is in the back stack; no new player instance is opened).

### 7.2 Series link on the player screen (Listening now)

- Add a `SeriesLinksComposable(series: List<BookSeries>, onSeriesClick: (BookSeries) -> Unit)`
  composable under the title/subtitle and above the chapter line.
- In `TrackDetailsComposable` (narrow layout) render it right after the subtitle block, before the
  chapter number `Text` (`testTag("playerChapterNumber")`).
- In `PlayerArtworkAndControlsWide` (`PlayerScreen.kt`, two-pane layout) render the same block right
  after the title `Text` and before the chapter number `Text`.
- Each non-blank series renders as `"<name>"` or `"<name> #<serialNumber>"` with
  `Modifier.testTag("playerSeriesLink_<index>")`, clickable with no ripple (matching the Info sheet
  style), color `colorScheme.primary` or `onBackground.copy(alpha = 0.6f)` with underline, and
  `onClick` = `navController.showSeries(series.id, series.name, playingBook.libraryId,
  playingBook.libraryType)`.
- Hidden for podcasts (`libraryType == LibraryType.PODCAST`) or when `series` has no non-blank name.
- If a series entry has a blank/missing `id`, fall back to `navController.showLinkedSearch(series.name)`
  (no crash, no dead link).

### 7.3 Info sheet series link

- In `MediaDetailComposable`, keep the existing series label rendering, keep
  `Modifier.testTag("linkedSearchSeries")` (and add `seriesLink_<index>` if a distinct tag is
  useful), and change the click from `navController.showLinkedSearch(series.name)` to:
  - `series.id` non-blank → `navController.showSeries(series.id, series.name, playingBook.libraryId,
    playingBook.libraryType)`
  - otherwise → existing `showLinkedSearch(series.name)` fallback.
- Dismiss the sheet before navigating (as today).
- The series labels are hidden when `libraryType == LibraryType.PODCAST` (the sheet currently renders
  them for any item because `MediaDetailComposable.kt:106-134` has no type check; the new
  `MediaDetailComposableTest` asserts "no series link for podcast").

### 7.4 Series screen

New files:

- `ui/screens/series/SeriesScreen.kt`
- `ui/screens/series/SeriesViewModel.kt`
- `ui/screens/series/composables/SeriesHeaderComposable.kt`
- `ui/screens/series/composables/SeriesBookRowComposable.kt`

**`SeriesViewModel`** (`@HiltViewModel`, injects `LissenMediaProvider`, `LocalCacheRepository`,
`CatalogRepository`, `CachingModelView`-independent cache state via `ContentCachingManager` or
`DownloadQueueRepository`, `PlayerViewModel`/`MediaRepository` for playing-book action hooks):

- `fun open(seriesId: String, seriesName: String, libraryId: String?, libraryType: LibraryType?)`
  (called from a `LaunchedEffect(seriesId, libraryId)` in the screen; also handles re-entry).
- State: `StateFlow<SeriesUiState>`:
  ```kotlin
  data class SeriesUiState(
    val loading: Boolean = true,
    val title: String = "",
    val author: String? = null,
    val coverItemIds: List<String> = emptyList(),
    val books: List<SeriesBookUi> = emptyList(),
    val error: Boolean = false,
  )
  data class SeriesBookUi(
    val book: Book,
    val sequence: String?,
    val progressState: BookProgressState,
    val progress: Double,
    val isDownloaded: Boolean,
    val downloadState: CacheState,
  )
  ```
- Loading, in order:
  1. **Catalogue first** (instant, only when `!forceCache`): `CatalogRepository.fetchSeries(seriesId,
     seriesName)` plus `media_progress` rows → show immediately if non-empty.
  2. **Force-cache / downloaded-only**: `LocalCacheRepository.fetchSeriesItems(libraryId, seriesId,
     includeFinished = true)` (downloaded `detailed_books` only); no network call. The screen lists
     only downloaded books in this mode, matching the existing `Downloaded only` semantics.
  3. **Network** (when `!forceCache`): `LissenMediaProvider.fetchSeriesItems(libraryId, seriesId,
     libraryType, includeFinished = true)`. The remote series fetch uses `limit=0` so the whole
     series arrives in one request (verified live: 22 books, 39,867 B, 0.02 s; 77-book series = one
     request instead of four pages of 20).
     - On success: also upsert into catalogue, then load progress:
       - remote progress via `LissenMediaProvider.fetchMediaProgress()` (`GET /api/me`) returning
         `BookProgress` with its `libraryItemId`,
       - local progress via `LocalCacheRepository.fetchMediaProgress(bookIds)`,
       - merge by max `lastUpdate` per book.
  4. **Failure / offline**: keep the catalogue/downloaded data if present (and show an offline
     indication), otherwise show the error state with a Retry button.
- Ordering: `books.sortedBySeriesPosition(seriesName)` (uses the upgraded parser). Displayed sequence
  is `book.seriesSequence(seriesName) ?: (index + 1).toString()`, matching the library `SeriesBooks`
  convention.
- Progress state: finished when `isFinished`; in progress when `currentTime > 0` with
  `percentage = ((progressFraction ?: safeRatio(currentTime, duration)) * 100)` where
  `safeRatio` returns 0 for non-finite numerator, or denominator `<= 0`, and the value is clamped to
  `0..100` before `roundToInt()` (never throws on NaN/Infinity); otherwise not started.
- Live updates: observes one shared `StateFlow` download snapshot (`isDownloaded` comes from a single
  chunked `SELECT id FROM detailed_books WHERE id IN (…)`, never a per-row `fetchBook`) and a
  `ProgressChangeNotifier` so long-press actions update rows without leaving the screen.
- Tapping a book calls `navController.showPlayerFromSeries(seriesRoute, book.id, book.title,
  book.subtitle)` (§7.1).

**`SeriesScreen` UI** (`Scaffold` + `TopAppBar`):

- Top bar: back button (`testTag("seriesBackButton")`), title = series name, overflow
  `IconButton(Icons.Outlined.MoreVert, testTag("seriesActionsButton"))` opening the series action
  sheet.
- Header (`testTag("seriesHeader")`, long-press → series action sheet): `GroupCoverStack` with
  `GroupCoverKey(seriesId, coverItemIds.take(3))`, series name (`headlineSmall`), author
  (`bodyMedium`, alpha 0.6), summary `"X of Y listened"` (`R.string.series_progress_summary`,
  also showing `series_books_count` if helpful).
- Body (`LazyColumn`, `testTag("seriesBookList")`):
  - loading placeholder rows while first load has no data;
  - error fallback with a retry button;
  - each book row `testTag("seriesBook_<id>")`, `combinedClickable(onClick = open player,
    onLongClick = open book action sheet)`:
    - sequence label in the reserved-width style of `SeriesSequenceLabel` (make it shared/public or
      duplicate the small composable);
    - cover 64 dp (`AsyncShimmeringImage` + `BookCoverKey(book.id)`);
    - title (2 lines max) and author (1 line, alpha 0.6);
    - state label `testTag("seriesBookState_<id>")`:
      - finished → check icon + `R.string.series_book_state_finished` ("Finished");
      - in progress → thin progress bar + `"<n>%"`;
      - not started → `R.string.series_book_state_not_started` ("Not started");
    - small download indicator when downloaded / downloading / paused / error.
  - Tapping a row calls `navController.showPlayer(book.id, book.title, book.subtitle)`.
- On return to the screen (after marking a book in the player), the ViewModel refreshes on
  `ProgressChangeNotifier` and on `ON_RESUME` (reload from catalogue + progress).

**Other entry points to the Series screen:**

- `FinishedBookSuggestionComposable`: `onSeeAll` for `FinishedSuggestionSource.SERIES` → series page
  when the book's series has an id, else linked search.
- Library `By Series` group long-press menu: `Open series` → series page.
- Continue listening series card long-press menu: `Open series` → series page.

### 7.5 Strings (English defaults in `values/strings.xml`; other locales fall back to English)

- `series_screen_title` = "Series"
- `series_progress_summary` = "%1$d of %2$d listened"
- `series_book_state_finished` = "Finished"
- `series_book_state_not_started` = "Not started"
- `series_empty` = "No books found in this series"
- `series_loading_error` = "Unable to load this series"
- `action_open_series` = "Open series" (single shared key — replaces duplicate `series_action_open` / `player_series_open` keys)
- `series_books_count` already exists as a `<plurals>` ("%d book" / "%d books"); use
  `pluralStringResource`.

## 8. Feature 2 — Continue listening split

### 8.1 Feed models (`PersonalizedFeedResponse.kt`)

```kotlin
data class PersonalizedFeedItemMediaResponse(
  val id: String,
  val metadata: PersonalizedFeedItemMetadataResponse? = null,
)

data class PersonalizedFeedItemMetadataResponse(
  val title: String = "",
  val subtitle: String?,
  val authorName: String?,
  val author: String?,
  val seriesName: String? = null,
  val series: PersonalizedFeedSeriesResponse? = null,
)

@Keep
@JsonClass(generateAdapter = true)
data class PersonalizedFeedSeriesResponse(
  val id: String? = null,
  val name: String? = null,
  val sequence: String? = null,
)
```

`series` is an object on the live server for `LabelContinueSeries` and absent elsewhere. Register a
small custom Moshi adapter for `PersonalizedFeedSeriesResponse?` that reads `BEGIN_OBJECT` as one
entry, `BEGIN_ARRAY` as the first entry, `BEGIN_STRING` as a name-only entry and `NULL` as null.
The adapter **must be registered on the `Moshi` instance used by Retrofit in
`app/src/main/kotlin/org/grakovne/lissen/channel/common/ApiClient.kt:34-38`** (which is a separate
`Moshi.Builder().build()` from `common/Moshi.kt`), otherwise a server `series` array or unexpected
shape would fail the whole personalized feed with `JsonDataException`. `metadata` and `title` get
nullable/default values for the same reason.

### 8.2 Converter (`RecentListeningResponseConverter`)

Keep `apply(response, progress): List<RecentBook>` for existing callers (shortcuts, Android Auto
tree) and add:

```kotlin
fun applyContinueListening(
  response: List<PersonalizedFeedResponse>,
  progress: Map<String, Pair<Long, Double>>,
): ContinueListening
```

Rules:

- Books in progress: same as today's `apply` on the `LabelContinueListening` shelf, but
  `RecentBook.seriesName = metadata.seriesName?.takeIf { it.isNotBlank() }`.
- Series in progress:
  1. Walk the `LabelContinueListening` entities. For each with a non-blank `seriesName`, parse the
     first label with `parseSeriesLabels`. Group by normalized series name (`trim().lowercase()`) and
     keep the book with the **greatest `/api/me` `lastUpdate`** (falling back to feed order when
     `lastUpdate` is null); add `SeriesInProgress(seriesId = null, seriesName = label.name,
     sequence = label.sequence, book = recentBook, kind = CURRENT)`.
  2. Walk the `LabelContinueSeries` entities in server order. Use `metadata.series` for
     `id/name/sequence` (fallback to the parsed `seriesName`). If the normalized name is not already
     present from step 1, add `SeriesInProgress(seriesId, seriesName, sequence, book = recentBook,
     kind = NEXT)`.
  3. Result order: all `CURRENT` entries sorted by their selected book's `lastUpdate` descending,
     then all `NEXT` entries in server order.
  4. A series with both an in-progress book and a next unread book is shown once as `CURRENT` and
     opens the in-progress book.
- `LabelContinueListening` progress percentage/update keep coming from the `/api/me` map as today.
  `NEXT` entries have `listenedPercentage = null`.

### 8.3 Channel and provider

- `MediaChannel.kt`:
  ```kotlin
  // default for podcast channel: old shelf mapped to books only
  suspend fun fetchContinueListening(libraryId: String): OperationResult<ContinueListening> =
    fetchRecentListenedBooks(libraryId).map { ContinueListening(books = it) }

  suspend fun fetchMediaProgress(): OperationResult<List<BookProgress>> = error / not implemented
  suspend fun updateMediaProgress(request: UpdateMediaProgressRequest): OperationResult<Unit> // abstract
  suspend fun batchUpdateMediaProgress(requests: List<UpdateMediaProgressRequest>): OperationResult<Unit> // abstract
  ```
  The write methods (`updateMediaProgress`, `batchUpdateMediaProgress`) are **abstract** — or default to
  `OperationResult.Error(OperationError.InternalError)` — so a channel that forgets to override them
  can never turn an outbox write into a silent local-only success. `fetchMediaProgress` returns
  `BookProgress` including `libraryItemId`.
- `AudiobookshelfChannel.fetchContinueListening`: runs `fetchUserInfoResponse()` and
  `fetchPersonalizedFeed(libraryId)` concurrently (same as `fetchRecentListenedBooks` today) and maps
  with `applyContinueListening`.
- `LissenMediaProvider.fetchContinueListening(libraryId)`:
  - forceCache → `localCacheRepository.fetchContinueListening(libraryId)`;
  - remote → `channel.fetchContinueListening(libraryId)`; on success also persist to catalogue
    (§11.4) and merge local pending progress by latest `lastUpdate`; on failure fall back to
    `localCacheRepository.fetchContinueListening(libraryId)` when non-empty, else return the error.

### 8.4 Local derivation (`LocalCacheRepository.fetchContinueListening`)

- Books in progress: `CachedBookRepository.fetchRecentBooks(libraryId)` (downloaded `detailed_books`
  joined with `media_progress`, **filtered to `mp.isFinished = 0 AND mp.currentTime > 0`**, ordered by
  `lastUpdate DESC`, limit 10), mapped to `RecentBook` with `seriesName` from `seriesJson` (first
  entry `title #sequence`).
- Series in progress:
  - forceCache (Downloaded only): derived from downloaded `detailed_books` joined with
    `media_progress` only (same CURRENT/NEXT rules below).
  - Offline with catalogue / remote success: `CatalogRepository.fetchSeriesInProgress(libraryId)`:
    - one SQL join over `catalog_series` + `catalog_books` + `media_progress` for the library (not an
      N+1 loop over 265 series);
    - if any book is `isFinished = 0 AND currentTime > 0` → `CURRENT` using the book with the
      greatest `media_progress.lastUpdate`;
    - else if at least one book is finished and at least one is unfinished → `NEXT` using the lowest
      sequence unfinished book;
    - order by the maximum `media_progress.lastUpdate` in the series, descending; cap at 10; series
      with no finished/in-progress books are excluded.
- If the catalogue is empty (fresh install before sync), the series list is simply empty; books in
  progress still show.

### 8.5 `LibraryViewModel` and UI

- Replace `_recentBooks: MutableStateFlow<List<RecentBook>>` with
  `_continueListening: MutableStateFlow<ContinueListening>` and `val continueListening`.
  `fetchRecentListening()` calls `mediaChannel.fetchContinueListening(preferredLibrary)` (keep the
  same function name so `refreshLibraryContent` keeps its shape) and updates `recentBookUpdating` as
  today. `LibraryViewModelTest` and `LibraryGridScreenTest` are updated for the new method/model.
- `LibraryScreen`:
  - `isRecentVisible()` = `!searchRequested && (continueListening.books.isNotEmpty() ||
continueListening.series.isNotEmpty())` — no longer gated on `networkService.isNetworkAvailable()
|| cachingModelView.localCacheUsing()`, so offline/local/catalogue content is shown when present
    and the block is hidden when there is nothing to show.
  - The `recent_books` lazy item renders `ContinueListeningComposable` (renamed/expanded
    `RecentBooksComposable`) when visible, otherwise the placeholder.
  - `navBarTitle` still switches to "Continue listening" while the block is the first visible item.
  - Long-press callbacks open the book action sheet (book card) or series action sheet (series card).
- `ContinueListeningComposable`:
  - Books section: if `books` non-empty → section header `R.string.library_screen_books_in_progress_title`
    = "Books in progress" (`testTag("booksInProgressHeader")`) + `BookCoverCarousel` with
    `onClick` → `navController.showPlayer(book.id, book.title, book.subtitle)`, `onLongClick` → book
    actions, per-item test tag `bookInProgress_<id>`.
  - Series section: if `series` non-empty → section header
    `R.string.library_screen_series_in_progress_title` = "Series in progress"
    (`testTag("seriesInProgressHeader")`) + `BookCoverCarousel` where each `CarouselBook` is:
    - `id = entry.book.id`, `coverModel = BookCoverKey(entry.book.id)`,
    - `title = entry.seriesName`,
    - `subtitle`:
      - `CURRENT`: `"Book <sequence> · <percent>%"` (or `"<percent>%"` when no sequence),
      - `NEXT`: `"Next: <book.title>"`,
    - `author = entry.book.author`,
    - `progress = entry.book.listenedPercentage / 100f` for `CURRENT`, `null` for `NEXT`,
    - per-item test tag `seriesInProgress_<seriesId or normalized name>`.
    - `onClick` → `navController.showPlayer(entry.book.id, entry.book.title, entry.book.subtitle)`
      (opens the in-progress book for `CURRENT`, the next unread book for `NEXT`).
    - `onLongClick` → series action sheet; series id is `entry.seriesId`, or resolved by name from
      `CatalogRepository.findSeriesIdByName(name)` when null; if still unresolved, the sheet shows
      the book actions for `entry.book`.
- `BookCoverCarousel`:
  - add `onLongClick: ((CarouselBook) -> Unit)? = null`,
  - add `itemTestTagProvider: ((CarouselBook) -> String)? = null` (used when per-item tags are needed;
    the existing `itemTestTag` string stays for the finished suggestion),
  - replace `clickable` with `combinedClickable(onClick = ..., onLongClick = ...)`.
- Placeholder: `RecentBooksPlaceholderComposable` keeps a single shimmering row (or shows two
  shimmering rows when both sections are expected); no functional change required.

## 9. Feature 3 — Book and series actions

### 9.1 Action catalogue

Per book (`BookActionTarget(bookId, title, author, libraryId, libraryType, seriesId, seriesName,
seriesSequence)`):

| Action | Shown when | Effect |
| --- | --- | --- |
| Mark as completed | progress is not finished | local progress = finished at 0, enqueue `PROGRESS_UPDATE` `isFinished=true` |
| Mark as new | progress is not unplayed | local progress = 0/unplayed, enqueue `PROGRESS_UPDATE` (`deleteProgressId` → `DELETE /api/me/progress/{id}`, else `isFinished=false` for finished or `{currentTime=0.0, progress=0.0}` for in-progress, per §9.3) |
| Download book | not downloaded, not queued | enqueue full-book download (`AllItemsDownloadOption`) |
| Pause download | download active | pause queue row |
| Resume download | download paused | resume queue row |
| Stop download | queued or active | cancel queue row + delete `.part`, keep already downloaded files |
| Remove download | downloaded | cancel if active + `dropCache(bookId)` (deletes audio files and `detailed_books` row) |
| Retry download | download error | reset attempts and requeue |
| Open series | book belongs to a series | navigate to Series screen |

Per series (`SeriesActionTarget(seriesId, seriesName, libraryId, libraryType)`):

| Action | Effect |
| --- | --- |
| Open series | navigate to Series screen |
| Download entire series | resolve series books (`fetchSeriesItems(includeFinished=true)`), skip finished and already downloaded/queued, enqueue the rest sequentially with `seriesId` |
| Pause downloads | pause all queued/active download rows of the series |
| Resume downloads | resume all paused rows of the series |
| Stop downloads | cancel active/queued rows of the series and delete their `.part` files; already downloaded books stay |
| Remove downloads | stop + `dropCache(bookId)` for every book of the series that is downloaded |
| Mark series as completed | confirm, then local+outbox mark completed for every book of the series |
| Mark series as new | confirm, then local+outbox mark new for every book of the series |

Rules common to both tables:

- In `forceCache` ("Downloaded only") every download action is disabled/hidden, matching
  `DownloadsComposable`; mark actions and Open series remain available on downloaded books.
- `Open series` is shown only when a series id is known or resolvable: from `DetailedItem.series`
  / `LibraryEntry.SeriesEntry`, from `catalog_books.seriesId`, or from
  `CatalogRepository.findSeriesIdByName(name)`. When it cannot be resolved (empty catalogue and no
  id), the row is hidden rather than navigating to an empty screen. For the one 2-series book, the
  action opens the first resolved series; the player and Info sheet list every series separately.

### 9.2 UI surfaces

- New composables:
  - `ui/screens/common/BookActionSheet.kt` — `LissenModalBottomSheet` with header
    (cover/title/author + current state) and action rows. `testTag("bookActionSheet")` and action
    test tags `actionMarkCompleted`, `actionMarkNew`, `actionDownload`, `actionPauseDownload`,
    `actionResumeDownload`, `actionStopDownload`, `actionRemoveDownload`, `actionRetryDownload`,
    `actionOpenSeries`.
  - `ui/screens/common/SeriesActionSheet.kt` — `testTag("seriesActionSheet")` and tags
    `actionOpenSeries`, `actionDownloadSeries`, `actionPauseSeriesDownloads`,
    `actionResumeSeriesDownloads`, `actionStopSeriesDownloads`, `actionRemoveSeriesDownloads`,
    `actionMarkSeriesCompleted`, `actionMarkSeriesNew`.
  - `ui/screens/common/ConfirmationSheet.kt` reuses existing `ConfirmationBottomSheetComposable`
    (settings/composable) or the alert dialog style for bulk confirmations.
- `BookComposable` / `LibraryItemRowComposable` / `LibraryGridItemComposable`: add optional
  `onLongClick: (() -> Unit)? = null`, use `combinedClickable(onClick, onLongClick)`.
- `SeriesComposable` / `LibraryGroupComposable` / `LibraryGridGroupComposable`: add optional
  `onLongClick` for the series header (list and grid tile).
- `LibraryScreen` and `SeriesScreen`: hold `bookActionTarget: BookActionTarget?` /
  `seriesActionTarget: SeriesActionTarget?` state, render the sheets, and delegate to
  `ContentActionsViewModel`.
- Long-press on a Continue listening book card opens the book sheet; long-press on a series card
  opens the series sheet; long-press on a library book row/tile opens the book sheet; long-press on
  a `By Series` entry opens the series sheet.
- `ContentActionsViewModel` (`@HiltViewModel`, new):
  - injects `LissenMediaProvider`, `LocalCacheRepository`, `PendingActionRepository`,
    `MediaRepository`, `PlaybackSynchronizationService`, `LibraryPreferences`,
    `ProgressChangeNotifier`, `DownloadQueueRepository`, `ContentCachingProgress` (lower-level
    singletons, **not** `@HiltViewModel` `CachingModelView`/`PlayerViewModel`, which would create
    unmanaged instances with their own `viewModelScope` and per-instance status maps);
  - exposes `observeBookState(bookId): Flow<BookActionState>` (progress from `media_progress`,
    download state from the shared download snapshot, downloaded flag from one chunked
    `SELECT id FROM detailed_books WHERE id IN (…)` query — not a per-row
    `LocalCacheRepository.fetchBook(bookId)`, which runs a `@Transaction` with five `@Relation`
    queries per book);
  - exposes `observeSeriesState(seriesId)` if needed;
  - methods `markBookCompleted(target)`, `markBookNew(target)`, `markSeriesCompleted(target)`,
    `markSeriesNew(target)`, `downloadBook(target)`, `pauseDownload(bookId)`,
    `resumeDownload(bookId)`, `stopDownload(bookId)`, `removeDownload(bookId)`,
    `downloadSeries(target)`, `pauseSeries(seriesId)`, `resumeSeries(seriesId)`,
    `stopSeries(seriesId)`, `removeSeriesDownloads(target)`, `resolveSeriesId(seriesName)`.

### 9.3 Outbox schema and behaviour

**Entity:** `PendingActionEntity(id, type, payload, createdAt, updatedAt, attempts, lastError,
state)` where `state` is `PENDING` or `BLOCKED`.

**Action types** (`domain/PendingActionType` strings):

- `PROGRESS_UPDATE` — id `progress:<libraryItemId>`, payload
  `ProgressUpdatePayload(libraryItemId, isFinished, currentTime, progress, deleteProgressId)`:
  Mark completed sets `isFinished = true, currentTime = null` (never sends `currentTime = 0.0` with
  `isFinished = true`, avoiding ABS 2.37.1 `MediaProgress.js:245`); Mark new sets `deleteProgressId`
  when known (`DELETE /api/me/progress/{id}`), else `isFinished = false` (finished book) or
  `currentTime = 0.0, progress = 0.0, isFinished = null` (in-progress book). Coalescing: a second
  action for the same book overwrites the row (last intent wins), resets `attempts = 0` and
  `state = PENDING`.
- `BOOKMARK_CREATE` — id `bookmark:create:<libraryItemId>:<positionSeconds>`, payload
  `BookmarkPayload(libraryItemId, title, totalPosition, createdAt)`.
- `BOOKMARK_DELETE` — id `bookmark:delete:<libraryItemId>:<positionSeconds>`, payload
  `BookmarkPayload(...)`. Enqueueing a delete removes any pending create for the same bookmark, and
  vice versa. The position unit is seconds everywhere (the `cached_bookmark.totalPosition` column is
  already `Long` seconds), so migrated and runtime rows share one id scheme.
- `OFFLINE_SESSION` — id `offline_session:<sessionId>`, payload `OfflineSessionPayload`. Updated in
  place by `OfflineSessionRepository.record` via `accumulateOfflineSession`.

All payloads are serialized with generated Moshi adapters (`@JsonClass(generateAdapter = true)` DTOs,
§6.1); `common/moshi` has no reflective Kotlin adapter.

**`PendingActionRepository`** wraps `PendingActionDao`:
`enqueueProgressUpdate(itemIds, isFinished)`, `enqueueBookmarkCreate(bookmark)`,
`enqueueBookmarkDelete(bookmark)`, `upsertOfflineSession(session, accumulator)`, `fetchAll()`,
`fetchById(id)`, `deleteIfUnchanged(id, updatedAt)`, `delete(id)`, `updateFailure(id, attempts,
lastError, state, updatedAt)`, `dropAll()`, `dropOfflineSessions()`.

**`PendingActionProcessor`** (`@Singleton`, `RunningComponent`, new file
`content/outbox/PendingActionProcessor.kt`):

- Triggers:
  - `onCreate`: collect `combine(networkService.networkAvailable,
    sessionPreferences.authenticatedFlow) { online, authed -> online && authed }`
    `distinctUntilChanged()` and run a drain pass when true (`forceCache` is a view filter, not
    offline, so it is not part of the trigger);
  - every `enqueue*` calls `requestDrain()` so actions attempt immediately when online;
  - after successful login (`onPostLogin`) and on app foreground.
- Concurrency & locking (**`OutboxGate`** — prevents non-reentrant Kotlin `Mutex` deadlocks):
  - Pair an `AtomicLong sessionGeneration` with a short **DB-only** `dbMutex` strictly wrapping leaf
    Room read-modify-write ops (NEVER held across HTTP calls, `cancelAndJoin()`, nested repository
    calls, or `onEnqueued` callbacks).
  - `drainOnce()` snapshots `gen = outboxGate.generation()` and fetches `PENDING` rows under
    `dbMutex`, runs HTTP I/O lock-free, then re-acquires `dbMutex` to commit `deleteIfUnchanged` /
    `updateFailure` only if `gen == outboxGate.generation()`.
  - `enqueue*` runs under `dbMutex` and invokes `onEnqueued` **after** releasing `dbMutex`.
- Drain loop:
  1. Reset `BLOCKED` rows on `onCreate()` and `onPostLogin()` via `pendingActionRepository.resetBlocked()`.
     Fetch all `PENDING` actions ordered by `createdAt ASC` (`BLOCKED` rows skipped).
  2. Partition `PROGRESS_UPDATE` rows: `DELETE /api/me/progress/{id}` rows run individually (404 =
     success); PATCH rows (`{isFinished: true}` or `{isFinished: false}` or `{currentTime: 0.0,
     progress: 0.0}`) batch up to 50 via `mediaProvider.batchUpdateMediaProgress(...)` (falling back
     to single `updateMediaProgress` calls on permanent client error). Delete on success with
     `deleteIfUnchanged(id, updatedAt)`.
  3. For each `BOOKMARK_CREATE` / `BOOKMARK_DELETE`: check remote/local bookmark list by
     item+position+title before `BOOKMARK_CREATE` so timeout retries never duplicate; treat
     `BOOKMARK_DELETE` 404 as success; update `cached_bookmark` and `deleteIfUnchanged(id, updatedAt)`.
  4. For `OFFLINE_SESSION` rows: pass every row **except the active local session**
     (`syncState.value.localSession?.sessionId`) to `OfflineSessionSyncService.uploadOnce(...)`,
     which returns a sealed result (`Acknowledged` / `TransientError` / `PermanentError`); drop
     acknowledged ids via `deleteIfUnchanged`, backoff transient errors, and mark permanent failures
     `BLOCKED` with `lastError` (never retrying forever). Delete `OfflineSessionSyncModule.kt` when
     `PendingActionProcessor` absorbs the `RunningComponent` binding.
  5. On a transient error (`NetworkError`, HTTP 408/429/5xx, IO/timeout): increment `attempts` and
     store `lastError`, keep `state = PENDING`, stop the current pass, and wait with exponential
     backoff (5 s doubling, capped at 5 min); cancel the wait immediately when `networkAvailable`
     goes false.
  6. On a permanent client error (HTTP 400/401/403/404/405/422, `NotFoundError`, `Unauthorized`):
     set `state = BLOCKED` and store `lastError`. Surface a Retry Sync row in `BookActionSheet`
     calling `resetBlocked()` + `requestDrain()`.
  7. Success emits on `ProgressChangeNotifier` and calls `apiHttpCache.evictProgressPaths()`
     (locked `cache.urls()` `MutableIterator.remove()` on `Dispatchers.IO`, preserving items/series
     ETags) plus `conditionalCache.invalidateAll()`.

**Account reset** (`AccountDataResetter` interface + `@Singleton AccountDataResetterImpl`, injected
as `Provider<AccountDataResetter>` into `LissenMediaProvider` to break the Hilt cycle):

- Owns a singleton `CoroutineScope(SupervisorJob() + Dispatchers.IO)` and `resetMutex`, exposing
  `fun resetAsync(): Job` and `suspend fun reset()` (so `ConnectionSettingsViewModel.logout()`
  never loses its reset when `viewModelScope` is cancelled; `DisconnectServerComposable` also calls
  `viewModel.logout()` **before** `navController.showLogin()`). `onPostLogin()` awaits any in-flight
  logout reset via `reset()`.
- Runs outside `dbMutex` first: increments `outboxGate.sessionGeneration`, cancels
  `playbackSynchronizationService.cancelSynchronization()` (preventing in-flight sync from
  resurrecting old-account rows), cancels/joins `PendingActionProcessor.cancelDrain()`, cancels/joins
  `catalogSyncService.get().cancel()`, and calls `downloadCoordinator.stopAllAndJoin(suppressPersist = true)`.
- Then under `dbMutex` in one Room `withTransaction`: clears `pending_actions`, `download_queue`,
  `catalog_books`, `catalog_book_series`, `catalog_series`, `catalog_state`, `media_progress`, and
  pending (`PENDING_CREATE`/`PENDING_DELETE`) `cached_bookmark` rows.
- Clears `downloadCoordinator.clear()`, `ProgressChangeNotifier` state,
  `conditionalCache.invalidateAll()`, `apiHttpCache.evictAll()`, deletes `.part` files, and calls
  `context.stopService(...)`. Leaves already downloaded audio files in place.

**Absorbing the bookmark queue:**

- `CachedBookmarkProvider.createBookmark`:
  - keep writing the optimistic `cached_bookmark` row with `syncState = PENDING_CREATE` (UI shows it
    immediately);
  - call `pendingActionRepository.enqueueBookmarkCreate(localDraft)` instead of launching its own
    network call;
  - return the draft.
- `CachedBookmarkProvider.dropBookmark`: keep writing `PENDING_DELETE`, enqueue
  `BOOKMARK_DELETE`, remove the internal `scope.launch` network calls.
- `CachedBookmarkProvider.fetchBookmarks(libraryItemId)`: remove the `PENDING_CREATE` /
  `PENDING_DELETE` upload blocks (the processor owns uploading). It still fetches remote bookmarks,
  reconciles synced rows, preserves pending rows (existing logic), and falls back to
  `provideBookmarks(libraryItemId)` on failure. The outbox processor updates `cached_bookmark` on
  success (same local writes the old inline code did).
- Existing `CachedBookmarkProviderTest` expectations are updated where they asserted inline
  network calls; new `PendingActionProcessorTest` covers the upload.

**Absorbing the offline-session queue:**

- `OfflineSessionRepository` becomes backed by `pending_actions` type `OFFLINE_SESSION`:
  - `record(...)` loads the existing `offline_session:<sessionId>` row, calls
    `accumulateOfflineSession`, upserts the row with updated payload/updatedAt.
  - `fetch()` returns decoded `OfflineSession` payloads for type `OFFLINE_SESSION`.
  - `drop(ids)` deletes `offline_session:<id>` rows; `dropAll()` deletes the type.
- `offline_playback_session` table and `OfflineSessionDao`/`OfflineSessionEntity` are removed in
  migration 26→27 after copying rows into `pending_actions`.
- `OfflineSessionSyncService` is reduced to the upload logic invoked by `PendingActionProcessor`
  (or is folded into `PendingActionProcessor`); its `RunningComponent` trigger and
  `retryUntilSettled` loop are replaced by the outbox trigger/backoff. The batch size (20), request
  shape (`/api/session/local-all`), and partial-response handling stay identical.
- `PlaybackSynchronizationService` keeps recording offline sessions through
  `LissenMediaProvider.syncProgress` → `localCacheRepository.recordOfflineSession`; the call now
  enqueues an outbox row.

### 9.4 Local optimistic application

`ContentActionsViewModel.applyProgressMark(bookIds, isFinished)` (called by all mark actions):

1. If `mediaRepository.playingBook.value?.id` is one of the book ids, call
   `playbackSynchronizationService.resetForManualMark(bookId)` **before** writing Room (suspending
   sync and clearing `syncState.localSession` so a mid-book offline session cannot later upload and
   revert the mark).
2. In **one** Room `withTransaction`: upsert `media_progress` rows for all book ids
   (`currentTime = 0.0`, `isFinished = isFinished`, `lastUpdate = now`), upsert `PROGRESS_UPDATE`
   outbox rows (omitting `currentTime` when `isFinished = true` per §1), and delete pending
   `OFFLINE_SESSION` rows for `bookIds`; then call `requestDrain()` once outside the lock.
3. If the currently playing book is marked, call `mediaRepository.restartFromBeginning(isFinished)`:
   stop any active ambient tail, clear PR #45 `ChaptersTimerOption`/`timerTargetChapterId` state,
   pause, seek to chapter 0 / position 0, fall back `_currentChapterDuration` to
   `book.files.firstOrNull()?.duration ?: 0.0` (for the 291/1,943 zero-chapter books), update
   `_playingBook` progress to `MediaProgress(0.0, isFinished, now)`, and clear `_finishedBook`.
4. Emit `ProgressChangeNotifier.notify(bookIds)` so `LibraryViewModel`, `SeriesViewModel` and any
   `ContinueListening` collectors refresh.
5. `ProgressChangeNotifier` is a singleton `MutableSharedFlow<Set<String>>(extraBufferCapacity = 64,
   onBufferOverflow = BufferOverflow.DROP_OLDEST)`; collectors reload progress from
   `media_progress`/repository and never touch the network synchronously.

Download actions are applied through `DownloadQueueRepository` / `ContentCachingService` (§10).

## 10. Feature 4 — Download queue, pause/resume/delete, retries and notification

### 10.1 Collapsed 3-component download architecture & persisted queue

To eliminate overlapping state holders and divergent UI read paths, downloads collapse into **three**
components (replacing `DownloadQueueController`, `DownloadQueueRunner`, `CachingSessionRegistry`,
`ContentCachingProgress`, `DownloadStatusStore`, `CachingModelView._bookCachingProgress`, and dead
`ContentCachingExecutor.kt`):

1. **`DownloadQueueRepository`** — Room persistence (`download_queue`).
2. **`@Singleton DownloadCoordinator`** — single in-memory authority exposing
   `StateFlow<Map<String, CacheState>>` (seeded from Room on start, cleared on account reset),
   single-flight `runnerMutex`, active OkHttp `Call` cancellation map, `suppressPersist` flag,
   `stopAllAndJoin(suppressPersist)`, `clearAllAndDropCache()`, and distinct `pause(itemId)` /
   `pauseSeries(seriesId)` / `pauseAll()` (plus resume/stop/remove/retry).
3. **`ContentCachingService` + `ContentCachingManager` + non-exported `DownloadActionReceiver`** —
   streaming, `.part` Range resume, retry policy, and Android 15/16-safe notification actions.

- `domain/DownloadQueueState`: `QUEUED`, `ACTIVE`, `PAUSED`, `ERROR`. A completed item is removed
  from `download_queue` (no `COMPLETED` state), so the table holds unfinished work only.
- `content/cache/persistent/entity/DownloadQueueEntity.kt`: fields as in §6.3 (including
  `sequential`) plus `toTask(): ContentCachingTask` (maps `optionId` with existing
  `String.makeDownloadOption()` / `DownloadOption.makeId()` and restores `sequential`).
- `content/cache/persistent/dao/DownloadQueueDao.kt`: `fetchAllOrdered()`, `fetchById(itemId)`,
  `fetchBySeries(seriesId)`, `upsert(entity)`, `delete(itemId)`, `deleteBySeries(seriesId)`,
  `updateState(...)`, `updateProgress(itemId, bytesDone, bytesTotal, updatedAt)`, `deleteAll()`.
- `content/cache/persistent/api/DownloadQueueRepository.kt`:
  - `enqueueBook(bookId, title, option = AllItemsDownloadOption, currentPosition = 0.0, libraryId,
    libraryType, seriesId = null, seriesTitle = null, sequential = false)` — upsert `QUEUED`,
    truncate an existing ERROR/PAUSED row's attempts.
  - `enqueueSeries(seriesId, seriesTitle, libraryId, libraryType, books: List<Pair<String, String>>,
    unfinishedIds: Set<String>)` — one row per book, all `QUEUED`, `sequential = true`, `seriesId`
    set.
  - `pause(itemId)`, `pauseSeries(seriesId)`, `pauseAll()`, `resume(itemId)`,
    `resumeSeries(seriesId)`, `resumeAll()`, `stop(itemId)`, `stopSeries(seriesId)` (cancel + delete
    `.part` + delete row), `remove(itemId)` / `removeSeries(seriesId)` (stop + `dropCache`),
    `retry(itemId)` (state QUEUED, attempts 0), `complete(itemId)` (delete row).
  - `recoverOnStart()` (`RunningComponent`): `ACTIVE` → `QUEUED`; when network is available and any
    `QUEUED` rows exist, start `ContentCachingService`; `PAUSED` rows stay paused and are shown in
    the sheets with Resume.
  - `bookIdsOfSeries(seriesId)` etc.
- `ContentCachingService`, `CachingModelView`, `CachedItemsSettingsScreen`, `ContentAutoCachingService`
  and `ContentCachingManager.dropCache`/`dropAllCache` all enqueue or remove through
  `DownloadQueueRepository` so every download entry point (single book, chapter selection, remaining,
  entire series, auto-cache) is persisted and pause/resume/delete-capable, and a removed download can
  never keep running or be re-queued.

### 10.2 `CachingSessionRegistry` state and control

Add to the registry:

- `paused: MutableSet<String>` (book ids);
- explicit `state` per item: `QUEUED`, `ACTIVE`, `PAUSED`, `ERROR` plus `CacheState`;
- methods: `requestPause(itemId)`, `requestPauseSeries(seriesId)`, `requestResume(itemId)`,
  `requestResumeSeries(seriesId)`, `requestStop(itemId)`, `requestStopSeries(seriesId)`,
  `isPaused(itemId)`, `snapshot(): List<DownloadQueueSnapshot>`;
- two distinct predicates:
  - `isTransferring()` = an item is pending or `CacheStatus.Caching` (drives the notification's
    speed/ETA and the test matrix's "paused items are not transferring");
  - `hasLiveWork()` = any row is `ACTIVE`, `QUEUED` or `PAUSED` (drives whether the service stays in
    the foreground / posts a notification). `ContentCachingService` must use `hasLiveWork()` for
    `finish()`/notification decisions instead of the current `inProgress()` check, otherwise pausing
    the last active job settles and calls `finish()`, removing the paused notification;
- persistence callbacks: on state transitions the service writes state, bytes and attempts into
  `download_queue`; periodic byte checkpoints are written at most once per second (see §10.3).
  Inject `DownloadQueueRepository` into `ContentCachingService` and/or a `DownloadQueueRecorder`.

`CachingSessionRegistry` stays the in-memory source of truth for the running service; the DB row is
the durable mirror for pause/resume across process death.

Thread-safety: guard **every** registry entry point (`register`, `settle`, `updateStatus`,
`inProgress`, `hasLiveWork`, `hasErrors`, `notificationItems`, `snapshot`, `cancel*`, `drainAll`,
pause/resume) behind one lock; `job.invokeOnCompletion` runs on an arbitrary thread today. Do not
hold the lock across `joinAll()` in `cancelAll()` (take the job list under the lock, release, then
join).

### 10.3 Streaming, bytes, Range resume and retries in `ContentCachingManager`

**Partial files:**
- The partial file for a book file is deterministic: `File(dest.parentFile, dest.name + ".part")`
  where `dest = properties.provideMediaCachePatch(bookId, file.id)`.
- `cacheTempFile` / random `.tmp` naming is replaced by the `.part` file for downloads. The
  existing stale-`.tmp` cleanup is kept for previously written temp files; `.part` files are cleaned
  only on stop/delete/remove or after completion (renamed to `dest`).

**Resume:**
- If `.part` exists and `length() > 0`:
  - send `Range: bytes=<offset>-` on the GET request;
  - `206 Partial Content` → validate `Content-Range` starts with `bytes <offset>-` and append;
  - `200 OK` (server ignored Range) → truncate `.part` and write from 0;
  - `416 Requested Range Not Satisfiable` → delete `.part`, retry once from 0;
  - `Content-Length`/size changes: any mismatch with a known `BookFile.size` for a completed file
    causes the file to be deleted and re-downloaded from 0.
- On completion, `part.renameTo(dest)`; if rename fails → error.
- Existing files already at `dest` are still skipped (`skippedFileSize` included in totals), so
  pausing/resuming after a completed file loses nothing.

**Bytes and progress:**
- `totalFileSize = files.sumOf { it.size ?: 0L }` and `allSizesKnown = files.all { (it.size ?: 0L) > 0L }`.
  If `allSizesKnown` is false, fall back to `completedFiles / files.size` as the fraction, set
  `bytesTotal = 0` (notification indeterminate), and leave speed/ETA null — never divide by an
  undercounted total.
- While copying, accumulate `bytesDone` across all requested files (`skippedFileSize +
downloadedBytes`) and emit `CacheState(CacheStatus.Caching, progress = clamped(bytesDone, totalFileSize),
bytesDone = bytesDone, bytesTotal = totalFileSize, bytesPerSecond = meter.bytesPerSecond,
etaSeconds = meter.etaSeconds(remainingBytes))`.
- `InputStreamExtension.copyTo` is only used by `ContentCachingManager`; use a 64 KB buffer and
  call the speed meter at most every 100 ms (or at emit time), not on every buffer.
- Emit progress states at most every 500 ms (plus the first and final states) to avoid notification
  spam and recomposition storms; the throttle runs on the IO thread before any
  `withContext(Dispatchers.Main)` emission.

**Speed meter:** pure class `content/cache/persistent/DownloadSpeedMeter.kt`:
- `fun onBytes(timestampMillis: Long, totalBytesDone: Long)`;
- keeps a bounded sliding window of samples (default 3000 ms; the deque is trimmed on every sample
  so it cannot grow without bound);
- `fun bytesPerSecond(): Long` = `(lastBytes - firstBytes) * 1000 / (lastTimestamp - firstTimestamp)`,
  0 when fewer than 2 samples or when elapsed millis `<= 0` (zero-elapsed guard: never divide by 0);
- `fun etaSeconds(remainingBytes: Long): Long?` = `(remainingBytes / bytesPerSecond)` when
  `bytesPerSecond > 0`, else null.
- Injectable clock (`() -> Long`) for unit tests.

**Retry and graceful failure:**
- The download client is derived from `provideDownloadClient()` with
  `.newBuilder().cache(null).readTimeout(30, TimeUnit.SECONDS).connectTimeout(20, TimeUnit.SECONDS).build()`:
  `.cache(null)` keeps streamed audio out of the metadata HTTP cache (`provideDownloadClient()` currently
  returns the exact same `client.httpClient` instance as the API client, see
  `AudioBookShelfApiService.kt:166` and `AudiobookshelfChannel.kt:57`), and the 30 s read timeout is
  the stall/lag detector instead of the 120 s default.
- A `DownloadRetryPolicy` (pure class) defines:
  - 3 automatic retries after the first attempt (4 attempts per file);
  - delays: 2000 ms, 5000 ms, 15000 ms (cancellable; pause/stop cancels immediately);
  - transient: `IOException`, `SocketTimeoutException`, `UnknownHostException`, `ConnectException`,
    HTTP 408, 429, 5xx;
  - permanent: HTTP 400, 401, 403, 404 and other 4xx (except 408/429).
- On HTTP 401/403, call a small public refresh hook on `AudioBookShelfApiService` (reusing its
  private `refreshToken`) once before classifying the error as permanent, so an expired access token
  does not stop the queue until another API call refreshes it.
- Before starting a book, check free space via injected pure-Kotlin `@Singleton StorageSpaceProvider`
  (production impl calls `properties.provideActiveStorage().apply { mkdirs() }` then
  `StatFs(root.absolutePath).availableBytes`; stubbed in JVM unit tests so tests never hit unmocked
  `android.os.StatFs`). Required free space = `pendingFiles.sumOf { (it.size - partialFile(it).length()).coerceAtLeast(0L) } + 100 MB`
  so resuming a large book like `Wind and Truth` (5.75 GB) with 3 GB already in `.part` never falsely
  fails. If insufficient, fail permanently with `"Not enough free space"` (no retries) and keep
  already downloaded files.
- Validate `Content-Range` on `206 Partial Content` against `bytes <offset>-<end>/<expectedTotal>`
  (if mismatched, discard `.part` and restart from 0 like `416`); optionally pass stored `ETag` via
  `If-Range`. Expose `AudioBookshelfRepository.refreshAccessToken()` for single 401 refresh.
- On a transient failure: close the stream/response, keep `.part`, wait the backoff delay (emitting
  `CacheState(CacheStatus.Caching, ..., message = ...)` or keeping last progress so the sheet shows
  "Retrying…"), and retry the same file with Range resume. The service stays foreground. A `fetchBook`
  metadata failure (`ContentCachingService.kt:142-147`) uses the same retry policy before emitting
  Error.
- After attempts are exhausted: emit `CacheState(CacheStatus.Error, message = "<reason>")`, persist
  `state = ERROR`, `attempts`, `lastError`, continue with the next queued book (a series download
  does not stop because one book failed), and show the error in the notification if nothing else is
  active.
- A manual Retry resets attempts and requeues the item. Network returning does not auto-reset a
  permanent error, but does auto-resume `QUEUED` rows.
- **Pause and stop are checked before every unit of work**, and the active network call is cancellable:
  - before calling `fetchBook` and before every `client.newCall(request).execute()`, check the registry
    pause/stop flags so queued books of a paused 77-book series do not fetch metadata or create
    `.part` files;
  - retain the current OkHttp `Call` and call `call.cancel()` when pause/stop is requested (the
    blocking `execute()`/read otherwise waits up to 20 s connect / 30 s read);
  - in the chunk callback (`InputStream.copyTo` extension in `common/InputStreamExtension.kt`, a
    suspend function called per buffer), abort with a private `DownloadPausedException` or rethrow
    `CancellationException`;
  - `ContentCachingManager` handles `CancellationException` and `DownloadPausedException` **before**
    the generic `catch (ex: Exception)` at `ContentCachingManager.kt:307` (which today maps anything
    to `Error`), keeps `.part` on pause, and treats a `Paused` result as its own branch in
    `cacheMediaItem` (`ContentCachingManager.kt:103-135`) instead of the rollback/Error branch;
  - check the registry state again before `tempDest.renameTo(dest)` (do not publish a file for a
    stopped/deleted item);
  - stop/delete cancels **and joins** the job before deleting `.part` or the queue row (preventing
    an orphan completed file or a late `Error` overwriting the stopped state);
  - for "remove download" additionally call `ContentCachingManager.dropCache(itemId)` after the job
    has stopped.

### 10.4 Service, actions and Android 15/16 foreground lifecycle

- `CACHE_ITEM_ACTION` drains DB-queued items directly via `DownloadCoordinator` (remove the old
  `CACHING_TASK_EXTRA` payload dependency). Startup/foreground recovery runs from
  `DownloadQueueRecoveryComponent` observing `ProcessLifecycleOwner` `ON_START` + `networkAvailable`
  + `authenticated` (not solely `LissenApplication.onCreate()`, which may launch in background).
- **Android 15/16 `dataSync` 6-hour FGS quota safety:** Detach and stop the foreground service
  (`stopForeground(STOP_FOREGROUND_DETACH)` + non-ongoing Paused/Error notification + `stopSelf()`)
  whenever `!downloadCoordinator.isTransferring()` (never hold a `dataSync` FGS alive while idle in
  `PAUSED`).
- **`onTimeout(startId, fgsType)`:** Immediately call `stopForeground(STOP_FOREGROUND_DETACH)` +
  `stopSelf()` and delegate persisting unfinished rows as `PAUSED` to `DownloadCoordinator`'s
  singleton scope (`NonCancellable`), avoiding both `lifecycleScope` cancellation and ANR.
- **Notification actions (`DownloadActionReceiver`):** Route Pause/Delete (and fallback actions)
  through a non-exported `DownloadActionReceiver : BroadcastReceiver` (`goAsync()`,
  `PendingIntent.getBroadcast`), invoking `ContentCachingService.requestStart()` only on Resume/Retry
  so Pause/Delete never throw `ForegroundServiceDidNotStartInTimeException` or
  `ForegroundServiceStartNotAllowedException` on a detached/quota-exhausted service.
- `onDestroy` skips persisting when `stoppingReason` is `TIMEOUT`, `IDLE`, or `ACCOUNT_RESET`
  (`suppressPersist = true`). A denied foreground start keeps rows `QUEUED`/`PAUSED` without
  cancelling already running items or emitting `Error`.
- When all tasks are completed/cancelled: `stopForeground(STOP_FOREGROUND_REMOVE)`,
  `notificationService.cancel()`, `stopSelf()` (existing `finish`).
- If foreground start is denied (`ForegroundServiceStartNotAllowedException`, existing
  `requestStart` check): the queue rows remain `QUEUED`/`PAUSED` and are resumed the next time the
  app is opened or a notification action succeeds.

### 10.5 Notification content

New pure formatter `content/cache/persistent/DownloadNotificationContent.kt`:

```kotlin
data class DownloadNotificationContent(
  val title: String,
  val text: String,
  val progressPercent: Int?,
  val indeterminate: Boolean,
  val action: DownloadNotificationAction, // PAUSE | RESUME | RETRY | NONE
)
```

Rules:
- Active queue: title = current book title when one active item, or
  `R.string.notification_content_caching_title_item` = "Downloading %1$s"; when a series queue has
  more queued items, append `" · %1$d of %2$d"` (e.g. "Black Ops · 2 of 8").
- Text = `"<percent>% · <speed> · <eta> left"` with:
  - speed formatted by a pure helper returning the unit in the string (`B/s`, `KB/s`, `MB/s`,
    `GB/s`; the template must not append another `/s`, e.g. `"42% · 3.2 MB/s · 12 min 05 s left"`);
  - ETA formatted by a pure helper (`"< 1 min"`, `"12 min 05 s"`, `"1 h 05 min"`);
  - omitted parts when unknown (e.g. first 500 ms, or unknown file sizes → only percent or
    indeterminate).
- Progress bar: determinate 0..100 from aggregate `bytesDone / bytesTotal` of active items; if
  totals are unknown, indeterminate.
- Paused: title unchanged, text `"Paused · <percent>%"` (`R.string.notification_download_paused`),
  action = RESUME.
- Error: title `R.string.notification_content_caching_error_title` ("Caching failed") or
  "Download failed", text = error message, action = RETRY; Delete always shown.
- Actions:
  - Active/Paused: Pause or Resume + Delete.
  - Error: Retry + Delete.
- `ContentCachingNotificationService.updateCachingNotification` builds the Notification with these
  strings, `setOngoing(...)` (true while active; false when only paused/error), `setOnlyAlertOnce(true)`,
  `setProgress(100, percent, indeterminate)`, `addAction(...)` for each action, and keeps the
  channel id `"caching_channel"`. The channel is created once (cached id), not on every build, and
  progress notifications are throttled to at most 1 Hz while state changes (status/action) notify
  immediately.

### 10.6 In-app download UI

- `DownloadsComposable` (player sheet) and `CachedItemsSettingsScreen` (Downloads screen):
  - show `CacheStatus.Paused` ("Paused"), `CacheStatus.Error` with the message, speed/ETA text when
    active;
  - provide Pause/Resume/Delete/Retry controls for the current book/series and per cached item;
  - "Stop downloads" action calls `stop`; "Entire series" still available
    (`downloadOptionEntireSeries`, `testTag("downloadOptionEntireSeries")` unchanged).
- `CachingModelView`:
  - `cacheSeries(mediaItem: DetailedItem)` keeps working (delegates to series overload);
  - new `cacheSeries(seriesId, seriesTitle, libraryId, libraryType)` and
    `cacheBook(bookId, title, libraryId, libraryType)` that only need ids/titles;
  - new `pause(itemId)`, `resume(itemId)`, `stop(itemId)`, `remove(itemId)`,
    `pauseSeries(seriesId)`, `resumeSeries(seriesId)`, `stopSeries(seriesId)`,
    `removeSeries(seriesId)`, `retry(itemId)`;
  - `getProgress(bookId)` seeded from the queue DB when the process restarts so paused/downloading
    states survive.
- `CachingModelView` observes `DownloadCoordinator.statuses` (`StateFlow<Map<String, CacheState>>`,
  seeded from `download_queue` on start and cleared by `AccountDataResetter` via the singleton
  `DownloadCoordinator.clear()` — never injecting `@HiltViewModel CachingModelView` into a
  `@Singleton`). Preserve `"Download book"`, `"Entire book"`, and `testTag("downloadOptionEntireSeries")`
  selectors in `DownloadsComposable` for R8 `PlayerTabsFlowE2ETest`.

## 11. Feature 5 — Client-side caching and offline mode

### 11.1 Part A — Disk-backed conditional HTTP cache

- Collapse HTTP cache code into **2 cohesive files**: `ApiHttpCache.kt` (OkHttp 64 MB `Cache` under
  `File(context.cacheDir, "http_cache")`, `RefreshScope`, and locked `evictProgressPaths()` /
  `evictAll()`) and `ApiCacheInterceptors.kt` (`ApiCachePolicy`, `ResponseCacheInterceptor`,
  `OfflineFallbackInterceptor`, `RefreshInterceptor`). Inject `NetworkService` into
  `AudioBookShelfApiService` (updating all 4 test constructors).
- **The download client must not use this cache.** `provideDownloadClient()` currently returns the
  same `client.httpClient` instance as the API client (`AudioBookShelfApiService.kt:166`,
  `AudiobookshelfChannel.kt:57`); derive the download client with
  `client.httpClient.newBuilder().cache(null).build()` (§10.3) so streamed audio never evicts
  metadata and never gets cached as HTTP response.
- Because the live ABS server returns `ETag` but **no `Cache-Control`**, add a **network
  interceptor** (`ResponseCacheInterceptor`) that, for requests tagged `Cacheable` with a
  successful GET response lacking `Cache-Control`, rewrites the response headers with
  `Cache-Control: private, max-age=<seconds>`:
  - 3600 s for metadata endpoints (libraries, library detail, library items pages, book detail
    `GET /api/items/{id}`, series-filtered items, authors, stats, narrators, playlists);
  - 60 s for `/personalized`, `/api/me` and `/api/me/progress/{itemId}`;
  - search endpoints remain uncached (they are not tagged `Cacheable`: `AudiobookshelfApiClient.kt:148-160`).
  - The interceptor must be added via `addNetworkInterceptor` because OkHttp's `CacheInterceptor`
    sits between application and network interceptors: only network-interceptor header changes are
    written into the cache.
- `Cacheable` stays a marker; the TTL policy is a function of `encodedPath` (`url.toHttpUrlOrNull()?.encodedPath`)
  in `ApiCachePolicy` using subpath-safe matching (supports reverse-proxied hosts like `/abs/api/me`):
  `path.endsWith("/personalized") || path.endsWith("/api/me") || path.contains("/api/me/progress/")`
  → 60 s, otherwise 3600 s. Bypass `ConditionalCache.put` on the disk-cached client so 3.1 MB item
  graphs are not duplicated into the unused in-memory `LruCache(32)`. Only GET responses are cached.
- **Do not add `ConditionalCacheInterceptor` to the disk-cached client.** In OkHttp 5.5.1
  `CacheStrategy$Factory.computeCandidate()` returns `CacheStrategy(request, null)` whenever the
  request already carries `If-Modified-Since`/`If-None-Match` (`hasConditions`), so the in-memory
  `ConditionalCacheInterceptor`'s `If-None-Match` prevents fresh disk entries from being served
  in-process, and with `only-if-cached` it yields `CacheStrategy(null, null)` → the 504
  `"Unsatisfiable Request (only-if-cached)"` response. Let OkHttp's `CacheInterceptor` own
  `If-None-Match`/304 (it returns the cached 200 body to Retrofit on 304). The existing
  `ConditionalCache`/`SafeApiCall` 304 branch can remain for unit tests or be simplified; it is
  not in the production interceptor chain.
- `OfflineFallbackInterceptor` (application interceptor, added to the same client): for `Cacheable`
  GET requests:
  - if `NetworkService` says no network → rewrite request with
    `Cache-Control: only-if-cached, max-stale=31536000` so OkHttp returns any stored response
    immediately;
  - else call `chain.proceed(request)`; on `IOException`, retry once with
    `Cache-Control: only-if-cached, max-stale=31536000` **only when `!hostProvider.hasAlternateHost()`**
    (so a dead LAN internal URL still fails with `NetworkError` and triggers
    `hostProvider.invalidateInternalHost()` failover to the external URL).
  - An `only-if-cached` miss is an HTTP **504 `Response`**, not an `IOException`
    (`CacheInterceptor` builds `504 Unsatisfiable Request (only-if-cached)`).
    `SafeApiCall.errorForCode` currently maps it to `InternalError`, and the catalogue/local
    fallbacks are expected to react to `NetworkError`. The interceptor therefore detects a 504 from
    the cache-only retry and throws the original `IOException` (so `SafeApiCall` maps it to
    `NetworkError`); if the initial offline request gets 504, throw a fresh `IOException("offline
    cache miss")`. `HttpCacheIntegrationTest` asserts a missing entry becomes `NetworkError`.
  - This makes offline fallback automatic for every `Cacheable` GET already stored on disk, instead
    of waiting for the 20 s connect timeout.
- **Freshness and invalidation:**
  - `fetchBookFromServer` (`LissenMediaProvider.kt:400-409`, called by
    `PlaybackSynchronizationService.refreshPausedProgress`) and explicit pull-to-refresh must not be
    served from a 1-hour disk entry, but must still use ETags. Introduce a `RefreshScope` singleton
    (`suspend fun <T> revalidating(block: suspend () -> T): T`, atomic counter); while active, an
    application interceptor adds `Cache-Control: max-age=0` to `Cacheable` GET requests. In OkHttp
    5.5.1 this forces cache revalidation with the stored `ETag` (`CacheStrategy.Factory` returns a
    conditional request and returns the cached body on 304) without deleting the cache entry.
    `LissenMediaProvider.fetchBookFromServer` and `LibraryScreen.refreshContent` run inside
    `RefreshScope.revalidating`.
  - On logout (`ConnectionSettingsViewModel.logout()`) and after login (`LissenMediaProvider.onPostLogin`)
    run the `AccountDataResetter` (§9.3): `httpCache.evictAll()` and `conditionalCache.invalidateAll()`.
  - After any outbox action succeeds (progress marks): OkHttp 5.5.1 `Cache` has no public
    `remove(String)` (`remove$okhttp` is internal), so `ApiHttpCache.evictProgressPaths()` runs
    under a lock on `Dispatchers.IO` inside `runCatching` and removes matching entries via
    `cache.urls()` **`MutableIterator.remove()`** (verified via `javap` on `okhttp3.Cache$urls$1`),
    matching subpath-safe `encodedPath` (`endsWith("/api/me") || contains("/api/me/progress/") ||
    endsWith("/personalized")`), plus `conditionalCache.invalidateAll()`. This preserves the 3.1 MB
    items and 668 KB series ETags instead of calling `evictAll()`.
  - The cache directory is in `cacheDir` (excluded from backups by the OS; not in `filesDir`), so no
    HTTP metadata leaks to backups. (The Room catalogue tables themselves live in
    `databases/lissen_local_cache_storage`; see §11.3 and the backup rules note.)

### 11.2 Part B — Persistent cover cache

- `ShortTermCacheStorageProperties.baseFolder()` uses `context.cacheDir` (app-private) instead of
  `externalCacheDir`; keeps `short_term_cache/cover_cache` and
  `short_term_cache/series_cover_cache`.
- Add a size cap of 200 MB per folder. Pruning is **not** run on every cover write: a shared
  `Mutex` and a debounce (e.g., skip pruning until at least 4 MB were written or 60 s elapsed, and
  prune to 90% of the cap) avoid scanning a 200 MB folder on each of the 77 cover fetches of a
  long series. `lastModified()` is last-write time, so the policy is FIFO by write time unless a
  touch-on-hit is added; document this explicitly (a `shortcut:` comment naming the ceiling and
  the upgrade path to real LRU). Pure helper `content/cache/temporary/CoverCachePruner.kt` with
  injectable `File.lastModified()`/`delete()` and clock for unit tests. Do not delete a file
  between returning it from the fetcher and Coil reading it (prune only files older than the
  current write batch).
- `GroupCoverProviderTest` uses a strict `mockk<ShortTermCacheStorageProperties>()`; inject the
  pruner as a separate collaborator (or stub it) so existing tests stay green.
- Keep the existing "Clear thumbnail cache" settings action (`CachedCoverProvider.clearCache()` +
  `GroupCoverProvider.clearCache()`), which now clears the persistent cache too.
- Optional bandwidth improvement: `CachedCoverProvider.provideCover` currently calls
  `channel.fetchBookCover(itemId)` with no width, which resolves to `getItemCover(itemId)` =
  `?raw=1` (`AudiobookshelfApiClient.kt:221-225`) and decodes the full bitmap in `withBlur`
  (`ImageBlur.kt:41-49`); for list/series rows pass a thumbnail width (e.g. 128–256) keyed under `"${itemId}_w$width"`
  (never overwriting the full-resolution player cover key `itemId.toFileKey()`), or skip width
  caching to keep one cache key.
- Update `ShortTermCacheStoragePropertiesTest` (it currently mocks `externalCacheDir`); add pruning
  tests.

### 11.3 Part C — Full Room catalogue mirror

**Tables:** `catalog_books`, `catalog_series`, `catalog_state` (§6.3).

**Verified live field names (ABS 2.37.1, 2026-12-24, read-only GETs):**
- Minified `GET /api/libraries/{id}/items` item keys: `id, ino, oldLibraryItemId, libraryId,
folderId, path, relPath, isFile, mtimeMs, ctimeMs, birthtimeMs, addedAt, updatedAt, isMissing,
isInvalid, mediaType, media, numFiles, size`; `media.duration` is present; `media.metadata` has
`title, titleIgnorePrefix, subtitle, authorName, authorNameLF, narratorName, seriesName, genres,
publishedYear, publishedDate, publisher, description, isbn, asin, language, explicit, abridged`.
- Collapsed entries (`collapseseries=1&limit=0`, 328 results = 265 series + 63 standalone) also
  carry `media.metadata.description` (the item's media metadata) and
  `collapsedSeries = {id, name, nameIgnorePrefix, sequence, numBooks, libraryItemIds}`;
  `LibraryItem` top-level still has `addedAt`, `updatedAt`, `libraryId`.
- Detail `GET /api/items/{id}` has `media.metadata.series: [{id, name, sequence}]`,
  `media.audioFiles[i].metadata.size` (real bytes), `addedAt`, `updatedAt`, `libraryId`; note default `GET /api/items/{id}` omits `media.duration` (only list items and `?expanded=1`
  detail responses include it per ABS 2.37.1 `Book.js:680`).

**Mapping (`content/cache/persistent/api/CatalogRepository.kt` + `CatalogBookEntityConverter.kt`):**

- `CatalogBookEntity` fields from `LibraryItem` JSON:
  - `id = item.id`, `title = metadata.title`, `subtitle`, `author = authorName`,
    `narrator = narratorName`, `publisher`, `year = publishedYear`, `description`,
    `duration = media.duration ?: 0.0`, `libraryId = item.libraryId`,
    `seriesNames = metadata.seriesName`, `seriesJson` = Moshi JSON of parsed labels
    (`BookSeriesDto(title, sequence, id)`), `seriesId` = resolved from the collapsed-series
    membership map (see below), `genresJson` = JSON array of genres, `addedAt = item.addedAt ?:
0L`, `updatedAt = item.updatedAt ?: item.ctimeMs ?: 0L`, `syncedAt = now`.
  - If `metadata.title` is null/blank (model `title: String?`), the item is skipped (matching
    `LibraryPageResponseConverter.toBook` / `LibrarySearchItemsConverter`, which return null) so a
    single malformed item cannot fail the catalog transaction and `CatalogBookEntity.title`'s
    `NOT NULL` constraint always holds.
  - `LibraryItem` model must gain `libraryId: String? = null`, `addedAt: Long? = null`,
    `updatedAt: Long? = null`, `ctimeMs: Long? = null` (currently only `id`, `media`,
    `collapsedSeries`), and `LibraryMetadata` must gain `narratorName: String? = null`,
    `genres: List<String>? = null`, `publishedYear: String? = null`, `publisher: String? = null`,
    `description: String? = null`, and `Media` must gain `duration: Double? = null`. All with
    defaults so existing fixtures/tests compile.
- `CatalogSeriesEntity` fields from collapsed series entries:
  - `id = collapsedSeries.id`, `libraryId = item.libraryId`, `name = collapsedSeries.name`,
    `author = item.media.metadata.authorName`, `bookCount = collapsedSeries.numBooks ?: 0`,
    `coverItemIds = JSON(collapsedSeries.libraryItemIds.orEmpty())`,
    `description = item.media.metadata.description` (present on the item's media metadata).
  - **Book → series association:** build the exact `libraryItemId -> seriesId` map from every
    `collapsedSeries.libraryItemIds` in the collapsed response (the real DB has 1,881 links; the
    app currently only stores one `seriesId` per downloaded book). This avoids name matching and
    comma-in-name parsing errors. The collapsed response must be fetched and written **before**
    the book rows are mapped; standalone books (63) stay with `seriesId = null`.
  - **Standalone books in `By Series`**: the collapsed response includes standalone books as normal
    entries (no `collapsedSeries`); local `grouping == SERIES` must return `catalog_series`
    entries **plus** `catalog_books` with `seriesId IS NULL`, matching the live `collapseseries=1`
    result (328 = 265 + 63).

**Writes:**

1. **Background `CatalogSyncService`** (`@Singleton`, `RunningComponent`, new file
   `content/cache/persistent/CatalogSyncService.kt`):
   - Guard: a single-flight `Mutex` plus a session-generation token; cancel the sync job and
     re-check auth/session before the commit transaction on logout/login/forceCache toggle, so an
     in-flight sync can never re-insert the previous account's catalogue after a reset.
   - Triggers: after the first library frame (or a short idle delay) when
     `authenticated && networkAvailable && !forceCache`; after login (`onPostLogin`); library
     pull-to-refresh; on network regaining when the catalogue is stale. Not started in
     `forceCache` ("Downloaded only").
   - Skip podcast libraries (`LibraryType.PODCAST` / `mediaType != "book"`), so podcast items
     never enter `catalog_books` and podcast progress is never touched.
   - Staleness window: 6 hours (`CATALOG_STALE_MS = 6 * 60 * 60 * 1000`), tracked per library in
     `catalog_state.lastSyncedAt`; skip if fresh.
   - Requests, on `Dispatchers.IO` (both responses are fetched before writing):
     1. `GET /api/libraries/{id}/items?limit=0&page=0&sort=title&desc=0&minified=1&collapseseries=1`
        → replace `catalog_series` for this library and build the `libraryItemId -> seriesId` map.
     2. `GET /api/libraries/{id}/items?limit=0&page=0&sort=title&desc=0&minified=1&collapseseries=0`
        → replace `catalog_books` for this library, resolving `seriesId` from the map.
     3. `GET /api/me` → upsert `media_progress` only for entries with non-null `libraryItemId`
        and `episodeId == null` (podcast episode progress is keyed by episode id and must not
        overwrite book progress). Only overwrite when remote `lastUpdate >= local lastUpdate`,
        except when a local pending `PROGRESS_UPDATE` exists for that book, in which case the
        remote value is skipped.
   - Replace inside one Room transaction per library: `DELETE FROM catalog_books WHERE libraryId =
?` and `DELETE FROM catalog_series WHERE libraryId = ?`, then chunked bulk inserts (at most 500
     rows per statement). Do **not** use `NOT IN (:ids)` with 1943 ids: SQLite on Android 9–11 has
     a 999 bind-variable limit (the project already uses `SQLITE_VARIABLES_LIMIT = 999` in
     `CachedBookRepository.kt:39,596-602`).
   - Failure of any request leaves the previous catalogue untouched and retries on the next trigger
     (never clears good data). If all three responses are 304-served by OkHttp (which synthesizes a
     200 body), compare a fingerprint (e.g., hash of ids/titles/series links) or skip writing when
     nothing changed.
   - New `MediaChannel`/`LissenMediaProvider` methods: `fetchAllLibraryItems(libraryId)` (limit=0,
     collapseseries=false) and `fetchAllLibrarySeriesCollapsed(libraryId)` (limit=0,
     collapseseries=1). The existing mock ABS server must treat `limit=0` as "all" (real ABS does;
     mock currently slices `items[0:0]` and must be fixed) and must emit the full minified item
     fields listed above.
2. **Opportunistic upserts** on every successful existing call:
   - `fetchLibrary` success → upsert items (for series entries, upsert series; for book entries,
     upsert book);
   - `fetchSeriesItems` success → upsert books with the series id;
   - `fetchBook` success → upsert full metadata (authors, genres, description, duration, series ids,
     type, publisher/year);
   - `searchBooks` success → upsert books;
   - `fetchRecentListenedBooks`/`fetchContinueListening` success → upsert recent books and progress.
   - `CachedBookRepository.cacheBook` (actual download) → also upsert into catalogue.

**Reads / fallbacks:**

- `CatalogRepository`:
  - `fetchLibraryPage(libraryId, grouping, ordering, hideCompleted, page, pageSize):
PagedItems<LibraryEntry>`:
    - `grouping == NONE`: query `catalog_books` ordered by title/author/addedAt/updatedAt
      (matching `LibraryOrderingConfiguration`), applying `hideCompleted` using
      `media_progress.isFinished`; map to `LibraryEntry.BookEntry(Book)` with
      `series` string from `seriesNames`. Use an `id` tiebreaker after the sort column.
    - `grouping == SERIES`: query `catalog_series` for the library (ordered by name/author per
      ordering), plus standalone `catalog_books WHERE seriesId IS NULL` mapped to `BookEntry`, so
      the result matches the live `collapseseries=1` response (328 = 265 + 63).
    - `grouping == AUTHOR`: SQL `GROUP BY` on the first author (`firstOfJoined` semantics) over
      projected columns, map to `LibraryEntry.AuthorEntry(name, name, count)`.
    - `GENRE` / `NARRATOR`: SQL `GROUP BY` over `genresJson` (or a normalized `catalog_book_genres`
      table like `book_genres`) / `narrator`, projecting only the columns needed — do not fetch all
      1943 rows with `description` (599,699 bytes on the real DB) just to count.
    - `PLAYLIST`: not supported from catalogue; returns empty (playlists are downloaded-only, as
      today).
  - `searchBooks(libraryId, query, limit)`: `LIKE` on title/author/seriesNames (same SQL pattern
    as `SearchRequestBuilder`), ordered like the existing search.
  - `fetchSeries(seriesId, seriesName)`: series row + books where `seriesId = ?` sorted by
    sequence in code, plus `media_progress` map.
  - `fetchSeriesInProgress(libraryId)`: used by local continue listening (§8.4); one SQL join, not
    an N+1 loop over 265 series.
  - `fetchMediaProgress(bookIds)`: chunked `IN` queries (≤999 ids) mapping `media_progress`.
- `LissenMediaProvider` fallback paths (only when `!forceCache` and the remote call fails with
  `NetworkError`, or when `networkService.networkAvailable` is false):
  - `fetchLibrary` → `catalogRepository.fetchLibraryPage(...)` when it returns items, else original
    error;
  - `fetchSeriesItems` → `catalogRepository.fetchSeriesBooks(seriesId)` when non-empty;
  - `searchBooks` → `catalogRepository.searchBooks(...)`;
  - `fetchContinueListening` → local derivation (§8.4);
  - `fetchBook`: existing local fallback to downloaded book stays; catalogue-only metadata is
    **not** returned as a playable `DetailedItem` (an un-downloaded book cannot play offline).
- Series screen (§7.4) reads the catalogue first and then refreshes from network, so a catalogued
  series opens instantly even on a slow server; when offline the network call is skipped/fails and
  the catalogue data stays.
- `LibraryScreen` continues to use its existing paging source; offline it gets catalogue pages
  through `LissenMediaProvider.fetchLibrary` fallback. With `forceCache` on, behaviour is unchanged
  (downloaded books only).

**Logout/account:**

- On logout and on login (`onPostLogin`), run the `AccountDataResetter` (§9.3) synchronously:
  cancel/join outbox drain and catalogue sync, stop `ContentCachingService` and delete `.part`
  files, and clear `pending_actions`, `download_queue`, `catalog_books`, `catalog_series`,
  `catalog_state`, `media_progress` and pending `cached_bookmark` rows, plus in-memory status maps,
  `ConditionalCache` and the HTTP cache. Library metadata is not personal, but book visibility can
  be permission-scoped and progress is per account, so clearing avoids showing another account's
  catalogue/progress or resuming its downloads. Downloaded audio files stay on disk (existing
  behavior).
- Backup rules: `android:allowBackup="true"` with `res/xml/backup_rules.xml` and
  `res/xml/data_extraction_rules.xml` currently exclude only `secure_prefs.xml`,
  `smart_sleep_telemetry` and `no_backup`; the Room database `lissen_local_cache_storage`
  (`databases/`) is not excluded. The catalogue (titles/authors/descriptions), `pending_actions`,
  `download_queue` and `media_progress` could therefore be backed up/transferred. Add an exclusion
  for the database files (or move to no-backup storage) in both XML files so the design's "no
  metadata leaks to backups" claim holds, and add an invariant check if appropriate.

### 11.4 Instant series page and refresh interactions

- `SeriesViewModel` state machine:
  1. if `!forceCache`, read `CatalogRepository.fetchSeries(seriesId, seriesName)` → render
     immediately if non-empty;
  2. if `forceCache`: read `LocalCacheRepository.fetchSeriesItems(libraryId, seriesId,
     includeFinished = true)` (downloaded books only) and render;
  3. if `!forceCache` and network available: fetch from server, upsert catalogue, merge remote +
     local progress, render;
  4. on failure keep catalogue/downloaded data (and show an offline/error indicator if no data at
     all).
- After `ProgressChangeNotifier` fires, reload local progress and update rows in place.
- After download state changes, update the row's download badge in place.

## 12. Testing plan

All tests follow repo conventions: JUnit Jupiter 6.1.3 + MockK 1.14.13 + MockWebServer
(`mockwebserver3`) for JVM unit tests, Compose/Hilt instrumentation tests in `app/src/androidTest`,
UiAutomator E2E in `minifiedTest`, and `bash scripts/pr_check.sh` for the 7-stage gate.

### 12.1 JVM unit tests (run with `./gradlew :app:testDebugUnitTest`)

| Area | Test file | Cases |
| --- | --- | --- |
| Series ordering/labels | `common/SeriesOrderingTest.kt` (extend) | leading zeros (`01` == `1`), decimals (`5.6`, `39.5`), ranges (`1-4`), missing sequence last, multi-series lookup (existing cases stay) |
| Series labels | `common/SeriesLabelsTest.kt` (new) | `"Midnight Tales #2"`, no sequence, multiple labels, names containing commas (documented limitation), blank/null |
| Continue listening feed | `channel/audiobookshelf/common/converter/RecentListeningResponseConverterTest.kt` (extend) | `seriesName` mapped; `LabelContinueSeries` object series parsed; different labels map to `CURRENT`/`NEXT`; same series in both shelves deduped, `CURRENT` wins; two in-progress books in one series → one card with latest; standalone books excluded from series row; podcast author fallback unchanged; unknown shelves ignored; missing media filtered |
| Continue listening merge/local | `content/cache/persistent/api/CatalogRepositoryTest.kt` (instrumented) / pure `common/ContinueListeningMergeTest.kt` | ordering (active by update desc, then next), next-unread selection by sequence, cap 10 |
| Library ViewModel | `viewmodel/LibraryViewModelTest.kt` (update) | `fetchContinueListening` updates state; failure keeps previous; updating flag on completion/failure/cancel; no preferred library |
| Media provider fallbacks | `content/LissenMediaProviderTest.kt` (extend) | remote continue listening success, force-cache local path, remote network failure falls back to catalogue when non-empty, error when empty; `fetchMediaProgress`, `updateMediaProgress` wiring |
| Series ViewModel | `viewmodel/SeriesViewModelTest.kt` (new) | catalogue-first then network; merged progress latest wins; sequence sort incl. decimals/ranges; finished/in-progress/not-started states; offline with catalogue; error state; download state merge; refresh on progress notification |
| Player series links | `ui/screens/player/composable/SeriesLinksTest.kt` (new, pure renderer helpers) + instrumentation | series display labels, blank/missing id fallback |
| Outbox repository | `content/outbox/PendingActionRepositoryTest.kt` (new) | progress coalescing per book; bookmark create/delete coalescing with the single `bookmark:create|delete:<item>:<positionSeconds>` id scheme; offline session accumulation via `accumulateOfflineSession`; `deleteIfUnchanged`; `state` BLOCKED reset; clear all |
| Outbox payloads | `content/outbox/PendingActionPayloadSerializationTest.kt` (new) | `ProgressUpdatePayload`, `BookmarkPayload`, `OfflineSessionPayload` round-trip through `common/moshi` (generated adapters, no reflective Kotlin adapter) |
| Outbox processor | `content/outbox/PendingActionProcessorTest.kt` (new) | batch progress upload and delete rows; single fallback on permanent batch error; bookmark handlers update local rows, delete-404 = success, create reconciliation; offline session batching/drop **excluding the active local session**; transient error increments attempts and schedules backoff; permanent error sets BLOCKED and stops auto loop; network reconnect drains; logout/account reset cancels and clears; optimistic local `media_progress` update; playing-book action pauses/seeks/restarts; coalescing while a request is in flight preserves the newer intent |
| Account reset | `content/outbox/AccountDataResetterTest.kt` (new) or `viewmodel/ConnectionSettingsViewModelTest.kt` (extend) | logout/login clears `pending_actions`, `download_queue`, `catalog_books`, `catalog_book_series`, `catalog_series`, `catalog_state`, `media_progress`, pending bookmarks, status maps, ConditionalCache and HTTP cache; stops `ContentCachingService`; awaits in-flight drain; downloaded files remain |
| Offline session repository | `content/cache/persistent/api/OfflineSessionRepositoryTest.kt` (rewrite) | record accumulates by session id, fetch/drop/dropAll against outbox table (DAO mocked) |
| Bookmark provider | `content/cache/temporary/CachedBookmarkProviderTest.kt` (update) | create/drop write pending rows and enqueue outbox, no direct network uploads; fetch reconciles remote while preserving pending rows |
| Speed/ETA | `content/cache/persistent/DownloadSpeedMeterTest.kt` (new) | first sample 0 B/s; window trimming; constant speed; ETA null at 0 speed; unknown remaining |
| Retry policy | `content/cache/persistent/DownloadRetryPolicyTest.kt` (new) | transient vs permanent classification from `OperationError` (incl. HTTP 408/429/5xx vs 400/401/403/404/405/422), backoff 2/5/15 s, 3 retries / 4 attempts cap |
| Download resume | `content/cache/persistent/ContentCachingIntegrationTest.kt` (extend) | `Range` header sent when `.part` exists; 206 appends and completes; 200 truncates and completes; 416 deletes and retries once; transient 500 retried then succeeds; 404 fails without retry; read timeout/stall retried; pause cancels the active call, keeps `.part` and emits Paused (not Error); resume completes; stop/delete cancels + joins + removes `.part`; cancellation/pause are not caught by the generic catch and do not delete `.part`; unknown file sizes fall back to file-count fraction; speed/ETA fields emitted; free-space refusal |
| Download manager | `content/cache/persistent/ContentCachingManagerTest.kt` (extend) | pause flag aborts cleanly; delete removes files/part; progress includes bytesDone/bytesTotal |
| Registry | `content/cache/persistent/CachingSessionRegistryTest.kt` (extend) | pause/resume/stop per item and per series; `isTransferring()` false while paused but `hasLiveWork()` true; snapshot includes states; stale job settle; concurrent access is synchronized |
| CachingModelView | `viewmodel/CachingModelViewTest.kt` (extend) | enqueue persists queue row; pause/resume/stop/remove; cacheSeries by ids fetches books and enqueues unfinished only; status seeded from DB |
| Notification formatting | `content/cache/persistent/DownloadNotificationContentTest.kt` (new) | percent, speed formatting (B/KB/MB/GB), ETA formatting, active/paused/error states, series queue "2 of 8", actions Pause/Resume/Retry/Delete |
| HTTP cache policy | `channel/audiobookshelf/common/api/ApiCachePolicyTest.kt` (new) | metadata path TTL 3600, `/personalized`, `/api/me`, `/api/me/progress/*` TTL 60; no Cache-Control rewrite for non-Cacheable requests; `RefreshScope` forces `max-age=0` |
| HTTP cache integration | `channel/audiobookshelf/common/api/HttpCacheIntegrationTest.kt` (new, MockWebServer) | second GET served from disk cache without network (and without `If-None-Match` added by the old in-memory interceptor); 304 revalidation returns body; offline fallback with `only-if-cached` serves stale; missing entry → `NetworkError` (504 mapped); evictAll forces network; Authorization/account switch after clear does not leak; `fetchBookFromServer` / pull-to-refresh revalidates instead of serving the 3600 s entry |
| Conditional cache | existing `ConditionalCacheTest`, `ConditionalCacheIntegrationTest`, `SafeApiCallTest` | must stay green; `SafeApiCallTest` extended for HTTP status preservation and 504 → NetworkError |
| Cover cache | `content/cache/temporary/CoverCachePrunerTest.kt` (new), `ShortTermCacheStoragePropertiesTest.kt` (update), `GroupCoverProviderTest.kt` (update) | 200 MB cap evicts oldest first; debounce/mutex; prune to ~90%; files under cap untouched; path under cacheDir; strict mock no longer fails |
| Catalogue mapping | `content/cache/persistent/converter/CatalogBookEntityConverterTest.kt` (new) | mapping from list item and detailed item; null title skipped; genres JSON; duration fallback; `seriesId` resolved from `libraryItemIds` map; standalone books retained; podcast rows skipped |
| Catalogue sync | `content/cache/persistent/CatalogSyncServiceTest.kt` (new, mocks) | requests collapsed series first then limit=0 items + `/api/me`; replaces rows with `DELETE WHERE libraryId` + chunked inserts (not `NOT IN` > 999); stale window; failure leaves existing data; concurrent trigger single-flight; logout cancels; podcast library skipped; episodeId progress skipped; pending progress not overwritten by stale remote |
| Series in progress | `content/cache/persistent/api/CatalogRepositoryTest.kt` (instrumented, Room in-memory) | CURRENT/NEXT selection, ordering by lastUpdate, max 10, finished-only series excluded; standalone books in SERIES grouping; chunked progress lookup |

### 12.2 Compose / Hilt instrumentation tests (`app/src/androidTest`)

| Test | Cases |
| --- | --- |
| `ui/screens/series/SeriesScreenTest.kt` (new) | loading placeholder; header title/author/summary; sequence order with decimals/leading zeros/range; finished/in-progress/not-started row states; download badge; tap row navigates to player (fake `AppNavigationService` or nav host); long-press row opens book sheet; long-press header and overflow open series sheet; error fallback + retry; catalogue data shown when network fails |
| `ui/screens/common/BookActionSheetTest.kt` (new) | actions shown/hidden per state (not started/in progress/finished/downloaded/downloading/paused/error); callbacks fired; pending state |
| `ui/screens/common/SeriesActionSheetTest.kt` (new) | series actions shown; confirmation shown for bulk mark completed/new and remove downloads; confirm and cancel callbacks |
| `ui/components/BookCoverCarouselTest.kt` (new) | long-press invokes callback; per-item test tags; click unchanged |
| `ui/screens/library/composables/ContinueListeningComposableTest.kt` (new) | books row + series row headings; series card labels for current/next; empty sections hidden; tap opens player; long-press opens sheets; progress bar only for current |
| `ui/screens/library/LibraryGridScreenTest.kt` (extend) | long-press book row/tile opens book sheet; long-press series entry opens series sheet; long-press recent book opens book sheet |
| `ui/screens/player/composable/MediaDetailComposableTest.kt` (new) | series link calls `showSeries` (MockK verify); missing id falls back to `showLinkedSearch`; no series link for podcast |
| `ui/screens/library/composables/SeriesComposableTest.kt` (extend) | long-press on series header callback |
| `content/cache/persistent/LocalCacheStorageMigrationTest.kt` (extend) | v26 → v27 migration: creates 6 tables/indices (including `catalog_state` and `catalog_book_series`); copies offline sessions and pending bookmarks into `pending_actions`; migrated payloads decode with generated Moshi DTOs (checked separately from `(id, type, state)`); migrated bookmark ids use runtime scheme; drops `offline_playback_session`; downloaded books and `media_progress` preserved; v25 → v27 chain works |
| `ui/screens/visual/SeriesExperienceUxVisualAndroidTest.kt` (new) | Stage 7 visual audit captures `18_`–`25_` across Light/Dark/OLED Black, Portrait/Landscape, and OS `1.3x` font scale (set before `ActivityScenario`) for `SeriesScreen`, 2-row `ContinueListeningComposable`, `BookActionSheet`, `SeriesActionSheet` + confirm dialog, `SeriesLinksComposable`, and redesigned `DownloadsComposable` |
| `minifiedTest/.../SeriesExperienceE2ETest.kt` (new) | R8 minified UiAutomator E2E covering all 5 features (Series link/screen, Continue listening split, long-press outbox mark across force-stop, download start/pause/resume/delete, offline metadata render) registered in `MINIFIED_CORE_CLASSES` |
| `content/cache/persistent/api/CatalogRepositoryPageSourceTest.kt` (new) | Room in-memory: catalogue paging NONE/SERIES/AUTHOR, standalone books in SERIES, hide-completed, search, series fetch, series-in-progress |
| `content/cache/persistent/api/DownloadQueueRepositoryTest.kt` (new) | Room in-memory: enqueue/pause/resume/stop/remove, series grouping, sequential flag persisted, completion deletes row, recovery ACTIVE→QUEUED and PAUSED stays paused |

### 12.2b Existing tests that must be updated (compilation or expectation changes)

These are known breakages of the plan and must be part of the implementation, not discovered at the
end:

- `viewmodel/LibraryViewModelTest.kt:156,161,170,184,203` and
  `androidTest/.../ui/screens/library/LibraryGridScreenTest.kt:102` — `recentBooks` /
  `fetchRecentListenedBooks` → `fetchContinueListening`.
- `content/LissenMediaProviderTest.kt:68,1176-1191` and
  `viewmodel/ConnectionSettingsViewModelTest.kt:55,350-363` — constructor changes and old
  `offlineSessionSyncService.dropAllSessions()` ordering.
- `content/cache/persistent/ContentCachingIntegrationTest.kt:115-116,230,300-315,349-379` —
  `BookFile.size = 100` vs 8-byte response body; exact `CacheState(CacheStatus.Caching)` equality;
  500/`FileNotFoundException` now retried (MockWebServer `QueueDispatcher` blocks when its queue is
  empty → enqueue extra responses or inject zero retry delays).
- `androidTest/.../ContentCachingRollbackIntegrationTest.kt:132,144,212-276,310-345` — retried 500
  responses and `servedFileIds` assertions.
- `content/cache/persistent/ContentCachingManagerTest.kt:366-400` — always-500 interceptor now
  incurs retry delays.
- `viewmodel/CachingModelViewTest.kt:79,318` — constructor and `includeFinished = true` series
  download stub.
- `content/cache/persistent/converter/OfflineSessionEntityMappingTest.kt:8`,
  `playback/service/OfflineSessionSyncServiceTest.kt:22,68-79`,
  `content/cache/persistent/CacheTempFileTest.kt:10` — classes removed/renamed by absorption.
- `content/cache/temporary/CachedBookmarkProviderTest.kt:126-167,359-367,385-394` — inline uploads
  move to the outbox.
- `content/cache/temporary/ShortTermCacheStoragePropertiesTest.kt:17-70` and
  `GroupCoverProviderTest.kt:24` — cover cache base folder and pruning collaborator.
- `content/cache/persistent/LocalCacheRepositoryTest.kt:523` — positional `RecentBook(...)`
  constructor requires `seriesName` to be the last field.
- `channel/audiobookshelf/common/api/AudioBookshelfRepositoryIntegrationTest.kt:124` — HTTP 500
  expectation changes from `OperationError.InternalError` to `OperationError.HttpError(500)`.
- `content/cache/persistent/ContentCachingIntegrationTest.kt:174,300-315,356-375` —
  `MediaProgressResponseConverter` constructor arg on `LibraryAudiobookshelfChannel` and
  `CacheState.Error(message)` assertions.
- `androidTest/.../content/cache/persistent/api/CachedBookGroupingTest.kt:57` — unchanged when
  using `CachedBookDao.isInCatalog(bookId)` instead of injecting `CatalogDao` into
  `CachedBookRepository`.
- `androidTest/.../ui/screens/library/LibraryGridScreenTest.kt:113` — `CatalogSyncService`
  constructor arg on `LibraryViewModel`.
- `viewmodel/CachingModelViewTest.kt:306-397` — existing `CacheSeries` tests migrated from
  `mockkConstructor(Intent::class)` / `CACHING_TASK_EXTRA` to `DownloadCoordinator`.
- Constructor additions in tests: `AudioBookshelfRepositoryIntegrationTest.kt:65`,
  `AudioBookShelfApiServiceClientCacheTest.kt:55`, `ConditionalCacheIntegrationTest.kt:79`,
  `ContentCachingIntegrationTest.kt:148`, `LissenMediaProviderTest.kt:68`,
  `LocalCacheRepositoryTest.kt:52`, `CachedBookRepositoryTest.kt:59`,
  `ContentCachingRollbackIntegrationTest.kt:132`, `CachingModelViewTest.kt:79`,
  `ConnectionSettingsViewModelTest.kt:55`.

### 12.3 Mock ABS server changes (`scripts/mock_abs_server.py`)

Needed so emulator E2E covers the new features deterministically:

- `/api/libraries/{id}/items`:
  - support `limit=0` as "all" (parity with real ABS);
  - support `filter=series.<base64(seriesId)>` (return that series' books, sorted by `sequence` when
    `sort=sequence`);
  - emit the real minified item fields used by the catalogue mapping: `libraryId`, `addedAt`,
    `updatedAt`, `mediaType`, `media.duration`, `media.metadata.{title, subtitle, seriesName,
authorName, narratorName, genres, publishedYear, publisher, description}` (the current
    `book_to_library_item` only emits `id`, `media.numChapters`, and four metadata fields);
  - `collapseseries=1` support returning `collapsedSeries {id, name, sequence, numBooks,
libraryItemIds}` for series and normal items for standalone books.
- `/api/libraries/{id}/personalized`:
  - `LabelContinueListening`: include `seriesName` in metadata for series books; include at least
    one standalone book so the series row is demonstrably filtered;
  - add a `LabelContinueSeries` shelf with one entity whose `metadata.series = {id, name, sequence}`
    and `metadata.seriesName = ""`, so both `CURRENT` and `NEXT` series cards appear;
  - keep the existing shelf ids/behaviour for old tests.
- `PATCH /api/me/progress/batch/update` and `PATCH /api/me/progress/{itemId}`: return **`200
  text/plain "OK"`** (`400` on empty batch array), replicate ABS 2.37.1 `MediaProgress.js:190-248`
  (so sending `currentTime: 0` with `isFinished: true` flips `isFinished` back to `false` and
  sending `{isFinished: false, currentTime: 0}` leaves `progress` stale), and add
  `DELETE /api/me/progress/{progressId}`.
- Emit weak `ETag: W/"..."` on JSON GETs and honor `If-None-Match` → `304`; add `LabelRecentSeries`
  and `LabelNewestAuthors` (media-less entities), `COVERS["book-4"]`, standalone book, comma-series,
  2-series book (`Night Fall`), and multi-file book fixtures (preserving PR #44 `secrets` tokens,
  atomic `--port-file`, and PR #45 6-chapter `book-1`).
- Per-test download throttling/failure control via **`/__download_config`** (reset in `/__reset`)
  instead of a global `MOCK_ABS_DOWNLOAD_CHUNK_DELAY_MS` env var (which would add ~11 s to every
  unrelated test).
- `scripts/mock_abs_server.py --selftest` must keep passing (Stage 5 of `pr_check.sh`).

### 12.4 Emulator E2E against the mock ABS server

- Extend the mock-server-backed Compose E2E classes:
  - `ui/LinkedSearchE2ETest` (or new `ui/SeriesE2ETest`): library → open a book in series → wait for player → series link on player screen → series screen lists the series books with sequence order → tap a book opens player → back to series → long-press a book → mark completed → row state changes, server progress reflects it after outbox drain; long-press series → download entire series → progress appears, pause/resume from sheet, remove downloads.
  - `ui/ContinueListeningE2ETest` (new): with mock personalized feed containing in-progress series book + continue-series next book + standalone book, library top shows "Books in progress" and "Series in progress" sections; tapping a series card opens the in-progress/next book; long-press opens the correct sheet.
  - `ui/DownloadNotificationE2ETest` (new, instrumentation/service test or UiAutomator): start a download, verify notification text contains percent/speed/ETA via `NotificationManager` / UiAutomator; pause from notification and verify progress stops; resume and verify completion; delete from notification removes files.
- Update `minifiedTest` `LibraryFlowE2ETest` as needed; the existing `library_groupingBySeries_appliedAndReverted` flow must keep passing.
- Register ALL new/extended `androidTest` classes (including `SeriesExperienceUxVisualAndroidTest`) in `COMPOSE_CLASSES` and `SeriesExperienceE2ETest` in `MINIFIED_CORE_CLASSES` in `scripts/ui_emulator_check.sh`, and sync `min_tests` / `min_compose_pngs` floors in both `scripts/ui_emulator_check.sh` and `.github/workflows/instrumented_smoke.yml`.
- Under `HiltTestApplication` (skips `initRunningComponents()`), E2E tests that assert server-side outbox drain must call `pendingActionProcessor.onCreate()` in `@Before` and `cancelDrain()` in `@After`.

### 12.5 Real ABS server emulator verification

Because the user asked for real emulator connections to the real ABS server where needed:

1. Boot an AVD with the hermetic toolchain (`export LISSEN_ENV_ACTIVATE=/home/palak/Documents/.android-worktrees/env/activate-env.sh && source "$LISSEN_ENV_ACTIVATE"`, `AVD lissen-smart-ui-34-5584`), headless KVM.
2. Install the debug APK. Note: the emulator's existing debug install has a saved session for the
   local mock ABS server (`http://10.0.2.2:46791`, user `demo`); clear app data / reinstall before
   logging into the real server.
3. Log in to `http://10.0.2.2:13378` with the dedicated `tester` account (non-admin, Audiobooks
   library access, download permission; created 2026-12-24). The password is supplied at run time
   via instrumentation arguments (`-e e2eUsername tester -e e2ePassword <password>`) and is never
   written to the repository, docs or logs. Do not use the primary user's account for mutations.
4. Note that the fresh `tester` account starts with zero progress and zero bookmarks (verified
   2026-12-24: `/api/me` mediaProgress 0, bookmarks 0; personalized shelves were `recently-added`,
   `recent-series`, `discover`, `newest-authors`, with no `continue-listening` or
   `continue-series` until progress exists). To verify the Continue listening rows on the real
   server, first start playback on a series book (or use the new Mark as completed/new action) with
   the `tester` account; this is safe because the account is isolated from the primary user.
5. Verify manually/through instrumentation against the real collection (read-only flows first):
   - Library loads all series (By Series grouping), cover/list pages render.
   - Open a series book (e.g. from the real library) → Listening now shows the series link → Series screen lists all books in order (including decimals/leading zeros/ranges) with progress, using a real series with 20+ books.
   - Info sheet series link also opens the Series screen.
   - Continue listening shows Books in progress and Series in progress; in-progress series with real progress appears; a series with finished book and next unread appears.
   - Verify real-data edge cases: `Fred, the Vampire Accountant` (comma-series vs `(GraphicAudio)`), `Night Fall` (`#12` in `Secret Histories (Eddie Drood)` and `#13` in `Nightside`), and a float-collision series (`Star Wars: The New Jedi Order`).
   - Long-press an in-progress book/series → mark completed → confirm `/api/me` keeps `isFinished = true` (not reverted by `MediaProgress.js:245`); mark new → confirm `/api/me` resets `progress = 0.0` (tester account only).
   - Download a book/series → pause/resume/delete; verify notification speed/ETA/%.
   - Kill app, disable airplane/network, reopen: cached library/series metadata still renders (catalogue + HTTP cache), downloaded books playable.
   - Capture logcat + screenshots as evidence.

### 12.6 Gates and commands

- Fast loop: `./gradlew lintKotlin :app:testDebugUnitTest --tests "org.grakovne.lissen.<area>.*"`
- Full gate on final code: `LISSEN_ENV_ACTIVATE=/home/palak/Documents/.android-worktrees/env/activate-env.sh bash scripts/pr_check.sh` (all 7 stages) + visual audit of
  `build/ui-audit/screenshots/*.png`.
- `docs/e2e-test-plan.md` and `docs/minified-e2e-business-cases.md` updated with the new flows.

## 13. Implementation order (one PR, seven phases)

1. **Phase 0 — Foundations:** Room v27 five-table migration + entity/DAO/repository skeletons +
   generated-encoder payload DTOs; `SeriesOrdering`/`SeriesLabels`; `CacheState`/`CacheStatus`
   extensions; `OperationError` HTTP status/kind; mock ABS server updates (including limit=0,
   series filter, full minified item fields, personalized series fields, batch progress, download
   hooks); export `27.json`.
2. **Phase 1 — Series screen & links:** route, `SeriesViewModel`, `SeriesScreen`, player screen and
   Info sheet links, finished-suggestion link, unit + Compose tests, mock E2E.
3. **Phase 2 — Continue listening split:** feed models/converter, merge logic, provider/local
   derivation, `LibraryViewModel`, two carousels, carousel long-press support, tests.
4. **Phase 3 — Outbox & action sheets:** `PendingActionRepository`, `PendingActionProcessor`,
   progress PATCH/batch API, local optimistic updates + playing-book restart, bookmark &
   offline-session absorption, book/series action sheets and long-press wiring on all surfaces,
   tests.
5. **Phase 4 — Download manager:** persisted queue, pause/resume/delete, Range resume, retries,
   speed/ETA/bytes, service actions, notification formatter/service, downloads sheet & downloads
   screen updates, tests, mock download hooks.
6. **Phase 5 — Caching:** disk HTTP cache + interceptors + invalidation; persistent cover cache
   with pruning; catalogue mirror tables/repository; `CatalogSyncService` + offline fallbacks;
   Series screen catalogue-first; tests.
7. **Phase 6 — E2E, real server verification and docs:** mock-server Compose/UiAutomator E2E; real
   ABS server emulator verification; `docs/e2e-test-plan.md`, `docs/minified-e2e-business-cases.md`
   updates; full `scripts/pr_check.sh`; visual audit.

## 14. Risks and mitigations

| Risk | Mitigation |
| --- | --- |
| ABS personalized feed shape differs across server versions (e.g. `metadata.series` absent or array) | Custom Moshi adapter registered on `ApiClient`'s Moshi accepting object/array/string/null; fallback to parsed `seriesName`; verify against real 2.37.1; unit tests for both shapes |
| OkHttp cache headers: ABS sends no `Cache-Control` | Network interceptor injects `Cache-Control`; verified that network interceptors write to cache; integration test with MockWebServer asserting zero network hits on second call |
| In-memory `ConditionalCacheInterceptor` bypasses the disk cache / breaks `only-if-cached` | Not added to the disk-cached client; OkHttp owns `If-None-Match`/304; `HttpCacheIntegrationTest` asserts it |
| OkHttp cache not keyed by Authorization | `AccountDataResetter` evicts all on login/logout/account switch; documented + tested |
| Stale personalized feed after mark action | Outbox success removes only `/personalized`, `/api/me`, `/api/me/progress/*` URLs + `ProgressChangeNotifier` refreshes screens; local optimistic `media_progress` wins by `lastUpdate` until remote returns newer |
| Race between playback sync and manual mark on the playing book | Suspend sync and seek to 0 before enqueueing; outbox updates server; on next play, sync resumes from 0 |
| Pause during blocking socket read | Active OkHttp `Call` is cancelled on pause/stop; 30 s read timeout bounds worst-case wait; `.part` preserved so resume completes from last bytes |
| Server ignores Range | 200 response truncates `.part` and writes from 0; 416 deletes and retries once; completed files are always skipped |
| Room migration data loss | Transactional migration; payload DTOs have generated Moshi adapters; `LocalCacheStorageMigrationTest` v26→v27 (and v25→v27 chain) copies offline sessions and pending bookmarks, decodes payloads and asserts old data intact; exported schema 27.json |
| Catalogue sync overwrites fresh local progress | Pending progress actions are skipped in remote upsert; otherwise latest `lastUpdate` wins; podcast episode rows skipped |
| Disk usage growth | HTTP cache capped at 64 MB; cover cache capped at 200 MB with debounced pruning to 90%; catalogue is 265 series + 1943 books (~ a few MB) |
| Notification rate limiting | Progress updates throttled to 500 ms; notification updates to 1 Hz; `setOnlyAlertOnce(true)` |
| Foreground service timeout (Android 15+) | `onTimeout`/`onDestroy` persist unfinished rows as paused/queued before stopping; resume recovers |
| Existing tests break due to changed behavior | §12.2b lists every affected test and why; updated in the same PR; `pr_check.sh` all 7 stages required on final code |

## 15. What is left to the builder

- Exact Kotlin file/class naming that follows local conventions (the paths above are the intended
  ones).
- Layout/spacing details of the new rows/sheets and the exact notification icon/strings beyond
  those listed.
- The precise Moshi adapter implementation for `PersonalizedFeedSeriesResponse` (qualifier vs
  custom adapter) and the exact SQL for catalogue paging, as long as the behaviors and test cases
  above hold.
- Any additional strings needed for states not listed (add English defaults to
  `values/strings.xml`).

## 16. Open questions for the human partner at handover

None blocking. The builder-check questions are resolved in §17; the designer's calls in §4 are the
items to confirm while reviewing.

## 17. Review resolutions (2026-12-24)

This section records the blockers and majors found by the independent adversarial review
(correctness / hardening / perf) and how this revision resolves them. Line references are to the
original v1 document where relevant.

| # | Finding | Resolution in this revision |
| --- | --- | --- |
| B1 | Moshi cannot serialize `OfflineSession`/payload DTOs (`common/Moshi.kt` has no Kotlin adapter) | Outbox payloads are `@JsonClass(generateAdapter = true)` DTOs (§6.1, §9.3); migration decodes them in tests (§12.2). No reflective adapter dependency added. |
| B2 | Retained `ConditionalCacheInterceptor` defeats OkHttp disk cache and `only-if-cached` fallback (OkHttp 5.5.1 `hasConditions` returns network strategy; `only-if-cached` then returns 504) | Interceptor removed from the disk-cached client (§11.1); OkHttp owns `If-None-Match`/304. |
| B3 | Active offline playback session uploaded/deleted mid-listening (existing `excluding` guard dropped) | Outbox `OFFLINE_SESSION` handler excludes `syncState.value.localSession?.sessionId` (§9.3). |
| B4 | Logout/login leaves account-scoped Room data and races the drain | `AccountDataResetter` clears all account-scoped tables/caches, cancels and joins drain/sync, stops download service, deletes `.part` (§9.3, §11.3). |
| M1 | Pause/stop/cancel handling deletes `.part` or emits Error | Explicit `DownloadPausedException`/`CancellationException` handling before the generic catch, preserve `.part` on pause, cancel the active OkHttp `Call`, check flags before `fetchBook`/`execute()`, guard `renameTo`, cancel+join before delete (§10.3, §10.4). |
| M2 | HTTP cache shared with download client | Download client built with `.newBuilder().cache(null)` (§10.3, §11.1). |
| M3 | `fetchBookFromServer` and `/api/me/progress/*` under 3600 s cache | `RefreshScope` adds `Cache-Control: max-age=0` for `fetchBookFromServer` and pull-to-refresh; `/api/me/progress/*` gets the 60 s TTL; search stays uncached (§11.1). |
| M4 | `evictAll()` on every outbox success/refresh discards ETags; `ConditionalCache` not invalidated | Targeted URL removal on outbox success + `conditionalCache.invalidateAll()`; refresh uses `max-age=0`; full eviction only on login/logout (§11.1). |
| M5 | Outbox coalescing/deletion race loses newer intent | `deleteIfUnchanged(id, updatedAt)` plus shared mutex between enqueue, drain and reset (§9.3). |
| M6 | `OperationError` cannot express HTTP status; transient/permanent policy and batch fallback unimplementable | Error model extended to preserve HTTP status/kind; `SafeApiCall` and `OperationError.makeText` updated; tested (§12.1). |
| M7 | 504 from `only-if-cached` is a Response mapped to `InternalError`, not `NetworkError` | `OfflineFallbackInterceptor` converts cache-only 504 into the original/fresh `IOException`; test asserts `NetworkError` (§11.1). |
| M8/M9 | Permanent outbox rows retried forever; no blocked state/UI; download queue lacks `sequential` and completion cleanup | `BLOCKED` state skipped by automatic drains + retry affordance (§9.3); `sequential` column and delete-on-completion (§6.3, §10.1). |
| M10 | `rejectStart`/`abortCaching`/`onTimeout`/`onDestroy` drain everything and emit Error; `inProgress()` conflicts with keep-alive | `hasLiveWork()` separate from `isTransferring()`; rejection only rejects the new request; `onTimeout`/`onDestroy` persist PAUSED/QUEUED (§10.2, §10.4). |
| M11 | Removal/auto-cache paths bypass the queue | All enqueue/remove paths route through `DownloadQueueRepository` (§10.1, §10.6). |
| M12 | Local recent query includes finished/0-progress books | `fetchRecentlyListenedCachedBooks` filters `isFinished = 0 AND currentTime > 0`; local series derivation filters the same (§8.4). |
| M13 | Series-in-progress selection contradicts design | Select by greatest `/api/me` `lastUpdate`; sort CURRENT by it, then NEXT in shelf order (§8.2). |
| M14 | `isRecentVisible` hides offline/local content | Predicate simplified to `!searchRequested && (books or series non-empty)` (§8.5). |
| M15 | `MediaChannel` defaults can silently make writes local-only; progress model lacks book id | Write methods abstract or Error default; `BookProgress` includes `libraryItemId` (§6.1, §8.3). |
| M16 | Custom `metadata.series` adapter must be on `ApiClient`'s Retrofit Moshi and tolerate shapes | Clearly specified (§8.1), with nullable `metadata`/`title` defaults. |
| M17 | Migrated bookmark outbox ids differ from runtime ids/units | One scheme `bookmark:create|delete:<item>:<positionSeconds>` in migration and runtime (§6.3, §9.3). |
| M18 | Catalogue mapping gaps (null title, description source, seriesId, standalone books, podcasts, missing model fields, 999 variables) | Fields verified live and documented; collapsed series written first; id map from `libraryItemIds`; standalone books retained; podcast/episode rows skipped; `DELETE WHERE libraryId` + chunked inserts; model fields listed (§11.3, §6.3). |
| M19 | Catalogue sync concurrency, order, startup contention, 304 re-upsert | Single-flight mutex + session guard; collapsed series before books; deferred start; fingerprint skip (§11.3). |
| M20/M22 | Unlisted breaking tests and compilation | Full list in §12.2b; new test rows in §12.1/§12.2. |
| M21/M23 | `observeBookState` per-row `fetchBook`; mock server parity | Bulk `SELECT id … IN (…)` + shared flow (§9.2); mock server update list in §12.3. |
| M24 | Player → Series → other book → back twice switches playback back | `showPlayerFromSeries(seriesRoute, bookId, title, subtitle)` replaces via `getBackStackEntry(ROUTE_PLAYER_PATTERN)` before pushing `playerRoute` (§7.1). |
| P1 | Pause only in chunk callback, blocking calls/queued fetches | Check before `fetchBook`/`execute()`, cancel active `Call`, retries resume from `.part` (§10.3). |
| P2 | Cover cache pruning per write, no lock, write-time not access-time | Single mutex + debounce + prune to 90% + documented FIFO ceiling; list covers can request thumbnail width (§11.2). |
| P3 | Per-8 KB speed sampling, unbounded deque | 64 KB buffer, sample at most every 100 ms, bounded 3 s window, zero-elapsed guard (§10.3). |
| P4 | Notification channel recreated, 2 Hz updates | Cache channel id, 1 Hz progress throttle, immediate state changes (§10.5). |
| P5 | `ContentCachingProgress` replay=1 with no buffer stalls copy loop | `extraBufferCapacity = 64, DROP_OLDEST`; status map seeded per ViewModel and cleared on login/logout (§10.6). |
| P6 | N+1 series query, heavy grouping fetch, paging without tiebreaker | Single SQL join; projected `GROUP BY`; composite `(libraryId, title/author)` indexes and `id` tiebreaker (§11.3). |
| P7 | `fetchSeriesItems` pages 20 per request | Series page and download-series use one `limit=0` request (§7.4). |
| P8 | Regex compiled in comparator | Precompute sequence keys once (§6.1). |
| P9 | `CachingModelView`/`PlayerViewModel` injected as HiltViewModels into other ViewModels | Inject lower-level singletons (§9.2). |
| Misc | Retry off-by-one, speed `/s/s`, plurals, podcast Info-sheet guard, `showSeries` signature, `ConfirmationBottomSheetComposable` cancel, `RecentBook` field order, `LocalCacheModule` migration registration, backup rules, 401 refresh, free-space check, notification permission, bookmark retry/404 | Fixed inline in §7–§12 and §12.2b. |


### v3 — 4-Lens Plan, Live ABS 2.37.1 Provenance & Swarm SDD/TDD Review Resolutions (2026-12-24)

| IDs | Summary of Defect | Resolution in Spec v3 / Plan v2 |
| --- | --- | --- |
| F1, F2 | ABS 2.37.1 `MediaProgress.js:190-248` silently reverts `isFinished: true` when sent with `currentTime: 0.0` and leaves `extraData.progress` stale on `{isFinished: false, currentTime: 0.0}` | Omit `currentTime` for mark completed; prefer `DELETE /api/me/progress/{id}` (fallback `{currentTime: 0.0, progress: 0.0}` or `{isFinished: false}`) |
| F3 | `mock_abs_server.py` drifted behind PR #44/#45, wrong PATCH content-type, missing weak ETag/304 & real provenance fixtures | Rebase after PR #45; emit `200 text/plain "OK"`, `400` empty batch, weak `ETag`/`304`, `MediaProgress.js` parity, `/__download_config`, real-collection fixtures |
| F4 | Non-reentrant `OutboxGate` `Mutex` deadlocks on drain/reset and blocks playback sync across HTTP | `OutboxGate` uses `AtomicLong sessionGeneration` + short DB-only `Mutex`; HTTP & `cancelAndJoin()` run lock-free |
| F5 | `DisconnectServerComposable` cancels `viewModelScope` before `logout()`; `PlaybackSynchronizationService` resurrects old rows | Singleton `AccountDataResetterImpl` scope + `resetMutex` + `resetAsync()`; call `logout()` before `showLogin()`; cancel playback sync first |
| F6 | Android 15/16 `dataSync` 6h quota burn while `PAUSED`; `onTimeout` race; `getForegroundService` Delete crash; `@HiltViewModel` injected into `@Singleton` | Detach FGS when `!isTransferring()`; `DownloadActionReceiver` (`goAsync()`) for Pause/Delete; `NonCancellable` timeout persist on `DownloadCoordinator`; `stopAllAndJoin(suppressPersist = true)` |
| F7 | `popUpTo(ROUTE_PLAYER)` no-ops; `popUpTo(ROUTE_PLAYER_PATTERN)` destroys `Series` | `showPlayerFromSeries` replaces via `getBackStackEntry(ROUTE_PLAYER_PATTERN)` then pushes `playerRoute`; back fallback to `showLibrary(clearHistory = true)` |
| F8 | Non-atomic Room v27 drop vs `OfflineSessionEntity`; broken migration test; missing `catalog_book_series` | Atomic Wave 1B Room v27 (6 tables incl. `catalog_book_series`, drops `OfflineSessionEntity`/`Dao`/`Mapping*`, generates `27.json` once) |
| F9 | Missing `UI_MIN_COMPOSE_PNGS=0`, Swarm `emulator-5584` collisions, 17 GiB free-RAM OOM risk, missing `../env/activate-env.sh` | Ban emulator inside workers; 1 serial Coordinator emulator gate/wave; MAX 2 concurrent `./gradlew` (`-Xmx3g`, `workers.max=4`); warm Gradle `9.9.4`; export `LISSEN_ENV_ACTIVATE` |
| F10 | Forward cross-task compile breaks (`LissenMediaProvider`, raw `LibraryItem`, `restartFromBeginning`, `AppNavHost`, `strings.xml`, `NetworkService`) | Wave 0 strings; raw `PagedItems<LibraryItem>` + `LissenMediaProvider` delegates; `restartFromBeginning` in Wave 2C; `AppNavHost` in Wave 4.5; inject `NetworkService` |
| F11 | Direct `StatFs` crashes pure JVM tests and misses uncreated dirs / `.part` subtraction | Pure-Kotlin `StorageSpaceProvider` (`mkdirs()` + `StatFs`, subtracts `partialFile.length()`) |
| F12 | OkHttp 5.5.1 `Cache` lacks public `remove(String)`; subpath URLs break `path == "/api/me"` | Locked `cache.urls()` `MutableIterator.remove()` on `Dispatchers.IO` (`runCatching`); subpath-safe `encodedPath` matching |
| F13 | MockWebServer3 `5.5.1` API mismatches (`header()`, `readUtf8()`, `okhttp3.ResponseBody`) | Use `headers["..."]`, `body.utf8()`, `okio.Buffer` / `mockwebserver3.MockResponseBody` |
| F14, F15 | Zero R8 `minifiedTest` and zero Stage 7 visual audit screenshots for new features | Add `minifiedTest/.../SeriesExperienceE2ETest.kt` and `SeriesExperienceUxVisualAndroidTest.kt` (`18_`–`25_`) + CI floors |
| F16, F17 | Unused `recoverOnStart()`, `CACHING_TASK_EXTRA` mismatch, 6 overlapping download holders | Collapse to 3 components (`DownloadQueueRepository`, `DownloadCoordinator`, `ContentCachingService`/`ContentCachingManager`); `ProcessLifecycleOwner ON_START` recovery |
| F18–F25 | Playing-book mark order & `OFFLINE_SESSION` purge, `Night Fall` sequence & float-collision tiebreakers, LAN failover guard, 2-file HTTP cache, `HiltTestApplication` processor start, `OfflineSessionSyncModule`, `onBookLongClick` threading, `backup_rules.xml` `-journal`, 4-slice pre-PR review, Kotlinter `6.0.0`, resized cover keys, `MediaProgressResponse.libraryItemId` | All folded inline into Spec v3 and Plan v2 (single unified PR with 4 scoped pre-PR `/adversarial-review` slices) |
