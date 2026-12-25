package org.grakovne.lissen.ui.screens.settings.advanced.cache

import android.view.View
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import coil3.ImageLoader
import coil3.request.ImageRequest
import kotlinx.coroutines.launch
import org.grakovne.lissen.R
import org.grakovne.lissen.common.withHaptic
import org.grakovne.lissen.content.cache.persistent.CacheState
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.DownloadQueueItem
import org.grakovne.lissen.domain.DownloadQueueState
import org.grakovne.lissen.domain.PlayingChapter
import org.grakovne.lissen.ui.components.AsyncShimmeringImage
import org.grakovne.lissen.ui.components.BookCoverKey
import org.grakovne.lissen.ui.components.ImageFetcher.Companion.LocalOnlyKey
import org.grakovne.lissen.ui.components.withScrollbar
import org.grakovne.lissen.ui.extensions.withMinimumTime
import org.grakovne.lissen.ui.screens.player.composable.formatDownloadStatusText
import org.grakovne.lissen.ui.screens.settings.composable.SettingsTopAppBar
import org.grakovne.lissen.viewmodel.CachingModelView
import org.grakovne.lissen.viewmodel.PlayerViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CachedItemsSettingsScreen(
  onBack: () -> Unit,
  imageLoader: ImageLoader,
  viewModel: CachingModelView = hiltViewModel(),
  playerViewModel: PlayerViewModel = hiltViewModel(),
) {
  val view: View = LocalView.current
  val scope = rememberCoroutineScope()

  var pullRefreshing by remember { mutableStateOf(false) }
  val cachedItems = viewModel.libraryPager.collectAsLazyPagingItems()
  val downloadQueue by viewModel.downloadQueue.collectAsState()

  var previousQueueIds by remember { mutableStateOf<Set<String>>(emptySet()) }
  LaunchedEffect(downloadQueue) {
    val currentIds = downloadQueue.mapTo(mutableSetOf()) { it.itemId }
    if (previousQueueIds.any { it !in currentIds }) {
      cachedItems.refresh()
    }
    previousQueueIds = currentIds
  }

  fun refreshContent(showPullRefreshing: Boolean) {
    scope.launch {
      if (showPullRefreshing) {
        pullRefreshing = true
      }

      val minimumTime =
        when (showPullRefreshing) {
          true -> 500L
          false -> 0L
        }

      withMinimumTime(minimumTime) {
        cachedItems.refresh()
      }

      pullRefreshing = false
    }
  }

  val pullRefreshState = rememberPullToRefreshState()

  Scaffold(
    topBar = {
      SettingsTopAppBar(
        title = stringResource(R.string.settings_screen_cached_items_title),
        onBack = onBack,
      )
    },
  ) { innerPadding ->
    Box(
      modifier =
        Modifier
          .padding(innerPadding)
          .testTag("libraryScreen")
          .pullToRefresh(
            isRefreshing = pullRefreshing,
            state = pullRefreshState,
            onRefresh = { withHaptic(view) { refreshContent(showPullRefreshing = true) } },
          ).fillMaxSize(),
    ) {
      when (cachedItems.itemCount == 0 && downloadQueue.isEmpty()) {
        true -> {
          CachedItemsFallbackComposable()
        }

        false -> {
          CachedItemsComposable(
            downloadQueue = downloadQueue,
            cachedItems = cachedItems,
            imageLoader = imageLoader,
            viewModel = viewModel,
            playerViewModel = playerViewModel,
            onItemRemoved = { refreshContent(showPullRefreshing = false) },
          )
        }
      }

      PullToRefreshDefaults.Indicator(
        isRefreshing = pullRefreshing,
        state = pullRefreshState,
        containerColor = colorScheme.surfaceContainer,
        color = colorScheme.primary,
        modifier = Modifier.align(Alignment.TopCenter),
      )
    }
  }
}

@Composable
private fun CachedItemsComposable(
  downloadQueue: List<DownloadQueueItem>,
  cachedItems: LazyPagingItems<DetailedItem>,
  imageLoader: ImageLoader,
  viewModel: CachingModelView,
  playerViewModel: PlayerViewModel,
  onItemRemoved: () -> Unit,
) {
  val state = rememberLazyListState()
  val itemsCount by viewModel.totalCount.collectAsState()
  val downloadStatuses by viewModel.downloadStatuses.collectAsState()
  val isForceCache by viewModel.forceCache.collectAsState(initial = viewModel.localCacheUsing())
  val queuedItemIds = remember(downloadQueue) { downloadQueue.map { it.itemId }.toSet() }

  val showScrollbar by remember {
    derivedStateOf {
      val scrolledDown = state.firstVisibleItemIndex > 0 || state.firstVisibleItemScrollOffset > 0
      state.isScrollInProgress && scrolledDown
    }
  }

  val scrollbarAlpha by animateFloatAsState(
    targetValue = if (showScrollbar) 1f else 0f,
    animationSpec = tween(durationMillis = 300),
  )

  LazyColumn(
    state = state,
    modifier =
      Modifier
        .withScrollbar(
          state = state,
          color = colorScheme.onBackground.copy(alpha = scrollbarAlpha),
          totalItems = itemsCount + downloadQueue.size,
        ).fillMaxSize(),
  ) {
    items(items = downloadQueue, key = { item -> "queued_item_${item.itemId}" }) { queueItem ->
      val coordinatorState = downloadStatuses[queueItem.itemId]
      val effectiveState =
        when {
          coordinatorState != null && coordinatorState.status !is CacheStatus.Idle -> coordinatorState
          else -> queueItem.toCacheState()
        }

      QueuedDownloadItemComposable(
        item = queueItem,
        downloadState = effectiveState,
        isForceCache = isForceCache,
        imageLoader = imageLoader,
        viewModel = viewModel,
      )
    }

    val hasVisibleCachedItems =
      (0 until cachedItems.itemCount).any { index ->
        val cachedId = cachedItems.peek(index)?.id
        cachedId == null || cachedId !in queuedItemIds
      }
    if (downloadQueue.isNotEmpty() && hasVisibleCachedItems) {
      item(key = "queued_cached_divider") {
        HorizontalDivider(
          color = colorScheme.outlineVariant.copy(alpha = 0.5f),
          modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
      }
    }

    items(count = cachedItems.itemCount, key = { index -> cachedItems[index]?.id ?: "cached_library_item_$index" }) {
      val item = cachedItems[it] ?: return@items
      if (item.id in queuedItemIds) return@items
      CachedItemComposable(
        book = item,
        downloadState = downloadStatuses[item.id] ?: CacheState(CacheStatus.Idle),
        isForceCache = isForceCache,
        imageLoader = imageLoader,
        viewModel = viewModel,
        playerViewModel = playerViewModel,
        onItemRemoved = onItemRemoved,
      )
    }
  }
}

@Composable
private fun QueuedDownloadItemComposable(
  item: DownloadQueueItem,
  downloadState: CacheState,
  isForceCache: Boolean,
  imageLoader: ImageLoader,
  viewModel: CachingModelView,
) {
  val context = LocalContext.current
  val imageRequest =
    remember(item.itemId) {
      ImageRequest
        .Builder(context)
        .data(BookCoverKey(item.itemId))
        .build()
    }

  val isActivelyTransferring =
    downloadState.status is CacheStatus.Caching && item.state == DownloadQueueState.ACTIVE

  Row(
    modifier =
      Modifier
        .fillMaxWidth()
        .testTag("queuedItem_${item.itemId}")
        .padding(horizontal = 16.dp, vertical = 8.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    AsyncShimmeringImage(
      imageRequest = imageRequest,
      imageLoader = imageLoader,
      contentDescription = null,
      contentScale = ContentScale.FillBounds,
      modifier =
        Modifier
          .size(thumbnailSize)
          .aspectRatio(1f)
          .clip(RoundedCornerShape(4.dp)),
      error = painterResource(R.drawable.cover_fallback),
    )

    Spacer(Modifier.width(spacing))

    Column(modifier = Modifier.weight(1f)) {
      Text(
        text = item.title,
        style =
          typography.bodyMedium.copy(
            fontWeight = FontWeight.SemiBold,
            color = colorScheme.onBackground,
          ),
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )

      item.seriesTitle
        ?.takeIf { it.isNotBlank() }
        ?.let { seriesTitle ->
          Text(
            modifier = Modifier.padding(vertical = 2.dp),
            text = seriesTitle,
            style =
              typography.bodyMedium.copy(
                color = colorScheme.onBackground.copy(alpha = 0.6f),
              ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }

      Text(
        text = formatDownloadStatusText(downloadState),
        style =
          typography.bodySmall.copy(
            color =
              when (downloadState.status) {
                is CacheStatus.Error -> colorScheme.error
                is CacheStatus.Caching -> colorScheme.primary
                else -> colorScheme.onBackground.copy(alpha = 0.7f)
              },
          ),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.testTag("queuedItemStatus_${item.itemId}"),
      )
    }

    Spacer(Modifier.width(8.dp))

    when (downloadState.status) {
      is CacheStatus.Caching -> {
        if (isActivelyTransferring) {
          IconButton(
            onClick = { viewModel.pause(item.itemId) },
            modifier = Modifier.testTag("queuedItemPause_${item.itemId}"),
          ) {
            Icon(
              imageVector = Icons.Outlined.Pause,
              contentDescription = stringResource(R.string.action_pause_download),
              tint = colorScheme.onSurface,
            )
          }
        }
      }

      is CacheStatus.Paused -> {
        IconButton(
          onClick = { viewModel.resume(item.itemId) },
          enabled = isForceCache.not(),
          modifier = Modifier.testTag("queuedItemResume_${item.itemId}"),
        ) {
          Icon(
            imageVector = Icons.Outlined.PlayArrow,
            contentDescription = stringResource(R.string.action_resume_download),
          )
        }
      }

      is CacheStatus.Error -> {
        IconButton(
          onClick = { viewModel.retry(item.itemId) },
          enabled = isForceCache.not(),
          modifier = Modifier.testTag("queuedItemRetry_${item.itemId}"),
        ) {
          Icon(
            imageVector = Icons.Outlined.Refresh,
            contentDescription = stringResource(R.string.action_retry_download),
          )
        }
      }

      is CacheStatus.Completed, is CacheStatus.Idle -> {}
    }

    IconButton(
      onClick = { viewModel.stop(item.itemId) },
      modifier = Modifier.testTag("queuedItemStop_${item.itemId}"),
    ) {
      Icon(
        imageVector = Icons.Outlined.Delete,
        contentDescription = stringResource(R.string.action_stop_download),
        tint = colorScheme.onSurface,
      )
    }
  }
}

private fun DownloadQueueItem.toCacheState(): CacheState =
  when (state) {
    DownloadQueueState.QUEUED,
    DownloadQueueState.ACTIVE,
    -> {
      CacheState(
        status = CacheStatus.Caching,
        progress = progress,
        bytesDone = bytesDone,
        bytesTotal = bytesTotal,
      )
    }

    DownloadQueueState.PAUSED -> {
      CacheState(
        status = CacheStatus.Paused,
        progress = progress,
        bytesDone = bytesDone,
        bytesTotal = bytesTotal,
      )
    }

    DownloadQueueState.ERROR -> {
      CacheState(
        status = CacheStatus.Error,
        progress = progress,
        bytesDone = bytesDone,
        bytesTotal = bytesTotal,
        message = lastError,
      )
    }
  }

@Composable
private fun CachedItemComposable(
  book: DetailedItem,
  downloadState: CacheState,
  isForceCache: Boolean,
  imageLoader: ImageLoader,
  viewModel: CachingModelView,
  playerViewModel: PlayerViewModel,
  onItemRemoved: () -> Unit,
) {
  val scope = rememberCoroutineScope()
  val context = LocalContext.current
  var expanded by remember { mutableStateOf(false) }

  val imageRequest =
    remember(book.id) {
      ImageRequest
        .Builder(context)
        .data(BookCoverKey(book.id))
        .apply { extras[LocalOnlyKey] = true }
        .build()
    }

  Column(
    modifier =
      Modifier
        .fillMaxWidth()
        .semantics(mergeDescendants = true) {}
        .clickable(role = Role.Button) { expanded = expanded.not() }
        .padding(horizontal = 16.dp, vertical = 8.dp),
  ) {
    Column {
      Row(verticalAlignment = Alignment.CenterVertically) {
        AsyncShimmeringImage(
          imageRequest = imageRequest,
          imageLoader = imageLoader,
          contentDescription = null,
          contentScale = ContentScale.FillBounds,
          modifier =
            Modifier
              .size(64.dp)
              .aspectRatio(1f)
              .clip(RoundedCornerShape(4.dp)),
          error = painterResource(R.drawable.cover_fallback),
        )

        Spacer(Modifier.width(spacing))

        Column(modifier = Modifier.weight(1f)) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              text = book.title,
              style =
                typography.bodyMedium.copy(
                  fontWeight = FontWeight.SemiBold,
                  color = colorScheme.onBackground,
                ),
              maxLines = 2,
              overflow = TextOverflow.Ellipsis,
              modifier = Modifier.weight(1f, fill = false),
            )

            Spacer(Modifier.width(4.dp))

            Icon(
              imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
              contentDescription = null,
              modifier = Modifier.size(18.dp),
              tint = colorScheme.onBackground,
            )
          }

          book
            .author
            ?.takeIf { it.isNotBlank() }
            ?.let {
              Text(
                modifier = Modifier.padding(vertical = 2.dp),
                text = it,
                style =
                  typography.bodyMedium.copy(
                    color = colorScheme.onBackground.copy(alpha = 0.6f),
                  ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }

          if (
            downloadState.status is CacheStatus.Caching ||
            downloadState.status is CacheStatus.Paused ||
            downloadState.status is CacheStatus.Error
          ) {
            Text(
              text = formatDownloadStatusText(downloadState),
              style =
                typography.bodySmall.copy(
                  color =
                    when (downloadState.status) {
                      is CacheStatus.Error -> colorScheme.error
                      is CacheStatus.Caching -> colorScheme.primary
                      else -> colorScheme.onBackground.copy(alpha = 0.7f)
                    },
                ),
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              modifier = Modifier.testTag("cachedItemStatus_${book.id}"),
            )
          }
        }

        Spacer(Modifier.width(8.dp))

        when (downloadState.status) {
          is CacheStatus.Caching -> {
            IconButton(
              onClick = { viewModel.pause(book.id) },
              modifier = Modifier.testTag("cachedItemPause_${book.id}"),
            ) {
              Icon(
                imageVector = Icons.Outlined.Pause,
                contentDescription = stringResource(R.string.action_pause_download),
                tint = colorScheme.onSurface,
              )
            }
          }

          is CacheStatus.Paused -> {
            IconButton(
              onClick = { viewModel.resume(book.id) },
              enabled = isForceCache.not(),
              modifier = Modifier.testTag("cachedItemResume_${book.id}"),
            ) {
              Icon(
                imageVector = Icons.Outlined.PlayArrow,
                contentDescription = stringResource(R.string.action_resume_download),
              )
            }
          }

          is CacheStatus.Error -> {
            IconButton(
              onClick = { viewModel.retry(book.id) },
              enabled = isForceCache.not(),
              modifier = Modifier.testTag("cachedItemRetry_${book.id}"),
            ) {
              Icon(
                imageVector = Icons.Outlined.Refresh,
                contentDescription = stringResource(R.string.action_retry_download),
              )
            }
          }

          is CacheStatus.Completed, is CacheStatus.Idle -> {}
        }

        IconButton(onClick = {
          scope
            .launch {
              dropCache(
                item = book,
                cachingModelView = viewModel,
                playerViewModel = playerViewModel,
              )

              onItemRemoved()
            }
        }) {
          Icon(
            imageVector = Icons.Outlined.Delete,
            contentDescription = null,
            tint = colorScheme.onSurface,
          )
        }
      }

      if (expanded) {
        CachedItemChapterComposable(book, onItemRemoved, viewModel, playerViewModel)
      }
    }
  }
}

@Composable
private fun CachedItemChapterComposable(
  item: DetailedItem,
  onItemRemoved: () -> Unit,
  viewModel: CachingModelView,
  playerViewModel: PlayerViewModel,
) {
  val scope = rememberCoroutineScope()

  Spacer(modifier = Modifier.height(spacing))

  val availableChapters =
    item
      .chapters
      .filter { it.available }

  availableChapters.forEachIndexed { index, chapter ->
    key(chapter.id) {
      Row(
        modifier =
          Modifier
            .fillMaxWidth()
            .padding(vertical = spacing / 2)
            .padding(start = chapterIndent),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text(text = chapter.title, style = typography.bodyMedium)
        }

        Box(
          modifier =
            Modifier
              .size(48.dp)
              .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {
                  scope.launch {
                    dropCache(
                      item = item,
                      chapter = chapter,
                      cachingModelView = viewModel,
                      playerViewModel = playerViewModel,
                    )
                    onItemRemoved()
                  }
                },
              ),
          contentAlignment = Alignment.Center,
        ) {
          Icon(
            imageVector = Icons.Outlined.Delete,
            contentDescription = null,
            tint = colorScheme.onSurface,
            modifier = Modifier.size(24.dp),
          )
        }
      }

      if (index < availableChapters.lastIndex) {
        HorizontalDivider(
          thickness = 1.dp,
          modifier =
            Modifier.padding(
              start = chapterIndent,
              end = spacing,
            ),
        )
      }
    }
  }
}

private suspend fun dropCache(
  item: DetailedItem,
  chapter: PlayingChapter,
  cachingModelView: CachingModelView,
  playerViewModel: PlayerViewModel,
) {
  playerViewModel.book.value?.let { playingBook ->
    if (playingBook.id == item.id) {
      playerViewModel.clearPlayingBook()
    }
  }

  val isLatestChapter =
    item
      .chapters
      .filter { it.available }
      .let { it - chapter }
      .isEmpty()

  when (isLatestChapter) {
    true -> dropCache(item, cachingModelView, playerViewModel)
    false -> cachingModelView.dropCache(item, chapter)
  }
}

private suspend fun dropCache(
  item: DetailedItem,
  cachingModelView: CachingModelView,
  playerViewModel: PlayerViewModel,
) {
  playerViewModel.book.value?.let { playingBook ->
    if (playingBook.id == item.id) {
      playerViewModel.clearPlayingBook()
    }
  }

  cachingModelView.remove(item.id)
}

private val thumbnailSize = 64.dp
private val spacing = 16.dp
private val chapterIndent = thumbnailSize + spacing
