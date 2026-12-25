package org.grakovne.lissen.ui.screens.library.composables

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import org.grakovne.lissen.R
import org.grakovne.lissen.domain.ContinueListening
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.RecentBook
import org.grakovne.lissen.domain.SeriesInProgress
import org.grakovne.lissen.domain.SeriesInProgressKind
import org.grakovne.lissen.ui.components.BookCoverCarousel
import org.grakovne.lissen.ui.components.BookCoverKey
import org.grakovne.lissen.ui.components.CarouselBook
import org.grakovne.lissen.ui.navigation.AppNavigationService
import org.grakovne.lissen.viewmodel.LibraryViewModel

@Composable
fun ContinueListeningComposable(
  navController: AppNavigationService,
  continueListening: ContinueListening,
  imageLoader: ImageLoader,
  libraryViewModel: LibraryViewModel,
  modifier: Modifier = Modifier,
  onBookLongClick: (RecentBook) -> Unit = {},
  onSeriesLongClick: (SeriesInProgress) -> Unit = {},
) {
  val showProgress = libraryViewModel.fetchPreferredLibraryType() == LibraryType.LIBRARY
  val openLabel = stringResource(R.string.a11y_open)
  val headerStyle = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)

  Column(modifier = modifier.fillMaxWidth()) {
    if (continueListening.books.isNotEmpty()) {
      val booksById = remember(continueListening.books) { continueListening.books.associateBy { it.id } }

      Text(
        text = stringResource(R.string.library_screen_books_in_progress_title),
        style = headerStyle,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier =
          Modifier
            .padding(horizontal = 4.dp, vertical = 6.dp)
            .testTag("booksInProgressHeader")
            .semantics { heading() },
      )

      BookCoverCarousel(
        books =
          continueListening.books.map { book ->
            CarouselBook(
              id = book.id,
              coverModel = BookCoverKey(book.id),
              title = book.title,
              subtitle = book.subtitle,
              author = book.author,
              progress = calculateProgress(book).takeIf { showProgress },
            )
          },
        imageLoader = imageLoader,
        onClick = { carouselBook ->
          val book = booksById[carouselBook.id]
          navController.showPlayer(
            carouselBook.id,
            book?.title ?: carouselBook.title,
            book?.subtitle ?: carouselBook.subtitle,
          )
        },
        onLongClick = { carouselBook ->
          booksById[carouselBook.id]?.let(onBookLongClick)
        },
        openLabel = openLabel,
        itemTestTagProvider = { "bookInProgress_${it.id}" },
        modifier = Modifier.padding(horizontal = 4.dp),
      )
    }

    if (continueListening.books.isNotEmpty() && continueListening.series.isNotEmpty()) {
      Spacer(modifier = Modifier.height(SECTION_SPACING))
    }

    if (continueListening.series.isNotEmpty()) {
      val seriesByKey =
        remember(continueListening.series) {
          continueListening.series.associateBy { seriesCarouselId(it) }
        }

      Text(
        text = stringResource(R.string.library_screen_series_in_progress_title),
        style = headerStyle,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier =
          Modifier
            .padding(horizontal = 4.dp, vertical = 6.dp)
            .testTag("seriesInProgressHeader")
            .semantics { heading() },
      )

      BookCoverCarousel(
        books =
          continueListening.series.map { entry ->
            val progress =
              entry.book.listenedPercentage
                ?.div(100.0f)
                ?.coerceIn(0.0f, 1.0f)
                ?.takeIf { showProgress && entry.kind == SeriesInProgressKind.CURRENT }

            CarouselBook(
              id = seriesCarouselId(entry),
              coverModel = BookCoverKey(entry.book.id),
              title = entry.seriesName,
              subtitle = seriesSubtitle(entry, showProgress = progress != null),
              author = entry.book.author,
              progress = progress,
            )
          },
        imageLoader = imageLoader,
        onClick = { carouselBook ->
          seriesByKey[carouselBook.id]?.let { entry ->
            navController.showPlayer(entry.book.id, entry.book.title, entry.book.subtitle)
          }
        },
        onLongClick = { carouselBook ->
          seriesByKey[carouselBook.id]?.let(onSeriesLongClick)
        },
        openLabel = openLabel,
        itemTestTagProvider = { carouselBook ->
          val entry = seriesByKey[carouselBook.id]
          "seriesInProgress_${entry?.let(::seriesEntryKey) ?: carouselBook.id}"
        },
        modifier = Modifier.padding(horizontal = 4.dp),
      )
    }
  }
}

private fun calculateProgress(book: RecentBook) = (book.listenedPercentage?.div(100.0f) ?: 0.0f).coerceIn(0.0f, 1.0f)

private fun seriesEntryKey(entry: SeriesInProgress): String =
  entry.seriesId?.takeIf { it.isNotBlank() } ?: entry.seriesName
    .trim()
    .lowercase()
    .replace(' ', '_')

private fun seriesCarouselId(entry: SeriesInProgress): String = "${seriesEntryKey(entry)}::${entry.book.id}"

@Composable
private fun seriesSubtitle(
  entry: SeriesInProgress,
  showProgress: Boolean,
): String? =
  when (entry.kind) {
    SeriesInProgressKind.CURRENT -> {
      listOfNotNull(
        entry.sequence?.takeIf { it.isNotBlank() }?.let {
          stringResource(R.string.series_in_progress_book_number, it)
        },
        entry.book.listenedPercentage
          ?.takeUnless { showProgress }
          ?.let { "$it%" },
      ).joinToString(" · ")
        .takeIf { it.isNotBlank() }
    }

    SeriesInProgressKind.NEXT -> {
      stringResource(R.string.series_in_progress_next_book, entry.book.title)
    }
  }

private val SECTION_SPACING = 14.dp
