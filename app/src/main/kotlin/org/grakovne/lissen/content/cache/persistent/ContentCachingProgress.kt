package org.grakovne.lissen.content.cache.persistent

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ContentCachingProgress
  @Inject
  constructor() {
    private val _statusFlow =
      MutableSharedFlow<Pair<String, CacheState>>(
        replay = 1,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
      )
    val statusFlow = _statusFlow.asSharedFlow()

    suspend fun emit(
      itemId: String,
      progress: CacheState,
    ) {
      _statusFlow.emit(itemId to progress)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun clear() {
      _statusFlow.resetReplayCache()
    }
  }
