package org.grakovne.lissen.content.outbox

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ProgressChangeNotifier
  @Inject
  constructor() {
    private val _changes =
      MutableSharedFlow<Set<String>>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
      )

    private val _nonMarkChanges =
      MutableSharedFlow<Set<String>>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
      )

    val changes: SharedFlow<Set<String>> = _changes.asSharedFlow()
    val nonMarkChanges: SharedFlow<Set<String>> = _nonMarkChanges.asSharedFlow()

    fun notify(
      changed: Set<String>,
      fromFinishedMark: Boolean = false,
    ) {
      if (changed.isEmpty()) return
      _changes.tryEmit(changed)
      if (!fromFinishedMark) {
        _nonMarkChanges.tryEmit(changed)
      }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun clear() {
      _changes.resetReplayCache()
      _nonMarkChanges.resetReplayCache()
    }
  }
