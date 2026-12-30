package org.grakovne.lissen.playback.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.PlaybackSession
import javax.inject.Inject
import javax.inject.Singleton

/** What the synchronization service is syncing. All transitions return new states. */
data class SyncState(
  val item: DetailedItem? = null,
  val chapterIndex: Int? = null,
  val session: PlaybackSession? = null,
  val engaged: Boolean = false,
  val localPreferred: Boolean = false,
  val libraryType: LibraryType? = null,
) {
  val localSession: PlaybackSession?
    get() = session?.takeIf { it.isLocal }

  fun start(item: DetailedItem): SyncState = SyncState(item = item, libraryType = item.libraryType)

  /** The user has sought or means to play. */
  fun engage(): SyncState = copy(engaged = true)

  fun cancel(): SyncState = SyncState()

  /** A session for another item is ignored. A local session already valid for this item/chapter is kept. */
  fun adopt(
    opened: PlaybackSession,
    chapterIndex: Int,
    localPreferred: Boolean = false,
    libraryType: LibraryType? = null,
  ): SyncState {
    if (item?.id != opened.itemId) return this
    val resolvedLibraryType = libraryType ?: this.libraryType ?: item.libraryType
    val nextLocalPreferred = opened.isLocal && localPreferred
    val keepExistingLocal =
      opened.isLocal &&
        localSession != null &&
        !copy(libraryType = resolvedLibraryType).sessionStale(opened.itemId, chapterIndex)

    return when {
      keepExistingLocal &&
        this.chapterIndex == chapterIndex &&
        this.localPreferred == nextLocalPreferred &&
        this.libraryType == resolvedLibraryType -> {
        this
      }

      keepExistingLocal -> {
        copy(
          chapterIndex = chapterIndex,
          localPreferred = nextLocalPreferred,
          libraryType = resolvedLibraryType,
        )
      }

      else -> {
        copy(
          session = opened,
          chapterIndex = chapterIndex,
          localPreferred = nextLocalPreferred,
          libraryType = resolvedLibraryType,
        )
      }
    }
  }

  /** Removes the local session so the uploader can take it. A remote session is kept as is. */
  fun releaseLocal(): SyncState =
    copy(
      session = session?.takeUnless { it.isLocal },
      localPreferred = false,
    )

  fun sessionStale(
    itemId: String,
    chapterIndex: Int,
  ): Boolean {
    if (session == null || session.itemId != itemId) return true
    if (
      session.isLocal &&
      (libraryType == LibraryType.LIBRARY || item?.libraryType == LibraryType.LIBRARY) &&
      libraryType != LibraryType.PODCAST
    ) {
      return false
    }
    return chapterIndex != this.chapterIndex
  }
}

@Singleton
class SyncStateStore
  @Inject
  constructor() {
    private val store = MutableStateFlow(SyncState())

    val state: StateFlow<SyncState> = store.asStateFlow()

    val value: SyncState
      get() = store.value

    fun update(transition: (SyncState) -> SyncState): SyncState = store.updateAndGet(transition)
  }
