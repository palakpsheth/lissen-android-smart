# Design: Series experience, action outbox, download manager and client-side caching

- **Repository:** `palakpsheth/lissen-android-smart` (MIT fork of `GrakovNe/lissen-android`)
- **Branch:** `feat/series-experience` (one unified plan, one PR)
- **Date:** 2026-12-24
- **Status:** awaiting human approval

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
- 63 books are not in any series; 1 book is in two series.
- 265 series have between 1 and 77 books (e.g. 77, 65, 41, 41, 35, 35, 31, 30, 29, 26, 25 ...).
- Sequences are stored as free text: `"1"`, `"01"`, `"08"`, `"5.6"`, `"39.5"`, and 14 rows are ranges
  like `"1-4"` or `"15-16"`.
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
- Mutations supported by stock ABS 2.37.1:
  - `PATCH /api/me/progress/{libraryItemId}` with `{ "isFinished": true | false, "currentTime": ... }`.
    Un-finishing a finished book resets `currentTime = 0` and clears `finishedAt`; resetting an
    in-progress book needs `{ "isFinished": false, "currentTime": 0 }`. The server clears its own
    personalized cache slice when progress changes.
  - `PATCH /api/me/progress/batch/update` with an array of progress payloads (each with
    `libraryItemId`).
  - `POST /api/session/{itemId}/sync` and `POST /api/session/local-all` as already used.
  - `DELETE /api/me/progress/{mediaProgressId}` exists, but the app's `MediaProgressResponse` does not
    carry the progress row id; the PATCH reset is used instead.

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
- **Series-in-progress ordering:** series with an active book first, most recently updated first;
  then series waiting for their next book, in the server's `LabelContinueSeries` order.
- **A series with several in-progress books** shows its most recently updated in-progress book as
  the card and opens that book.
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
- **Retry policy for downloads:** up to 3 automatic attempts per file with 2 s / 5 s / 15 s backoff,
  30 s read timeout as stall detection, HTTP 408/429/5xx and IO/timeout errors are transient; 401/403/
  404 and other 4xx are permanent and stop retries. A manual Retry resets attempts.
- **Notification actions act on the whole current queue** (pause all active, resume paused, delete
  cancels active + queued tasks of the current group and their partial files; already-completed
  downloads stay).
- **HTTP cache TTL:** 1 hour for library metadata endpoints, 60 seconds for the personalized feed and
  `/api/me`; pull-to-refresh and post-action invalidation bypass the HTTP cache.
- **Catalogue sync request shape:** one `limit=0` items request + one `limit=0` collapsed-series
  request + `/api/me` per library, run in the background on app start / pull-to-refresh / after
  login when online, with a staleness window of 6 hours.
- **Cover cache location:** app-private `context.cacheDir` with an LRU cap of 200 MB.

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
  class used as a Retrofit `@Tag` default parameter; `OkHttpClient.kt` builds OkHttp with no
  `Cache`; `ApiClient.kt`/`AudioBookShelfApiService.kt` build the client per config; logout calls
  `conditionalCache.invalidateAll()` in `ConnectionSettingsViewModel`; login calls it in
  `LissenMediaProvider.onPostLogin`.

## 6. Domain model and Room schema v27

### 6.1 Domain changes

- `domain/RecentBook.kt`: add `val seriesName: String? = null`.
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
  - `fun parseSeriesLabels(raw: String?): List<SeriesLabel>`: splits on `", "` and strips a trailing
    ` #<sequence>` from each part using `\\s*#\\s*([^#]+)$`. When the raw string has no ` #`,
    returns one label with `sequence = null`. Empty/blank → empty list.
  - Known limit (documented with a `shortcut:` comment): a series name itself containing `", "` can
    split into two labels; `DetailedItem.series` (with ids) is preferred whenever available. The
    library has exactly 1 book in 2 series, so this is acceptable for the list-row strings.
- `common/SeriesOrdering.kt`:
  - `fun seriesSequenceValue(sequence: String?): Double?` parses `"1"`, `"01"`, `"5.6"`, `"39.5"`,
    `"1-4"` (first number before `-`), returns `null` if no leading number.
  - `sortedBySeriesPosition(seriesName)` uses `seriesSequenceValue` so leading zeros and decimals
    order numerically and ranges order by their start; books with no parseable sequence stay last,
    preserving input order.
- `domain/BookProgressState.kt` (new):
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

`LocalCacheStorage` version becomes 27, with the entities registered in `LocalCacheStorage.kt` and
`MIGRATION_26_27` in `Migrations.kt`.

1. **`pending_actions`** (`PendingActionEntity`):
   ```sql
   CREATE TABLE IF NOT EXISTS pending_actions (
     id TEXT NOT NULL PRIMARY KEY,
     type TEXT NOT NULL,
     payload TEXT NOT NULL,
     createdAt INTEGER NOT NULL,
     updatedAt INTEGER NOT NULL,
     attempts INTEGER NOT NULL,
     lastError TEXT
   )
   ```
   Index on `type` (`index_pending_actions_type`).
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
     bytesDone INTEGER NOT NULL,
     bytesTotal INTEGER NOT NULL,
     attempts INTEGER NOT NULL,
     lastError TEXT,
     enqueuedAt INTEGER NOT NULL,
     updatedAt INTEGER NOT NULL
   )
   ```
   Index on `seriesId` (`index_download_queue_seriesId`).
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
   Indices on `libraryId` and `seriesId`.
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

Migration `MIGRATION_26_27` does, in one transaction:

- create the four tables and indices above;
- copy every row of `offline_playback_session` into `pending_actions` with
  `id = "offline_session:" || id`, `type = "OFFLINE_SESSION"`, `payload` = Moshi JSON of
  `OfflineSession`, `createdAt = startedAt`, `updatedAt = updatedAt`, `attempts = 0`;
- copy every `cached_bookmark` row with `syncState = 2` (`PENDING_CREATE`) or `3` (`PENDING_DELETE`)
  into `pending_actions` with `id = "bookmark:" || syncState || ":" || libraryItemId || ":" ||
  totalPosition`, `type = "BOOKMARK_CREATE"` / `"BOOKMARK_DELETE"`, payload = Moshi JSON of the
  bookmark fields, `createdAt = createdAt`, `updatedAt = createdAt`;
- `DROP TABLE offline_playback_session`.

`media_progress` is reused unchanged as the single local progress store for downloaded and
catalogued books (it has no foreign key to `detailed_books`).

DELETE operations on downloaded books (`CachedBookRepository.removeBook`) keep deleting the
`media_progress` row as today. Catalogue rows are kept.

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
  libraryType: LibraryType?)` → `host.navigate(seriesRoute(...)) { launchSingleTop = true }`.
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
  `onClick` = `navController.showSeries(series = it, book = playingBook)`.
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
  1. **Catalogue first** (instant): `CatalogRepository.fetchSeries(seriesId, seriesName)` plus
     `media_progress` rows → show immediately if non-empty.
  2. **Network** (when `!forceCache`): `LissenMediaProvider.fetchSeriesItems(libraryId, seriesId,
     libraryType, includeFinished = true)`.
     - On success: also upsert into catalogue, then load progress:
       - remote progress via `LissenMediaProvider.fetchMediaProgress()` (`GET /api/me`),
       - local progress via `LocalCacheRepository.fetchMediaProgress(bookIds)`,
       - merge by max `lastUpdate` per book.
  3. **Failure / offline**: keep the catalogue data if present (and show an offline indication),
     otherwise show the error state with a Retry button.
- Ordering: `books.sortedBySeriesPosition(seriesName)` (uses the upgraded parser). Displayed sequence
  is `book.seriesSequence(seriesName) ?: (index + 1).toString()`, matching the library `SeriesBooks`
  convention.
- Progress state: finished when `isFinished`; in progress when `currentTime > 0` with
  `percentage = ((progressFraction ?: currentTime / duration) * 100).roundToInt().coerceIn(0, 100)`;
  otherwise not started.
- Live updates: observes `DownloadQueueRepository` / `CacheProgress` flows (`isDownloaded`,
  `CacheState` per book id) and a `ProgressChangeNotifier` so long-press actions update rows without
  leaving the screen.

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
- `series_action_open` = "Open series"
- `series_books_count` already exists ("%d book(s)").
- `player_series_open` = "Open series"

## 8. Feature 2 — Continue listening split

### 8.1 Feed models (`PersonalizedFeedResponse.kt`)

```kotlin
data class PersonalizedFeedItemMetadataResponse(
  val title: String,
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

`series` is an object on the live server for `LabelContinueSeries` and absent elsewhere. To be
resilient if a shelf ever returns an array, register a small custom Moshi adapter for
`PersonalizedFeedSeriesResponse?` that reads `BEGIN_OBJECT` as one entry, `BEGIN_ARRAY` as the
first entry, `NULL` as null (via `@JsonQualifier` or a custom adapter on the field type). If that is
deemed overkill, document the verified shape and rely on Moshi ignoring the unknown field; the
design requires the adapter because a type mismatch would fail the whole feed.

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
  `RecentBook.seriesName = media.metadata.seriesName?.takeIf { it.isNotBlank() }`.
- Series in progress:
  1. Walk the `LabelContinueListening` entities in server order. For each with a non-blank
     `seriesName`, parse the first label with `parseSeriesLabels`. If its normalized name is not yet
     in the result, add `SeriesInProgress(seriesId = null, seriesName = label.name, sequence =
     label.sequence, book = recentBook, kind = CURRENT)`.
  2. Walk the `LabelContinueSeries` entities in server order. Use
     `media.metadata.series` for `id/name/sequence` (fallback to the parsed `seriesName`). If the
     normalized name is not in the result, add `SeriesInProgress(seriesId, seriesName, sequence,
     book = recentBook, kind = NEXT)`.
  3. Normalization for de-duplication: `trim().lowercase()`. First occurrence wins, so a series with
     an in-progress book is shown as `CURRENT` and opens that book.
  4. Result order: all `CURRENT` entries in feed order, then all `NEXT` entries in feed order.
- `LabelContinueListening` progress percentage/update keep coming from the `/api/me` map as today.
  `NEXT` entries have `listenedPercentage = null`.

### 8.3 Channel and provider

- `MediaChannel.kt`:
  ```kotlin
  suspend fun fetchContinueListening(libraryId: String): OperationResult<ContinueListening> =
    fetchRecentListenedBooks(libraryId).map { ContinueListening(books = it) }
  suspend fun fetchMediaProgress(): OperationResult<List<MediaProgress>> =
    OperationResult.Success(emptyList())
  suspend fun updateMediaProgress(request: UpdateMediaProgressRequest): OperationResult<Unit> = ...
  suspend fun batchUpdateMediaProgress(requests: List<UpdateMediaProgressRequest>): OperationResult<Unit> = ...
  ```
- `AudiobookshelfChannel.fetchContinueListening`: runs `fetchUserInfoResponse()` and
  `fetchPersonalizedFeed(libraryId)` concurrently (same as `fetchRecentListenedBooks` today) and maps
  with `applyContinueListening`.
- `LissenMediaProvider.fetchContinueListening(libraryId)`:
  - forceCache → `localCacheRepository.fetchContinueListening(libraryId)`;
  - remote → `channel.fetchContinueListening(libraryId)`; on success also persist to catalogue
    (§11.4) and merge local pending progress by latest `lastUpdate`; on failure fall back to
    `localCacheRepository.fetchContinueListening(libraryId)` when non-empty, else return the error.

### 8.4 Local derivation (`LocalCacheRepository.fetchContinueListening`)

- Books in progress: `CachedBookRepository.fetchRecentBooks(libraryId)` (existing query: downloaded
  `detailed_books` joined with `media_progress`, ordered by `lastUpdate DESC`, limit 10), mapped to
  `RecentBook` with `seriesName` from `seriesJson` (first entry `title #sequence`).
- Series in progress: `CatalogRepository.fetchSeriesInProgress(libraryId)`:
  - For each `catalog_series` of the library, join its `catalog_books` with `media_progress`.
  - If any book is `isFinished = 0 AND currentTime > 0` → `CURRENT` using the book with the
    greatest `media_progress.lastUpdate` (requires the book to be in the catalog).
  - Else if at least one book is finished and at least one is unfinished → `NEXT` using the lowest
    sequence unfinished book.
  - Order by the maximum `media_progress.lastUpdate` in the series, descending; cap at 10.
- If the catalogue is empty (fresh install before sync), the series list is simply empty; books in
  progress still show.

### 8.5 `LibraryViewModel` and UI

- Replace `_recentBooks: MutableStateFlow<List<RecentBook>>` with
  `_continueListening: MutableStateFlow<ContinueListening>` and `val continueListening`.
  `fetchRecentListening()` calls `mediaChannel.fetchContinueListening(preferredLibrary)` (keep the
  same function name so `refreshLibraryContent` and tests keep their shape) and updates
  `recentBookUpdating` as today.
- `LibraryScreen`:
  - `isRecentVisible()` = not searching && network/cache available && (books or series non-empty).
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
| Mark as new | progress is not unplayed | local progress = 0/unplayed, enqueue `PROGRESS_UPDATE` `isFinished=false, currentTime=0` |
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
  - injects `LissenMediaProvider`, `LocalCacheRepository`, `CachingModelView`,
    `PendingActionRepository`, `MediaRepository`, `PlaybackSynchronizationService`,
    `LibraryPreferences`, `ProgressChangeNotifier`, `DownloadQueueRepository`;
  - exposes `observeBookState(bookId): Flow<BookActionState>` (progress from `media_progress`,
    download state from `DownloadQueueRepository`/`ContentCachingProgress`, downloaded flag from
    `LocalCacheRepository.fetchBook(bookId) != null` + `isBookCached`);
  - exposes `observeSeriesState(seriesId)` if needed;
  - methods `markBookCompleted(target)`, `markBookNew(target)`, `markSeriesCompleted(target)`,
    `markSeriesNew(target)`, `downloadBook(target)`, `pauseDownload(bookId)`,
    `resumeDownload(bookId)`, `stopDownload(bookId)`, `removeDownload(bookId)`,
    `downloadSeries(target)`, `pauseSeries(seriesId)`, `resumeSeries(seriesId)`,
    `stopSeries(seriesId)`, `removeSeriesDownloads(target)`, `resolveSeriesId(seriesName)`.

### 9.3 Outbox schema and behaviour

**Entity:** `PendingActionEntity(id, type, payload, createdAt, updatedAt, attempts, lastError)`.

**Action types** (`domain/PendingActionType` strings):

- `PROGRESS_UPDATE` — id `progress:<libraryItemId>`, payload
  `ProgressUpdatePayload(libraryItemId, isFinished, currentTime)` where `currentTime = 0.0` for both
  completed and new. Coalescing: a second action for the same book overwrites the row (last intent
  wins), resets `attempts = 0`.
- `BOOKMARK_CREATE` — id `bookmark:create:<libraryItemId>:<positionMillis>`, payload
  `BookmarkPayload(libraryItemId, title, totalPosition, createdAt)`.
- `BOOKMARK_DELETE` — id `bookmark:delete:<libraryItemId>:<positionMillis>`, payload
  `BookmarkPayload(...)`. Enqueueing a delete removes any pending create for the same bookmark, and
  vice versa.
- `OFFLINE_SESSION` — id `offline_session:<sessionId>`, payload = existing `OfflineSession` JSON.
  Updated in place by `OfflineSessionRepository.record` via `accumulateOfflineSession`.

**`PendingActionRepository`** wraps `PendingActionDao`:
`enqueueProgressUpdate(itemIds, isFinished)`, `enqueueBookmarkCreate(bookmark)`,
`enqueueBookmarkDelete(bookmark)`, `upsertOfflineSession(session, accumulator)`,
`fetchAll()`, `delete(id)`, `deleteAll()`, `dropOfflineSessions()`.

**`PendingActionProcessor`** (`@Singleton`, `RunningComponent`, new file
`content/outbox/PendingActionProcessor.kt`):

- Triggers:
  - `onCreate`: collect `combine(networkService.networkAvailable,
    sessionPreferences.authenticatedFlow) { online, authed -> online && authed }`
    `distinctUntilChanged()` and run a drain pass when true;
  - every `enqueue*` calls `requestDrain()` so actions attempt immediately when online;
  - after successful login (`onPostLogin`) and on app foreground.
- Drain loop (serialized with a `Mutex`, single coroutine):
  1. Fetch all pending actions ordered by `createdAt ASC`.
  2. Group consecutive `PROGRESS_UPDATE` rows into batches of up to 50 and call
     `mediaProvider.batchUpdateMediaProgress(...)` (falling back to single `updateMediaProgress`
     calls if the batch endpoint fails with NotFound/unsupported). Delete each batch's rows on
     success.
  3. For each `BOOKMARK_CREATE` / `BOOKMARK_DELETE`: call existing channel methods; on success
     update `cached_bookmark` (delete pending row, upsert remote as `SYNCED`, or delete for delete)
     and delete the outbox row.
  4. For `OFFLINE_SESSION` rows: pass all of them to the existing uploader logic
     (`OfflineSessionSyncService.uploadOnce`/`OfflineSessionUploader`) → `POST /api/session/local-all`
     with device id; drop rows whose ids the server responded to; keep the rest.
  5. On a transient error (`NetworkError`, `InternalError`, 5xx/429):
     - increment `attempts` and store `lastError`; stop the current pass; schedule retry with
     `retryDelayMillis(attempts)` (reuse the existing function: 5 s start, doubling, capped at
     5 min); `networkAvailable` going false cancels the wait.
  6. On a permanent client error (`NotFoundError`, `Unauthorized`): leave the row with
     `lastError` and do not auto-retry in a loop; retry on the next app start or next user action.
  7. Success deletes rows and emits on `ProgressChangeNotifier`.
- On logout (`ConnectionSettingsViewModel.logout()`) and `onPostLogin` (after login/account switch)
  call `pendingActionProcessor.dropAll()` (replacing `offlineSessionSyncService.dropAllSessions()`).
  This clears the outbox, as offline sessions are cleared today.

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

1. For each book id: `localCacheRepository.applyMediaProgress(bookId, currentTime = 0.0,
isFinished = isFinished, lastUpdate = System.currentTimeMillis())` (new DAO upsert into
   `media_progress`).
2. If `mediaRepository.playingBook.value?.id` is one of the book ids:
   - call `playbackSynchronizationService.suspendSyncForExpirySeek()` (or a renamed alias
     `suspendSyncForSeek()`) so no in-flight sync writes the old position after the mark;
   - call new `mediaRepository.restartFromBeginning()`: pause, seek to chapter 0 / position 0,
     update `_totalPosition = 0.0`, `_currentChapterIndex = 0`, `_currentChapterPosition = 0.0`,
     update `_playingBook` progress to `MediaProgress(0.0, isFinished, now)`, clear `_finishedBook`;
   - update `syncState` item progress so the player UI shows the start.
3. Enqueue the `PROGRESS_UPDATE` action(s) via `PendingActionRepository` (triggers immediate drain
   when online).
4. Emit `ProgressChangeNotifier.notify(bookIds)` so `LibraryViewModel`, `SeriesViewModel` and any
   `ContinueListening` collectors refresh.

Download actions are applied through `DownloadQueueRepository` / `ContentCachingService` (§10).

## 10. Feature 4 — Download queue, pause/resume/delete, retries and notification

### 10.1 Persisted download queue

- `domain/DownloadQueueState`: `QUEUED`, `ACTIVE`, `PAUSED`, `ERROR`.
- `content/cache/persistent/entity/DownloadQueueEntity.kt`: fields as in §6.3 plus
  `toTask(): ContentCachingTask` (maps `optionId` with existing `String.makeDownloadOption()` /
  `DownloadOption.makeId()`).
- `content/cache/persistent/dao/DownloadQueueDao.kt`: `fetchAllOrdered()`, `fetchById(itemId)`,
  `fetchBySeries(seriesId)`, `upsert(entity)`, `delete(itemId)`, `deleteBySeries(seriesId)`,
  `updateState(...)`, `updateProgress(itemId, bytesDone, bytesTotal, updatedAt)`, `deleteAll()`.
- `content/cache/persistent/api/DownloadQueueRepository.kt`:
  - `enqueueBook(bookId, title, option = AllItemsDownloadOption, currentPosition = 0.0, libraryId,
    libraryType, seriesId = null, seriesTitle = null)` — upsert `QUEUED`, truncate an existing
    ERROR/PAUSED row's attempts.
  - `enqueueSeries(seriesId, seriesTitle, libraryId, libraryType, bookIds, titles: Map<String,
    String>)` — one row per book, all `QUEUED`, `seriesId` set.
  - `pause(itemId)`, `pauseSeries(seriesId)`, `pauseAll()`, `resume(itemId)`,
    `resumeSeries(seriesId)`, `resumeAll()`, `stop(itemId)`, `stopSeries(seriesId)` (cancel + delete
    `.part` + delete row), `remove(itemId)` / `removeSeries(seriesId)` (stop + `dropCache`),
    `retry(itemId)` (state QUEUED, attempts 0).
  - `recoverOnStart()` (`RunningComponent`): `ACTIVE` → `QUEUED`; when network available and any
    `QUEUED` rows exist, start `ContentCachingService`.
  - `bookIdsOfSeries(seriesId)` etc.
- `ContentCachingService` and `CachingModelView` enqueue through `DownloadQueueRepository` so every
  download entry point (single book, chapter selection, remaining, entire series, auto-cache) is
  persisted and pause/resume/delete-capable.

### 10.2 `CachingSessionRegistry` state and control

Add to the registry:

- `paused: MutableSet<String>` (book ids);
- explicit `state` per item: `QUEUED`, `ACTIVE`, `PAUSED`, `ERROR` plus `CacheState`;
- methods: `requestPause(itemId)`, `requestPauseSeries(seriesId)`, `requestResume(itemId)`,
  `requestResumeSeries(seriesId)`, `requestStop(itemId)`, `requestStopSeries(seriesId)`,
  `isPaused(itemId)`, `snapshot(): List<DownloadQueueSnapshot>`;
- persistence callbacks: whenever an item's state changes, the service writes the state, bytes and
  attempts into `download_queue` (inject `DownloadQueueRepository` into `ContentCachingService` and/or
  a `DownloadQueueRecorder`).

`CachingSessionRegistry` stays the in-memory source of truth for the running service; the DB row is
the durable mirror for pause/resume across process death.

Thread-safety: all registry mutations are done in the service's coroutine context or behind a
`synchronized(lock)`; the existing map fields are accessed from multiple coroutines today, so add
synchronization when adding the new state.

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
- `totalFileSize = files.sumOf { it.size ?: 0L }`; if 0 (unknown sizes), fall back to
  `completedFiles / files.size` as the fraction and leave speed/ETA null.
- While copying, accumulate `bytesDone` across all requested files (`skippedFileSize +
downloadedBytes`) and emit `CacheState(CacheStatus.Caching, progress = bytesDone / totalFileSize,
bytesDone = bytesDone, bytesTotal = totalFileSize, bytesPerSecond = meter.bytesPerSecond, etaSeconds
= meter.etaSeconds(remainingBytes))`.
- Emit at most every 500 ms (plus the first and final states) to avoid notification spam and
  recomposition storms.

**Speed meter:** pure class `content/cache/persistent/DownloadSpeedMeter.kt`:
- `fun onBytes(timestampMillis: Long, totalBytesDone: Long)`;
- keeps a sliding window of samples (default 3000 ms);
- `fun bytesPerSecond(): Long` = `(lastBytes - firstBytes) * 1000 / (lastTimestamp - firstTimestamp)`,
  0 when window < 1 sample or non-positive;
- `fun etaSeconds(remainingBytes: Long): Long?` = `(remainingBytes / bytesPerSecond)` when
  `bytesPerSecond > 0`, else null.
- Injectable clock (`() -> Long`) for unit tests.

**Retry and graceful failure:**
- The download client is derived from `provideDownloadClient()` with
  `newBuilder().readTimeout(30, TimeUnit.SECONDS).connectTimeout(20, TimeUnit.SECONDS).build()`
  (stall/lag detection: a stalled stream throws `SocketTimeoutException` after 30 s instead of
  hanging for the 120 s default).
- A `DownloadRetryPolicy` (pure class) defines:
  - max automatic attempts per file: 3;
  - delays: 2000 ms, 5000 ms, 15000 ms (cancellable; pause/stop cancels immediately);
  - transient: `IOException`, `SocketTimeoutException`, `UnknownHostException`, `ConnectException`,
    HTTP 408, 429, 5xx;
  - permanent: HTTP 400, 401, 403, 404 and other 4xx (except 408/429).
- On a transient failure: close the stream/response, keep `.part`, wait the backoff delay (emitting
  `CacheState(CacheStatus.Caching, ..., message = ...)` or keeping last progress so the sheet shows
  "Retrying…"), and retry the same file with Range resume. The service stays foreground.
- After attempts are exhausted: emit `CacheState(CacheStatus.Error, message = "<reason>")`, persist
  `state = ERROR`, `attempts`, `lastError`, continue with the next queued book (a series download
  does not stop because one book failed), and show the error in the notification if nothing else is
  active.
- A manual Retry resets attempts and requeues the item. Network returning does not auto-reset a
  permanent error, but does auto-resume `QUEUED` rows.
- Pause: checked inside the chunk callback (`InputStream.copyTo` extension in
  `common/InputStreamExtension.kt`, which is a suspend function called per buffer); when paused,
  abort with a private `DownloadPausedException`, close the stream, keep `.part`, persist
  `PAUSED` with the last `bytesDone`/`bytesTotal` and emit `CacheState(CacheStatus.Paused, ...)`.
- Stop/delete: cancel the job, delete `.part`; for "remove download" additionally call
  `ContentCachingManager.dropCache(itemId)`.

### 10.4 Service, actions and foreground lifecycle

`ContentCachingService`:

- `onStartCommand` handles:
  - `CACHE_ITEM_ACTION` (existing) — enqueue/start a task;
  - `ACTION_PAUSE_DOWNLOADS` (extra `EXTRA_ITEM_ID` optional) — pause one book or all active;
  - `ACTION_RESUME_DOWNLOADS` (extra `EXTRA_ITEM_ID` optional) — resume one book or all paused;
  - `ACTION_DELETE_DOWNLOADS` (extra `EXTRA_ITEM_ID` optional) — stop one book or the whole active
    queue, delete partial files;
  - `ACTION_RETRY_DOWNLOADS` — reset attempts for errored items and requeue.
- Every action first ensures the service is foreground (`startForegroundWithProgress()`), as the
  service already does, then executes the action, updates the queue DB and refreshes the
  notification.
- Notification `PendingIntent`s use `PendingIntent.getService(context, requestCode,
  Intent(context, ContentCachingService::class.java).setAction(...),
  PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)`. The foreground service is
  kept alive while any row is active, queued or paused so Resume/Delete work from the notification;
  `onTimeout` persists all rows as `PAUSED` (or `QUEUED`) before stopping instead of marking error.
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
- Text = `"<percent>% · <speed>/s · <eta> left"` with:
  - speed formatted by a pure helper (`B/s`, `KB/s`, `MB/s`, `GB/s`, one decimal for MB/GB);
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
  strings, `setOngoing(...)` (true while active; false when only paused/error?), `setOnlyAlertOnce(true)`,
  `setProgress(100, percent, indeterminate)`, `addAction(...)` for each action, and keeps the
  channel id `"caching_channel"`. It throttles `NotificationManager.notify` to at most once per
  500 ms unless the state changed (status/action).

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
- `ContentCachingProgress` remains a `MutableSharedFlow`; to avoid dropping statuses for books not
  yet collected, `CachingModelView` also keeps a map of latest states (`statuses: Map<String,
CacheState>`), exposed via `observeStatus(bookId): StateFlow<CacheState>`.

## 11. Feature 5 — Client-side caching and offline mode

### 11.1 Part A — Disk-backed conditional HTTP cache

- Add an OkHttp `Cache` for API clients: directory `File(context.cacheDir, "http_cache")`, max
  size 64 MB, created once in a Hilt provider (`channel/audiobookshelf/common/api/ApiHttpCache.kt`)
  and passed to `OkHttpClient` construction in `AudioBookShelfApiService.createClients` (raw
  download client gets its own client without cache or shares the connection pool).
- Because the live ABS server returns `ETag` but **no `Cache-Control`**, add a **network
  interceptor** (`ResponseCacheInterceptor`) that, for requests tagged `Cacheable` with a
  successful GET response lacking `Cache-Control`, rewrites the response headers with
  `Cache-Control: private, max-age=<seconds>`:
  - 3600 s for metadata endpoints (libraries, library items pages, book detail, series items,
    authors, stats, narrators, playlists, search);
  - 60 s for the personalized feed and `/api/me` progress.
  - The interceptor must be added via `addNetworkInterceptor` because OkHttp's `CacheInterceptor`
    sits between application and network interceptors: only network-interceptor header changes are
    written into the cache.
- `Cacheable` becomes a small policy holder or stays a marker plus a lookup of the request URL; the
  simplest deterministic approach is a policy function on the request path pattern in
  `ResponseCacheInterceptor` (e.g., `url.encodedPath.endsWith("/personalized")` or
  `url.encodedPath == "/api/me"` → 60 s, else default 3600 s). Both constants live in one object
  with KDoc and are unit tested.
- `OfflineFallbackInterceptor` (application interceptor, added to the same client): for `Cacheable`
  GET requests:
  - if `NetworkService` says no network → rewrite request with
    `Cache-Control: only-if-cached, max-stale=31536000` so OkHttp returns any stored response
    immediately (504 if none);
  - else call `chain.proceed(request)`; on `IOException`, retry once with
    `Cache-Control: only-if-cached, max-stale=31536000` (application interceptors may call
    `proceed` more than once). If the cached retry also fails, rethrow the original exception so
    `SafeApiCall` still maps to `OperationResult.Error(NetworkError)`.
  - This makes offline fallback automatic for every `Cacheable` GET already stored on disk, instead
    of waiting for the 20 s connect timeout.
- Keep the existing in-memory `ConditionalCache` and `ConditionalCacheInterceptor` for same-process
  304 handling; the disk cache makes the body available after process death (OkHttp handles
  `If-None-Match` / 304 and returns the cached 200 body to Retrofit).
- **Invalidation / account scoping:**
  - On logout (`ConnectionSettingsViewModel.logout()`) and after login (`LissenMediaProvider.onPostLogin`)
    call `conditionalCache.invalidateAll()` (existing) **and** `httpCache.evictAll()`.
  - After any outbox action succeeds (progress marks) call `httpCache.evictAll()` (or evict
    personalized + `/api/me` + library URLs) so the refreshed shelf/progress is not stale.
  - Pull-to-refresh on the library screen calls `httpCache.evictAll()` before refreshing (explicit
    refresh bypasses the TTL).
  - The cache directory is in `cacheDir` (excluded from backups by the OS; not in `filesDir`), so no
    metadata leaks to backups.

### 11.2 Part B — Persistent cover cache

- `ShortTermCacheStorageProperties.baseFolder()` uses `context.cacheDir` (app-private) instead of
  `externalCacheDir` when available; keeps `short_term_cache/cover_cache` and
  `short_term_cache/series_cover_cache`.
- Add a size cap of 200 MB total per folder: after writing a cover/group cover, prune the least
  recently modified files until the folder is under the cap. Pure helper
  `content/cache/temporary/CoverCachePruner.kt` with injectable
  `File.lastModified()`/`delete()` for unit tests.
- Keep the existing "Clear thumbnail cache" settings action (`CachedCoverProvider.clearCache()` +
  `GroupCoverProvider.clearCache()`), which now clears the persistent cache too.
- Update `ShortTermCacheStoragePropertiesTest` (it currently mocks `externalCacheDir`); add pruning
  tests.

### 11.3 Part C — Full Room catalogue mirror

**Tables:** `catalog_books`, `catalog_series` (§6.3).

**Mapping (`content/cache/persistent/api/CatalogRepository.kt` + `CatalogBookEntityConverter.kt`):**

- `CatalogBookEntity` fields from `LibraryItem` JSON:
  - `id = item.id`, `title = media.metadata.title`, `subtitle`, `author = authorName`,
    `narrator = narratorName`, `publisher`, `year = publishedYear`, `description`,
    `duration = media.duration ?: 0.0`, `libraryId = item.libraryId`,
    `seriesNames = metadata.seriesName`, `seriesJson` = Moshi JSON of parsed labels
    (`BookSeriesDto(title, sequence, id)`), `seriesId` = series id resolved from `catalog_series`
    by name (nullable), `genresJson` = JSON array of genres, `addedAt = item.addedAt` (if present
    in response), `updatedAt = item.updatedAt` (or `ctimeMs`), `syncedAt = now`.
  - `LibraryItem` model must gain `libraryId: String? = null`, `addedAt: Long? = null`,
    `updatedAt: Long? = null` (currently only `id`, `media`, `collapsedSeries`), and
    `LibraryMetadata` must gain `narratorName`, `genres`, `publishedYear`, `publisher`,
    `description`, and `Media` must gain `duration: Double? = null`. All with defaults so existing
    fixtures/tests compile.
- `CatalogSeriesEntity` fields from collapsed series entries:
  - `id = collapsedSeries.id`, `libraryId = libraryId`, `name = collapsedSeries.name`,
    `author = authorName`, `bookCount = collapsedSeries.numBooks ?: 0`,
    `coverItemIds = JSON(libraryItemIds.orEmpty())`,
    `description = media.metadata.description`.
  - `Book.seriesId`/book → series association: when a collapsed series contains a book, we only
    have `libraryItemIds`; the separate full items response has `seriesName` strings. Resolve
    `seriesId` by matching the first parsed series label name to `catalog_series.name`
    (case-insensitive) for the library. If no match, leave null (the book still appears under
    unsectioned entries and in search).

**Writes:**

1. **Background `CatalogSyncService`** (`@Singleton`, `RunningComponent`, new file
   `content/cache/persistent/CatalogSyncService.kt`):
   - Triggers: `onCreate` when `authenticated && networkAvailable && !forceCache`; after login
     (`onPostLogin`); library pull-to-refresh; on network regaining when the catalogue is stale.
   - Staleness window: 6 hours (`CATALOG_STALE_MS = 6 * 60 * 60 * 1000`), tracked by a
     `lastSyncedAt` value stored in a small `catalog_state` Room table or preferences; skip if
     fresh.
   - Requests (per preferred library, concurrently or sequentially on `Dispatchers.IO`):
     1. `GET /api/libraries/{id}/items?limit=0&page=0&sort=title&desc=0&minified=1&collapseseries=0`
        → replace `catalog_books` for this library (delete rows for the library not present in the
        response; upsert all).
     2. `GET /api/libraries/{id}/items?limit=0&page=0&sort=title&desc=0&minified=1&collapseseries=1`
        → replace `catalog_series` for this library.
     3. `GET /api/me` → upsert `media_progress` for all `mediaProgress` entries with non-null
        `libraryItemId` (keep local newer rows: only overwrite when remote `lastUpdate >= local
        lastUpdate`, except when a local pending `PROGRESS_UPDATE` exists for that book, in which
        case skip the remote value).
   - Failure of any request leaves the previous catalogue untouched and retries on the next trigger
     (never clears good data).
   - Runs in one transaction per library where feasible; does not block the UI.
   - New `MediaChannel`/`LissenMediaProvider` methods: `fetchAllLibraryItems(libraryId)` (limit=0,
     collapseseries=false) and `fetchAllLibrarySeriesCollapsed(libraryId)` (limit=0,
     collapseseries=1). The existing mock ABS server must treat `limit=0` as "all" (real ABS does;
     mock currently slices `items[0:0]` and must be fixed).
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
      `series` string from `seriesNames`.
    - `grouping == SERIES`: query `catalog_series` for the library (ordered by name/author per
      ordering), map to `LibraryEntry.SeriesEntry(id, name, author, bookCount, coverItemIds)`.
    - `grouping == AUTHOR`: group `catalog_books` by first author (`firstOfJoined` semantics),
      map to `LibraryEntry.AuthorEntry(name, name, count)`.
    - `GENRE` / `NARRATOR`: group over `catalog_books.genresJson` / `narrator` (SQL over JSON or
      in-memory grouping after fetching the library's rows; the library has 1943 rows, acceptable
      on IO dispatcher).
    - `PLAYLIST`: not supported from catalogue; returns empty (playlists are downloaded-only, as
      today).
  - `searchBooks(libraryId, query, limit)`: `LIKE` on title/author/seriesNames (same SQL pattern
    as `SearchRequestBuilder`), ordered like the existing search.
  - `fetchSeries(seriesId, seriesName)`: series row + books where `seriesId = ?` sorted by
    sequence in code, plus `media_progress` map.
  - `fetchSeriesInProgress(libraryId)`: used by local continue listening (§8.4).
  - `fetchMediaProgress(bookIds)`: map from `media_progress`.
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

- On logout and on login (`onPostLogin`), clear `catalog_books`, `catalog_series` and
  `pending_actions` (like offline sessions today), and evict the HTTP cache. Library metadata is
  not personal, but book visibility can be permission-scoped, so clearing avoids showing another
  account's catalogue.

### 11.4 Instant series page and refresh interactions

- `SeriesViewModel` state machine:
  1. read `CatalogRepository.fetchSeries(seriesId, seriesName)` → render immediately if non-empty;
  2. if `!forceCache` and network available: fetch from server, upsert catalogue, merge remote +
     local progress, render;
  3. on failure keep catalogue data (and show an offline/error indicator if no data at all).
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
| Outbox repository | `content/outbox/PendingActionRepositoryTest.kt` (new) | progress coalescing per book; bookmark create/delete coalescing; offline session accumulation via `accumulateOfflineSession`; clear all |
| Outbox processor | `content/outbox/PendingActionProcessorTest.kt` (new) | batch progress upload and delete rows; single fallback; bookmark handlers update local rows; offline session batching/drop; transient error increments attempts and schedules backoff; permanent error stops auto loop; network reconnect drains; logout clears; optimistic local `media_progress` update; playing-book action pauses/seeks/restarts |
| Offline session repository | `content/cache/persistent/api/OfflineSessionRepositoryTest.kt` (rewrite) | record accumulates by session id, fetch/drop/dropAll against outbox table (DAO mocked) |
| Bookmark provider | `content/cache/temporary/CachedBookmarkProviderTest.kt` (update) | create/drop write pending rows and enqueue outbox, no direct network uploads; fetch reconciles remote while preserving pending rows |
| Speed/ETA | `content/cache/persistent/DownloadSpeedMeterTest.kt` (new) | first sample 0 B/s; window trimming; constant speed; ETA null at 0 speed; unknown remaining |
| Retry policy | `content/cache/persistent/DownloadRetryPolicyTest.kt` (new) | transient vs permanent classification, backoff 2/5/15 s, attempts cap |
| Download resume | `content/cache/persistent/ContentCachingIntegrationTest.kt` (extend) | `Range` header sent when `.part` exists; 206 appends and completes; 200 truncates and completes; 416 deletes and retries once; transient 500 retried then succeeds; 404 fails without retry; read timeout retried; pause keeps `.part` and emits Paused; resume completes; stop/delete removes `.part`; unknown file sizes fall back to file-count fraction; speed/ETA fields emitted |
| Download manager | `content/cache/persistent/ContentCachingManagerTest.kt` (extend) | pause flag aborts cleanly; delete removes files/part; progress includes bytesDone/bytesTotal |
| Registry | `content/cache/persistent/CachingSessionRegistryTest.kt` (extend) | pause/resume/stop per item and per series; paused items not in progress; snapshot includes states; stale job settle |
| CachingModelView | `viewmodel/CachingModelViewTest.kt` (extend) | enqueue persists queue row; pause/resume/stop/remove; cacheSeries by ids fetches books and enqueues unfinished only; status seeded from DB |
| Notification formatting | `content/cache/persistent/DownloadNotificationContentTest.kt` (new) | percent, speed formatting (B/KB/MB/GB), ETA formatting, active/paused/error states, series queue "2 of 8", actions Pause/Resume/Retry/Delete |
| HTTP cache policy | `channel/audiobookshelf/common/api/ApiCachePolicyTest.kt` (new) | metadata path TTL 3600, personalized/`/api/me` TTL 60; no Cache-Control rewrite for non-Cacheable requests |
| HTTP cache integration | `channel/audiobookshelf/common/api/HttpCacheIntegrationTest.kt` (new, MockWebServer) | second GET served from disk cache without network; 304 revalidation returns body; offline fallback with `only-if-cached` serves stale; missing entry → NetworkError; evictAll forces network; Authorization/account switch after clear does not leak |
| Conditional cache | existing `ConditionalCacheTest`, `ConditionalCacheIntegrationTest`, `SafeApiCallTest` | must stay green |
| Cover cache | `content/cache/temporary/CoverCachePrunerTest.kt` (new), `ShortTermCacheStoragePropertiesTest.kt` (update) | 200 MB cap evicts oldest first; files under cap untouched; path under cacheDir |
| Catalogue mapping | `content/cache/persistent/converter/CatalogBookEntityConverterTest.kt` (new) | mapping from list item and detailed item; series label parsing; genres JSON; duration fallback; seriesId resolution |
| Catalogue sync | `content/cache/persistent/CatalogSyncServiceTest.kt` (new, mocks) | requests limit=0 items + collapsed series + /api/me; replaces rows; stale window; failure leaves existing data; logout clears; pending progress not overwritten by stale remote |
| Series in progress | `content/cache/persistent/api/CatalogRepositoryTest.kt` (instrumented, Room in-memory) | CURRENT/NEXT selection, ordering by lastUpdate, max 10, finished-only series excluded |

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
| `content/cache/persistent/LocalCacheStorageMigrationTest.kt` (extend) | v26 → v27 migration: creates 4 tables/indices; copies offline sessions and pending bookmarks into `pending_actions`; drops `offline_playback_session`; downloaded books and media_progress preserved |
| `content/cache/persistent/api/CatalogRepositoryTest.kt` (new) | Room in-memory: catalogue paging NONE/SERIES/AUTHOR, hide-completed, search, series fetch, series-in-progress |
| `content/cache/persistent/api/DownloadQueueRepositoryTest.kt` (new) | Room in-memory: enqueue/pause/resume/stop/remove, series grouping, recovery ACTIVE→QUEUED |

### 12.3 Mock ABS server changes (`scripts/mock_abs_server.py`)

Needed so emulator E2E covers the new features deterministically:

- `/api/libraries/{id}/items`:
  - support `limit=0` as "all" (parity with real ABS);
  - support `filter=series.<base64(seriesId)>` (return that series' books, sorted by `sequence` when
    `sort=sequence`);
  - return `seriesName` for all books (already present in `book_to_library_item`).
- `/api/libraries/{id}/personalized`:
  - `LabelContinueListening`: include `seriesName` in metadata for series books; include at least
    one standalone book so the series row is demonstrably filtered;
  - add a `LabelContinueSeries` shelf with one entity whose `metadata.series = {id, name, sequence}`
    and `metadata.seriesName = ""`, so both `CURRENT` and `NEXT` series cards appear;
  - keep the existing shelf ids/behaviour for old tests.
- `PATCH /api/me/progress/batch/update` (the mock's existing regex only matches single
  `/api/me/progress/{id}`), handling an array of payloads.
- `PATCH /api/me/progress/{itemId}`: ensure `isFinished = false` resets `currentTime = 0` like real
  ABS (currently sets only given fields).
- Download behaviour hooks for tests: optional query/env or `/__download` control to throttle bytes
  or inject failures (e.g. env var `MOCK_ABS_DOWNLOAD_DELAY_MS`, `MOCK_ABS_DOWNLOAD_FAIL_ONCE`) so
  pause/resume/retry can be exercised on the emulator; the mock already serves Range requests and
  `Accept-Ranges: bytes`.
- `/__reset` resets queue/progress state.
- `scripts/mock_abs_server.py --selftest` must keep passing (Stage 5 of `pr_check.sh`).

### 12.4 Emulator E2E against the mock ABS server

- Extend the mock-server-backed Compose E2E classes:
  - `ui/LinkedSearchE2ETest` (or new `ui/SeriesE2ETest`): library → open a book in series → wait for player → series link on player screen → series screen lists the series books with sequence order → tap a book opens player → back to series → long-press a book → mark completed → row state changes, server progress reflects it after outbox drain; long-press series → download entire series → progress appears, pause/resume from sheet, remove downloads.
  - `ui/ContinueListeningE2ETest` (new): with mock personalized feed containing in-progress series book + continue-series next book + standalone book, library top shows "Books in progress" and "Series in progress" sections; tapping a series card opens the in-progress/next book; long-press opens the correct sheet.
  - `ui/DownloadNotificationE2ETest` (new, instrumentation/service test or UiAutomator): start a download, verify notification text contains percent/speed/ETA via `NotificationManager` / UiAutomator; pause from notification and verify progress stops; resume and verify completion; delete from notification removes files.
- Update `minifiedTest` `LibraryFlowE2ETest` as needed; the existing `library_groupingBySeries_appliedAndReverted` flow must keep passing.
- Add the new classes to `COMPOSE_CLASSES` / `MINIFIED_CORE_CLASSES` in `scripts/ui_emulator_check.sh` and the expected minimum test count (`UI_MIN_TESTS`) if needed.

### 12.5 Real ABS server emulator verification

Because the user asked for real emulator connections to the real ABS server where needed:

1. Boot an AVD with the hermetic toolchain (`source env/activate-env.sh`, `AVD lissen-smart-ui-34-5584`), headless KVM.
2. Install the debug APK.
3. Log in to `http://10.0.2.2:13378` with the test account credentials supplied at run time (never committed).
4. Verify manually/through instrumentation against the real collection (read-only flows first):
   - Library loads all series (By Series grouping), cover/list pages render.
   - Open a series book (e.g. from the real library) → Listening now shows the series link → Series screen lists all books in order (including decimals/leading zeros/ranges) with progress, using a real series with 20+ books.
   - Info sheet series link also opens the Series screen.
   - Continue listening shows Books in progress and Series in progress; in-progress series with real progress appears; a series with finished book and next unread appears.
   - Long-press a book/series (on a non-destructive item or using the dedicated test account) → mark completed/new → confirm both app and ABS server progress changed (then revert if the account is a real user account; use test account for mutations).
   - Download a book/series → pause/resume/delete; verify notification speed/ETA/%.
   - Kill app, disable airplane/network, reopen: cached library/series metadata still renders (catalogue + HTTP cache), downloaded books playable.
   - Capture logcat + screenshots as evidence.
5. Run the real-server verification on the `emulator` account if credentials are provided; never modify the primary user's listening progress.

### 12.6 Gates and commands

- Fast loop: `./gradlew lintKotlin :app:testDebugUnitTest --tests "org.grakovne.lissen.<area>.*"`
- Full gate on final code: `bash scripts/pr_check.sh` (all 7 stages) + visual audit of
  `build/ui-audit/screenshots/*.png`.
- `docs/e2e-test-plan.md` and `docs/minified-e2e-business-cases.md` updated with the new flows.

## 13. Implementation order (one PR, seven phases)

1. **Phase 0 — Foundations:** Room v27 tables/migration + entity/DAO/repository skeletons;
   `SeriesOrdering`/`SeriesLabels`; `CacheState`/`CacheStatus` extensions; mock ABS server updates
   (including limit=0, series filter, personalized series fields, batch progress, download hooks);
   export `27.json`.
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
| ABS personalized feed shape differs across server versions (e.g. `metadata.series` absent or array) | Custom Moshi adapter accepting object/array/null; fallback to parsed `seriesName`; verify against real 2.37.1; unit tests for both shapes |
| OkHttp cache headers: ABS sends no `Cache-Control` | Network interceptor injects `Cache-Control`; verified that network interceptors write to cache; integration test with MockWebServer asserting zero network hits on second call |
| OkHttp cache not keyed by Authorization | Evict all on login/logout/account switch; documented + tested |
| Stale personalized feed after mark action | Action handler evicts HTTP cache + `ProgressChangeNotifier` refreshes screens; local optimistic `media_progress` wins by `lastUpdate` until remote returns newer |
| Race between playback sync and manual mark on the playing book | Suspend sync and seek to 0 before enqueueing; outbox updates server; on next play, sync resumes from 0 |
| Pause during blocking socket read | InputStream copy callback is a suspend checker; read timeout 30 s bounds worst-case wait; `.part` preserved so resume completes from last bytes |
| Server ignores Range | 200 response truncates `.part` and writes from 0; 416 deletes and retries once; completed files are always skipped |
| Room migration data loss | Transactional migration; `LocalCacheStorageMigrationTest` v26→v27 copies offline sessions and pending bookmarks and asserts old data intact; exported schema 27.json |
| Catalogue sync overwrites fresh local progress | Pending progress actions are skipped in remote upsert; otherwise latest `lastUpdate` wins |
| Disk usage growth | HTTP cache capped at 64 MB; cover cache capped at 200 MB with LRU pruning; catalogue is 265 series + 1943 books (~ a few MB) |
| Notification rate limiting | Progress and notification updates throttled to 500 ms; `setOnlyAlertOnce(true)` |
| Foreground service timeout (Android 15+) | `onTimeout` persists queue rows as paused/queued before stopping; resume recovers |
| Existing tests break due to changed behavior | Each phase updates relevant tests with explicit new expectations; `pr_check.sh` all 7 stages required on final code |

## 15. What is left to the builder

- Exact Kotlin file/class naming that follows local conventions (the paths above are the intended
  ones).
- Layout/spacing details of the new rows/sheets and the exact notification icon/strings beyond
  those listed.
- The precise Moshi adapter implementation for `PersonalizedFeedSeriesResponse` (qualifier vs
  custom adapter) and the exact SQL for catalogue paging, as long as the behaviors and test cases
  above hold.
- Choosing between keeping `ConditionalCacheInterceptor` alongside the OkHttp cache or collapsing
  them, provided the unit/integration test matrix passes.
- Any additional strings needed for states not listed (add English defaults to
  `values/strings.xml`).

## 16. Open questions for the human partner at handover

None blocking. The designer's calls in §4 are the items to confirm while reviewing.
