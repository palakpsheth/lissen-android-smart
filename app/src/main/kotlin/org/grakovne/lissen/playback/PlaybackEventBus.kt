package org.grakovne.lissen.playback

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.SmartSleepPhase
import org.grakovne.lissen.domain.SmartSleepSurface
import org.grakovne.lissen.domain.TimerActivationSource
import org.grakovne.lissen.domain.TimerOption
import javax.inject.Inject
import javax.inject.Singleton

data class SmartSleepProjectionState(
  val projectedRemainingSeconds: Long? = null,
  val phase: SmartSleepPhase = SmartSleepPhase.INACTIVE,
  val surface: SmartSleepSurface = SmartSleepSurface.UNKNOWN,
  val readiness: Float = 0f,
)

@Singleton
class PlaybackEventBus
  @Inject
  constructor() {
    private val _events = MutableSharedFlow<PlaybackEvent>(replay = 1, extraBufferCapacity = 64)
    val events: SharedFlow<PlaybackEvent> = _events.asSharedFlow()

    private val _commands = Channel<PlaybackCommand>(Channel.BUFFERED)
    val commands: Flow<PlaybackCommand> = _commands.receiveAsFlow()

    private val _smartSleepProjection = MutableStateFlow(SmartSleepProjectionState())
    val smartSleepProjection: StateFlow<SmartSleepProjectionState> = _smartSleepProjection.asStateFlow()

    fun emit(event: PlaybackEvent) {
      _events.tryEmit(event)
    }

    fun send(command: PlaybackCommand) {
      _commands.trySendBlocking(command)
    }

    fun updateSmartSleepProjection(state: SmartSleepProjectionState) {
      _smartSleepProjection.value = state
    }
  }

sealed class PlaybackEvent {
  data class PlaybackReady(
    val bookId: String,
  ) : PlaybackEvent()

  data object TimerExpired : PlaybackEvent()

  data object TimerCancelled : PlaybackEvent()

  data class TimerTick(
    val remainingSeconds: Long,
  ) : PlaybackEvent()
}

sealed class PlaybackCommand {
  data class PreparePlayback(
    val book: DetailedItem,
    val reconcileInBackground: Boolean = false,
    val suppressBackgroundSeek: Boolean = false,
    val refreshOnly: Boolean = false,
  ) : PlaybackCommand()

  data class SetTimer(
    val delay: Double,
    val option: TimerOption,
  ) : PlaybackCommand()

  data object CancelTimer : PlaybackCommand()

  data class StartSmartTimer(
    val source: TimerActivationSource,
  ) : PlaybackCommand()

  data object StopSmartTimer : PlaybackCommand()

  data class StartCanaryFade(
    val fadeSeconds: Int,
  ) : PlaybackCommand()

  data object AmbientTailStopRequested : PlaybackCommand()
}
