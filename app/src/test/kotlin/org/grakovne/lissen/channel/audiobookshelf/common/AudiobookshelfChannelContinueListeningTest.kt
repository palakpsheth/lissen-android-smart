package org.grakovne.lissen.channel.audiobookshelf.common

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.grakovne.lissen.channel.audiobookshelf.common.api.AudioBookshelfRepository
import org.grakovne.lissen.channel.audiobookshelf.common.converter.LibraryListResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.LibraryPageResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.MediaProgressResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.converter.RecentListeningResponseConverter
import org.grakovne.lissen.channel.audiobookshelf.common.model.MediaProgressResponse
import org.grakovne.lissen.channel.audiobookshelf.common.model.user.PersonalizedFeedItemMediaResponse
import org.grakovne.lissen.channel.audiobookshelf.common.model.user.PersonalizedFeedItemMetadataResponse
import org.grakovne.lissen.channel.audiobookshelf.common.model.user.PersonalizedFeedItemResponse
import org.grakovne.lissen.channel.audiobookshelf.common.model.user.PersonalizedFeedResponse
import org.grakovne.lissen.channel.audiobookshelf.common.model.user.PersonalizedFeedSeriesResponse
import org.grakovne.lissen.channel.audiobookshelf.common.model.user.UserResponse
import org.grakovne.lissen.channel.audiobookshelf.library.LibraryAudiobookshelfChannel
import org.grakovne.lissen.channel.audiobookshelf.library.converter.LibraryFilteringRequestConverter
import org.grakovne.lissen.channel.audiobookshelf.library.converter.LibraryOrderingRequestConverter
import org.grakovne.lissen.channel.audiobookshelf.library.converter.LibrarySearchItemsConverter
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.domain.RecentBook
import org.grakovne.lissen.domain.SeriesInProgress
import org.grakovne.lissen.domain.SeriesInProgressKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class AudiobookshelfChannelContinueListeningTest {
  private val repository = mockk<AudioBookshelfRepository>()

  private val channel =
    LibraryAudiobookshelfChannel(
      hostProvider = mockk(relaxed = true),
      repository = repository,
      recentListeningResponseConverter = RecentListeningResponseConverter(),
      preferences = mockk(relaxed = true),
      syncService = mockk(relaxed = true),
      sessionResponseConverter = mockk(relaxed = true),
      libraryListResponseConverter = LibraryListResponseConverter(),
      libraryResponseConverter = mockk(relaxed = true),
      bookmarksResponseConverter = mockk(relaxed = true),
      bookmarkItemResponseConverter = mockk(relaxed = true),
      offlineSessionRequestConverter = mockk(relaxed = true),
      localSessionSyncResponseConverter = mockk(relaxed = true),
      libraryOrderingRequestConverter = LibraryOrderingRequestConverter(),
      libraryFilteringRequestConverter = LibraryFilteringRequestConverter(),
      libraryPageResponseConverter = LibraryPageResponseConverter(),
      libraryAuthorsResponseConverter = mockk(relaxed = true),
      libraryStatsResponseConverter = mockk(relaxed = true),
      libraryNarratorsResponseConverter = mockk(relaxed = true),
      bookResponseConverter = mockk(relaxed = true),
      librarySearchItemsConverter = LibrarySearchItemsConverter(),
      libraryPlaylistsResponseConverter = mockk(relaxed = true),
      progressResponseConverter = MediaProgressResponseConverter(),
    )

  @Test
  fun `fetchContinueListening maps current books and continue series shelves`() =
    runBlocking {
      coEvery { repository.fetchUserInfoResponse() } returns
        OperationResult.Success(
          UserResponse(
            listOf(
              MediaProgressResponse("book-2", null, 300.0, false, 5_000L, 0.45),
            ),
          ),
        )
      coEvery { repository.fetchPersonalizedFeed("lib-1") } returns
        OperationResult.Success(
          listOf(
            PersonalizedFeedResponse(
              id = "continue-listening",
              labelStringKey = "LabelContinueListening",
              entities =
                listOf(
                  PersonalizedFeedItemResponse(
                    id = "book-2",
                    libraryId = "lib-1",
                    media =
                      PersonalizedFeedItemMediaResponse(
                        id = "m-2",
                        metadata =
                          PersonalizedFeedItemMetadataResponse(
                            title = "Saga Two",
                            subtitle = null,
                            authorName = "Author A",
                            author = null,
                            seriesName = "Saga #2",
                          ),
                      ),
                  ),
                ),
            ),
            PersonalizedFeedResponse(
              id = "continue-series",
              labelStringKey = "LabelContinueSeries",
              entities =
                listOf(
                  PersonalizedFeedItemResponse(
                    id = "book-9",
                    libraryId = "lib-1",
                    media =
                      PersonalizedFeedItemMediaResponse(
                        id = "m-9",
                        metadata =
                          PersonalizedFeedItemMetadataResponse(
                            title = "Dune Messiah",
                            subtitle = null,
                            authorName = "Frank Herbert",
                            author = null,
                            seriesName = "Dune #2",
                            series = PersonalizedFeedSeriesResponse(id = "ser-dune", name = "Dune", sequence = "2"),
                          ),
                      ),
                  ),
                ),
            ),
          ),
        )

      val result = channel.fetchContinueListening("lib-1") as OperationResult.Success

      val expectedCurrentBook =
        RecentBook(
          id = "book-2",
          title = "Saga Two",
          subtitle = null,
          author = "Author A",
          listenedPercentage = 45,
          listenedLastUpdate = 5_000L,
          seriesName = "Saga #2",
        )
      val expectedNextBook =
        RecentBook(
          id = "book-9",
          title = "Dune Messiah",
          subtitle = null,
          author = "Frank Herbert",
          listenedPercentage = null,
          listenedLastUpdate = null,
          seriesName = "Dune #2",
        )
      assertEquals(listOf(expectedCurrentBook), result.data.books)
      assertEquals(
        listOf(
          SeriesInProgress(
            seriesId = null,
            seriesName = "Saga",
            sequence = "2",
            book = expectedCurrentBook,
            kind = SeriesInProgressKind.CURRENT,
          ),
          SeriesInProgress(
            seriesId = "ser-dune",
            seriesName = "Dune",
            sequence = "2",
            book = expectedNextBook,
            kind = SeriesInProgressKind.NEXT,
          ),
        ),
        result.data.series,
      )
    }

  @Test
  fun `fetchContinueListening still maps shelves when user progress fails`() =
    runBlocking {
      coEvery { repository.fetchUserInfoResponse() } returns OperationResult.Error(OperationError.NetworkError)
      coEvery { repository.fetchPersonalizedFeed("lib-1") } returns
        OperationResult.Success(
          listOf(
            PersonalizedFeedResponse(
              id = "continue-listening",
              labelStringKey = "LabelContinueListening",
              entities =
                listOf(
                  PersonalizedFeedItemResponse(
                    id = "book-1",
                    libraryId = "lib-1",
                    media =
                      PersonalizedFeedItemMediaResponse(
                        id = "m-1",
                        metadata =
                          PersonalizedFeedItemMetadataResponse(
                            title = "Standalone",
                            subtitle = null,
                            authorName = "Author B",
                            author = null,
                          ),
                      ),
                  ),
                ),
            ),
          ),
        )

      val result = channel.fetchContinueListening("lib-1") as OperationResult.Success

      assertEquals(1, result.data.books.size)
      assertEquals(
        "book-1",
        result.data.books
          .single()
          .id,
      )
      assertEquals(
        null,
        result.data.books
          .single()
          .listenedPercentage,
      )
    }
}
