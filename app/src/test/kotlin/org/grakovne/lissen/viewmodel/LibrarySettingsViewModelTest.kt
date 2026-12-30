package org.grakovne.lissen.viewmodel

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.common.LibraryGrouping
import org.grakovne.lissen.common.LibraryOrderingConfiguration
import org.grakovne.lissen.common.LibraryOrderingDirection
import org.grakovne.lissen.common.LibraryOrderingOption
import org.grakovne.lissen.common.defaultOrdering
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.domain.Library
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.LibraryViewSettings
import org.grakovne.lissen.domain.LibraryViewType
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LibrarySettingsViewModelTest {
  private val libraryPreferences = mockk<LibraryPreferences>(relaxed = true)
  private val mediaChannel = mockk<LissenMediaProvider>(relaxed = true)
  private lateinit var viewModel: LibrarySettingsViewModel

  private val books = Library(id = "l1", title = "Books", type = LibraryType.LIBRARY)
  private val podcasts = Library(id = "l2", title = "Podcasts", type = LibraryType.PODCAST)

  private lateinit var orderingsFlow: MutableStateFlow<Map<LibraryGrouping, LibraryOrderingConfiguration>>
  private lateinit var groupingFlow: MutableStateFlow<LibraryGrouping>
  private lateinit var typeFlow: MutableStateFlow<LibraryType>

  private fun buildViewModel() = LibrarySettingsViewModel(mediaChannel, libraryPreferences)

  @BeforeEach
  fun setup() {
    Dispatchers.setMain(UnconfinedTestDispatcher())

    orderingsFlow = MutableStateFlow(emptyMap())
    groupingFlow = MutableStateFlow(LibraryGrouping.NONE)
    typeFlow = MutableStateFlow(LibraryType.LIBRARY)

    every { libraryPreferences.getPreferredLibrary() } returns null
    every { libraryPreferences.activeLibraryId() } returns "l1"
    every { libraryPreferences.getLibraryGrouping(any()) } answers { groupingFlow.value }
    every { libraryPreferences.libraryGroupingFlow } returns groupingFlow
    every { libraryPreferences.libraryOrderingsFlow } returns orderingsFlow
    every { libraryPreferences.getLibraryOrdering(any()) } answers {
      val grouping = firstArg<LibraryGrouping>()
      orderingsFlow.value[grouping] ?: grouping.defaultOrdering()
    }
    every { libraryPreferences.saveLibraryOrdering(any(), any()) } answers {
      val grouping = firstArg<LibraryGrouping>()
      val config = secondArg<LibraryOrderingConfiguration>()
      orderingsFlow.value = orderingsFlow.value + (grouping to config)
    }
    every { libraryPreferences.getLibraryViewSettings() } returns LibraryViewSettings()
    every { libraryPreferences.libraryViewSettingsFlow } returns flowOf(LibraryViewSettings())
    every { libraryPreferences.hideCompletedFlow } returns flowOf(false)
    every { libraryPreferences.getPreferredLibraryType() } answers { typeFlow.value }
    every { libraryPreferences.preferredLibraryTypeFlow } returns typeFlow
    coEvery { mediaChannel.fetchCachedLibraries() } returns emptyList()

    viewModel = buildViewModel()
  }

  @AfterEach
  fun teardown() {
    Dispatchers.resetMain()
  }

  @Test
  fun `view settings follow preferences and changes are saved`() {
    val grid = LibraryViewSettings(LibraryViewType.GRID)
    every { libraryPreferences.libraryViewSettingsFlow } returns flowOf(grid)

    val model = buildViewModel()
    assertEquals(grid, model.libraryViewSettings.value)
    model.preferLibraryViewSettings(LibraryViewSettings())
    verify { libraryPreferences.saveLibraryViewSettings(LibraryViewSettings()) }
  }

  @Nested
  inner class LibraryPreference {
    @Test
    fun `preferLibrary updates preferredLibrary StateFlow`() {
      viewModel.preferLibrary(books)
      assertEquals(books, viewModel.preferredLibrary.value)
    }

    @Test
    fun `preferLibrary saves library to preferences`() {
      viewModel.preferLibrary(podcasts)
      verify { libraryPreferences.savePreferredLibrary(podcasts) }
    }

    @Test
    fun `fetchPreferredLibraryId returns the preferred library id`() {
      every { libraryPreferences.getPreferredLibrary() } returns books

      assertEquals("l1", viewModel.fetchPreferredLibraryId())
    }

    @Test
    fun `fetchPreferredLibraryId returns empty string when no preferred library`() {
      assertEquals("", viewModel.fetchPreferredLibraryId())
    }
  }

  @Nested
  inner class FetchLibraries {
    @Test
    fun `fetchLibraries populates libraries on success`() =
      runTest {
        coEvery { mediaChannel.fetchLibraries() } returns OperationResult.Success(listOf(books, podcasts))

        viewModel.fetchLibraries()

        assertEquals(listOf(books, podcasts), viewModel.libraries.value)
      }

    @Test
    fun `fetchLibraries selects matching preferred library`() =
      runTest {
        every { libraryPreferences.getPreferredLibrary() } returns podcasts
        coEvery { mediaChannel.fetchLibraries() } returns OperationResult.Success(listOf(books, podcasts))
        viewModel = buildViewModel()

        viewModel.fetchLibraries()

        assertEquals(podcasts, viewModel.preferredLibrary.value)
      }

    @Test
    fun `fetchLibraries selects first library when no preferred set`() =
      runTest {
        coEvery { mediaChannel.fetchLibraries() } returns OperationResult.Success(listOf(books))

        viewModel.fetchLibraries()

        assertEquals(books, viewModel.preferredLibrary.value)
      }

    @Test
    fun `fetchLibraries falls back to cached preferred library on error`() =
      runTest {
        every { libraryPreferences.getPreferredLibrary() } returns books
        coEvery { mediaChannel.fetchLibraries() } returns OperationResult.Error(OperationError.NetworkError)
        viewModel = buildViewModel()

        viewModel.fetchLibraries()

        assertEquals(listOf(books), viewModel.libraries.value)
      }

    @Test
    fun `fetchLibraries completes only after the media request completes`() =
      runTest {
        val response = CompletableDeferred<OperationResult<List<Library>>>()
        coEvery { mediaChannel.fetchLibraries() } coAnswers { response.await() }

        val request = async { viewModel.fetchLibraries() }
        runCurrent()

        assertFalse(request.isCompleted)

        response.complete(OperationResult.Success(listOf(books)))
        request.await()

        assertEquals(listOf(books), viewModel.libraries.value)
      }

    @Test
    fun `fetchLibraries seeds cached libraries immediately before remote request completes`() =
      runTest {
        every { libraryPreferences.getPreferredLibrary() } returns podcasts
        coEvery { mediaChannel.fetchCachedLibraries() } returns listOf(books, podcasts)
        val response = CompletableDeferred<OperationResult<List<Library>>>()
        coEvery { mediaChannel.fetchLibraries() } coAnswers { response.await() }
        viewModel = buildViewModel()

        val request = async { viewModel.fetchLibraries() }
        runCurrent()

        assertEquals(listOf(books, podcasts), viewModel.libraries.value)
        assertEquals(podcasts, viewModel.preferredLibrary.value)
        assertFalse(request.isCompleted)

        val updatedPodcasts = podcasts.copy(title = "Podcasts Fresh")
        response.complete(OperationResult.Success(listOf(books, updatedPodcasts)))
        request.await()

        assertEquals(listOf(books, updatedPodcasts), viewModel.libraries.value)
        assertEquals(updatedPodcasts, viewModel.preferredLibrary.value)
      }

    @Test
    fun `fetchLibraries keeps seeded cached libraries on error instead of shrinking to preferred library`() =
      runTest {
        every { libraryPreferences.getPreferredLibrary() } returns books
        coEvery { mediaChannel.fetchCachedLibraries() } returns listOf(books, podcasts)
        coEvery { mediaChannel.fetchLibraries() } returns OperationResult.Error(OperationError.NetworkError)
        viewModel = buildViewModel()

        viewModel.fetchLibraries()

        assertEquals(listOf(books, podcasts), viewModel.libraries.value)
        assertEquals(books, viewModel.preferredLibrary.value)
      }

    @Test
    fun `fetchLibraries keeps previously loaded libraries on subsequent error`() =
      runTest {
        every { libraryPreferences.getPreferredLibrary() } returns books
        coEvery { mediaChannel.fetchLibraries() } returns OperationResult.Success(listOf(books, podcasts))
        viewModel = buildViewModel()
        viewModel.fetchLibraries()

        coEvery { mediaChannel.fetchLibraries() } returns OperationResult.Error(OperationError.NetworkError)
        viewModel.fetchLibraries()

        assertEquals(listOf(books, podcasts), viewModel.libraries.value)
        assertEquals(books, viewModel.preferredLibrary.value)
      }

    @Test
    fun `fetchLibraries preserves preferred library when absent from cached and remote results`() =
      runTest {
        val custom = Library(id = "l3", title = "Custom", type = LibraryType.LIBRARY)
        every { libraryPreferences.getPreferredLibrary() } returns custom
        coEvery { mediaChannel.fetchCachedLibraries() } returns listOf(books)
        coEvery { mediaChannel.fetchLibraries() } returns OperationResult.Success(listOf(books, podcasts))
        viewModel = buildViewModel()

        viewModel.fetchLibraries()

        assertEquals(listOf(books, podcasts), viewModel.libraries.value)
        assertEquals(custom, viewModel.preferredLibrary.value)
      }
  }

  @Nested
  inner class LibraryOrdering {
    private val byAuthor = LibraryOrderingConfiguration(LibraryOrderingOption.AUTHOR, LibraryOrderingDirection.DESCENDING)

    @Test
    fun `preferLibraryOrdering updates StateFlow`() {
      viewModel.preferLibraryOrdering(byAuthor)
      assertEquals(byAuthor, viewModel.preferredLibraryOrdering.value)
    }

    @Test
    fun `preferLibraryOrdering saves to preferences`() {
      viewModel.preferLibraryOrdering(LibraryOrderingConfiguration.default)
      verify { libraryPreferences.saveLibraryOrdering(LibraryGrouping.NONE, LibraryOrderingConfiguration.default) }
    }

    @Test
    fun `fetchLibraryOrdering delegates to preferences`() {
      orderingsFlow.value = mapOf(LibraryGrouping.NONE to byAuthor)

      assertEquals(byAuthor, viewModel.fetchLibraryOrdering())
    }

    @Test
    fun `preferredLibraryOrdering reacts to grouping and libraryType changes without clobbering other groupings`() {
      // Save PUBLISHED_YEAR DESC in NONE and SERIES DESC in AUTHOR
      val noneYearDesc = LibraryOrderingConfiguration(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.DESCENDING)
      val authorSeriesDesc = LibraryOrderingConfiguration(LibraryOrderingOption.SERIES, LibraryOrderingDirection.DESCENDING)

      viewModel.preferLibraryOrdering(noneYearDesc)
      assertEquals(noneYearDesc, viewModel.preferredLibraryOrdering.value)

      groupingFlow.value = LibraryGrouping.AUTHOR
      assertEquals(
        LibraryOrderingConfiguration(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.ASCENDING),
        viewModel.preferredLibraryOrdering.value,
      )

      viewModel.preferLibraryOrdering(authorSeriesDesc)
      assertEquals(authorSeriesDesc, viewModel.preferredLibraryOrdering.value)

      // Switching to SERIES shows SERIES default (SERIES ASC) without clobbering AUTHOR or NONE
      groupingFlow.value = LibraryGrouping.SERIES
      assertEquals(
        LibraryOrderingConfiguration(LibraryOrderingOption.SERIES, LibraryOrderingDirection.ASCENDING),
        viewModel.preferredLibraryOrdering.value,
      )

      // Switching to PODCAST clamps effective grouping to NONE and clamps PUBLISHED_YEAR -> TITLE ASC without overwriting stored NONE
      typeFlow.value = LibraryType.PODCAST
      assertEquals(
        LibraryOrderingConfiguration(LibraryOrderingOption.TITLE, LibraryOrderingDirection.ASCENDING),
        viewModel.preferredLibraryOrdering.value,
      )
      assertEquals(noneYearDesc, orderingsFlow.value[LibraryGrouping.NONE])
      assertEquals(authorSeriesDesc, orderingsFlow.value[LibraryGrouping.AUTHOR])

      // Returning to LIBRARY restores stored AUTHOR & NONE choices
      typeFlow.value = LibraryType.LIBRARY
      groupingFlow.value = LibraryGrouping.NONE
      assertEquals(noneYearDesc, viewModel.preferredLibraryOrdering.value)
      groupingFlow.value = LibraryGrouping.AUTHOR
      assertEquals(authorSeriesDesc, viewModel.preferredLibraryOrdering.value)
    }
  }

  @Nested
  inner class HideCompletedToggle {
    @Test
    fun `toggleHideCompleted saves true when currently false`() {
      every { libraryPreferences.getHideCompleted() } returns false

      viewModel.toggleHideCompleted()

      verify { libraryPreferences.saveHideCompleted(true) }
    }

    @Test
    fun `toggleHideCompleted saves false when currently true`() {
      every { libraryPreferences.getHideCompleted() } returns true

      viewModel.toggleHideCompleted()

      verify { libraryPreferences.saveHideCompleted(false) }
    }
  }

  @Test
  fun `preferLibraryGrouping saves the grouping for the active library`() {
    every { libraryPreferences.activeLibraryId() } returns "l1"

    viewModel.preferLibraryGrouping(LibraryGrouping.SERIES)

    verify { libraryPreferences.saveLibraryGrouping("l1", LibraryGrouping.SERIES) }
  }

  @Test
  fun `preferLibraryGrouping saves nothing without an active library`() {
    every { libraryPreferences.activeLibraryId() } returns null

    viewModel.preferLibraryGrouping(LibraryGrouping.SERIES)

    verify(exactly = 0) { libraryPreferences.saveLibraryGrouping(any(), any()) }
  }
}
