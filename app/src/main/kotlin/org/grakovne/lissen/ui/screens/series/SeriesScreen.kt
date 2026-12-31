package org.grakovne.lissen.ui.screens.series

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import coil3.ImageLoader
import org.grakovne.lissen.R
import org.grakovne.lissen.domain.Book
import org.grakovne.lissen.domain.BookActionState
import org.grakovne.lissen.domain.BookActionTarget
import org.grakovne.lissen.domain.BookProgressState
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.SeriesActionTarget
import org.grakovne.lissen.ui.navigation.AppNavigationService
import org.grakovne.lissen.ui.navigation.seriesRoute
import org.grakovne.lissen.ui.screens.common.BookActionSheet
import org.grakovne.lissen.ui.screens.common.SeriesActionSheet
import org.grakovne.lissen.ui.screens.series.composables.SeriesBookRowComposable
import org.grakovne.lissen.ui.screens.series.composables.SeriesHeaderComposable
import org.grakovne.lissen.viewmodel.ContentActionsViewModel

@Composable
fun SeriesScreen(
  navController: AppNavigationService,
  imageLoader: ImageLoader,
  seriesId: String,
  seriesName: String,
  libraryId: String?,
  libraryType: LibraryType?,
  viewModel: SeriesViewModel = hiltViewModel(),
  actionsViewModel: ContentActionsViewModel = hiltViewModel(),
) {
  BackHandler {
    navController.goBackOrShowLibrary()
  }

  LaunchedEffect(seriesId, seriesName, libraryId, libraryType) {
    viewModel.open(seriesId, seriesName, libraryId, libraryType)
  }

  val lifecycleOwner = LocalLifecycleOwner.current
  var hasResumedOnce by remember(seriesId, libraryId, libraryType) { mutableStateOf(false) }
  DisposableEffect(lifecycleOwner, seriesId, libraryId, libraryType) {
    val observer =
      LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_RESUME) {
          if (hasResumedOnce) {
            viewModel.refresh()
          } else {
            hasResumedOnce = true
          }
        }
      }
    lifecycleOwner.lifecycle.addObserver(observer)
    onDispose {
      lifecycleOwner.lifecycle.removeObserver(observer)
    }
  }

  val state by viewModel.state.collectAsState()
  val isForceCache by actionsViewModel.isForceCache.collectAsState()

  var bookActionTarget by remember { mutableStateOf<BookActionTarget?>(null) }
  var seriesActionTarget by remember { mutableStateOf<SeriesActionTarget?>(null) }

  val resolvedTitle = state.title.takeIf { it.isNotBlank() } ?: seriesName
  val openSeriesActions = {
    seriesActionTarget =
      SeriesActionTarget(
        seriesId = seriesId,
        seriesName = resolvedTitle,
        libraryId = libraryId,
        libraryType = libraryType,
        bookIds = if (state.loading) emptyList() else state.books.map { it.book.id },
      )
  }

  SeriesScreenContent(
    state = state,
    imageLoader = imageLoader,
    onBack = navController::goBackOrShowLibrary,
    onRetry = viewModel::refresh,
    onBookClick = { book ->
      navController.showPlayerFromSeries(
        seriesRoute = seriesRoute(seriesId, resolvedTitle, libraryId, libraryType),
        bookId = book.id,
        bookTitle = book.title,
        bookSubtitle = book.subtitle,
      )
    },
    onBookLongClick = { book ->
      val sequence = state.books.find { it.book.id == book.id }?.sequence
      bookActionTarget =
        BookActionTarget(
          bookId = book.id,
          title = book.title,
          author = book.author,
          libraryId = libraryId,
          libraryType = libraryType,
          seriesId = seriesId,
          seriesName = resolvedTitle,
          seriesSequence = sequence,
        )
    },
    onSeriesLongClick = openSeriesActions,
    onSeriesActionsClick = openSeriesActions,
    seriesId = seriesId,
  )

  bookActionTarget?.let { target ->
    key(target.bookId) {
      val initialBookState = remember(target.bookId) { initialBookActionState(state.books, target.bookId) }
      val bookState by
        remember(target.bookId, actionsViewModel) { actionsViewModel.observeBookState(target.bookId) }
          .collectAsState(initial = initialBookState)

      BookActionSheet(
        target = target,
        state = bookState,
        isForceCache = isForceCache,
        onDismissRequest = { bookActionTarget = null },
        onMarkCompleted = { actionsViewModel.markBookCompleted(target) },
        onMarkNew = { actionsViewModel.markBookNew(target) },
        onDownload = { actionsViewModel.downloadBook(target) },
        onPauseDownload = { actionsViewModel.pauseDownload(target) },
        onResumeDownload = { actionsViewModel.resumeDownload(target) },
        onStopDownload = { actionsViewModel.stopDownload(target) },
        onRemoveDownload = { actionsViewModel.removeDownload(target) },
        onRetryDownload = { actionsViewModel.retryDownload(target) },
        onOpenSeries = null,
        onRetrySync = actionsViewModel::retrySync,
      )
    }
  }

  seriesActionTarget?.let { target ->
    val liveTarget =
      target.copy(
        seriesName = resolvedTitle,
        bookIds = if (state.loading) emptyList() else state.books.map { it.book.id },
      )
    SeriesActionSheet(
      target = liveTarget,
      isForceCache = isForceCache,
      onDismissRequest = { seriesActionTarget = null },
      onOpenSeries = {},
      onDownloadSeries = { actionsViewModel.downloadSeries(liveTarget) },
      onPauseDownloads = { actionsViewModel.pauseSeriesDownloads(liveTarget) },
      onResumeDownloads = { actionsViewModel.resumeSeriesDownloads(liveTarget) },
      onStopDownloads = { actionsViewModel.stopSeriesDownloads(liveTarget) },
      onRemoveDownloads = { actionsViewModel.removeSeriesDownloads(liveTarget) },
      onMarkCompleted = { actionsViewModel.markSeriesCompleted(liveTarget) },
      onMarkNew = { actionsViewModel.markSeriesNew(liveTarget) },
      showOpenSeries = false,
      bookCount = state.books.size,
    )
  }
}

internal fun initialBookActionState(
  books: List<SeriesBookUi>,
  bookId: String,
): BookActionState {
  val bookUi = books.find { it.book.id == bookId } ?: return BookActionState()
  return BookActionState(
    progressState = bookUi.progressState,
    downloadState = bookUi.downloadState,
    isDownloaded = bookUi.isDownloaded,
    queueState = bookUi.queueState,
  )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SeriesScreenContent(
  state: SeriesUiState,
  imageLoader: ImageLoader,
  onBack: () -> Unit,
  onRetry: () -> Unit,
  onBookClick: (Book) -> Unit,
  onBookLongClick: (Book) -> Unit,
  onSeriesLongClick: () -> Unit,
  onSeriesActionsClick: () -> Unit,
  modifier: Modifier = Modifier,
  seriesId: String = state.seriesId,
) {
  val fallbackTitle = stringResource(R.string.series_screen_title)
  val resolvedTitle = state.title.takeIf { it.isNotBlank() } ?: fallbackTitle

  Scaffold(
    modifier =
      modifier
        .testTag("seriesScreen")
        .systemBarsPadding(),
    topBar = {
      TopAppBar(
        title = {
          Text(
            text = resolvedTitle,
            style = typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
            color = colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier =
              Modifier
                .semantics { heading() }
                .testTag("seriesTopBarTitle"),
          )
        },
        navigationIcon = {
          IconButton(
            onClick = onBack,
            modifier = Modifier.testTag("seriesBackButton"),
          ) {
            Icon(
              imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
              contentDescription = stringResource(R.string.a11y_back),
              tint = colorScheme.onSurface,
            )
          }
        },
        actions = {
          IconButton(
            onClick = onSeriesActionsClick,
            modifier = Modifier.testTag("seriesActionsButton"),
          ) {
            Icon(
              imageVector = Icons.Outlined.MoreVert,
              contentDescription = stringResource(R.string.a11y_menu),
              tint = colorScheme.onSurface,
            )
          }
        },
      )
    },
  ) { innerPadding ->
    Box(
      modifier =
        Modifier
          .fillMaxSize()
          .padding(innerPadding),
    ) {
      when {
        state.error && state.books.isEmpty() -> {
          Column(
            modifier =
              Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
          ) {
            Text(
              text = stringResource(R.string.series_loading_error),
              style = typography.bodyLarge,
              color = colorScheme.onSurfaceVariant,
              textAlign = TextAlign.Center,
            )

            Spacer(modifier = Modifier.height(12.dp))

            OutlinedButton(
              onClick = onRetry,
              modifier = Modifier.testTag("seriesErrorRetry"),
            ) {
              Text(text = stringResource(R.string.notification_action_retry))
            }
          }
        }

        state.loading && state.books.isEmpty() -> {
          Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
          ) {
            CircularProgressIndicator(
              modifier = Modifier.testTag("seriesLoading"),
            )
          }
        }

        state.books.isEmpty() -> {
          Box(
            modifier =
              Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp),
            contentAlignment = Alignment.Center,
          ) {
            Text(
              text = stringResource(R.string.series_empty),
              style = typography.bodyLarge,
              color = colorScheme.onSurfaceVariant,
              textAlign = TextAlign.Center,
              modifier = Modifier.testTag("seriesEmpty"),
            )
          }
        }

        else -> {
          val sequenceReserve =
            "0".repeat(
              state.books.maxOfOrNull { it.sequence?.length ?: 0 }?.coerceAtLeast(1) ?: 1,
            )
          val finishedCount = state.books.count { it.progressState is BookProgressState.Finished }
          val coverItemIds = state.coverItemIds.ifEmpty { state.books.map { it.book.id } }

          LazyColumn(
            modifier =
              Modifier
                .fillMaxSize()
                .testTag("seriesBookList"),
            contentPadding = PaddingValues(bottom = 24.dp),
          ) {
            item(key = "series_header") {
              SeriesHeaderComposable(
                seriesId = seriesId,
                title = resolvedTitle,
                author = state.author,
                coverItemIds = coverItemIds,
                totalCount = state.books.size,
                finishedCount = finishedCount,
                imageLoader = imageLoader,
                onLongClick = onSeriesLongClick,
              )

              HorizontalDivider(
                color = colorScheme.outlineVariant.copy(alpha = 0.5f),
                modifier = Modifier.padding(horizontal = 16.dp),
              )
            }

            items(
              items = state.books,
              key = { it.book.id },
            ) { bookUi ->
              SeriesBookRowComposable(
                item = bookUi,
                sequenceReserve = sequenceReserve,
                imageLoader = imageLoader,
                onClick = { onBookClick(bookUi.book) },
                onLongClick = { onBookLongClick(bookUi.book) },
              )
            }
          }

          if (state.loading) {
            LinearProgressIndicator(
              modifier =
                Modifier
                  .fillMaxWidth()
                  .align(Alignment.TopCenter)
                  .testTag("seriesRefreshingIndicator"),
            )
          }
        }
      }
    }
  }
}
