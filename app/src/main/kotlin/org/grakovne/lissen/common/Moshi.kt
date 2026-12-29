package org.grakovne.lissen.common

import com.squareup.moshi.FromJson
import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
import com.squareup.moshi.Moshi
import com.squareup.moshi.ToJson
import org.grakovne.lissen.domain.AmbientSoundMode
import org.grakovne.lissen.domain.AudioOutputRoute
import org.grakovne.lissen.domain.LibraryViewType
import org.grakovne.lissen.domain.NetworkTransport
import org.grakovne.lissen.domain.ResetChimeSound
import org.grakovne.lissen.domain.SmartSleepEventType
import org.grakovne.lissen.domain.SmartSleepOutcomeType
import org.grakovne.lissen.domain.SmartSleepPhase
import org.grakovne.lissen.domain.SmartSleepSurface
import org.grakovne.lissen.domain.TimerActivationSource
import java.util.UUID

private inline fun <reified T : Enum<T>> enumAdapterWithFallback(fallback: T): JsonAdapter<T> {
  val byName = enumValues<T>().associateBy { it.name }
  return object : JsonAdapter<T>() {
    override fun fromJson(reader: JsonReader): T = byName[reader.nextString()] ?: fallback

    override fun toJson(
      writer: JsonWriter,
      value: T?,
    ) {
      writer.value(value?.name)
    }
  }.nullSafe()
}

val moshi: Moshi =
  Moshi
    .Builder()
    .add(
      UUID::class.java,
      object : JsonAdapter<UUID>() {
        @FromJson
        override fun fromJson(reader: JsonReader): UUID? = reader.nextString()?.let { UUID.fromString(it) }

        @ToJson
        override fun toJson(
          writer: JsonWriter,
          value: UUID?,
        ) {
          writer.value(value?.toString())
        }
      },
    ).add(AmbientSoundMode::class.java, enumAdapterWithFallback(AmbientSoundMode.OFF))
    .add(ResetChimeSound::class.java, enumAdapterWithFallback(ResetChimeSound.SOFT_CHIME))
    .add(SmartSleepSurface::class.java, enumAdapterWithFallback(SmartSleepSurface.UNKNOWN))
    .add(SmartSleepPhase::class.java, enumAdapterWithFallback(SmartSleepPhase.INACTIVE))
    .add(TimerActivationSource::class.java, enumAdapterWithFallback(TimerActivationSource.MANUAL))
    .add(AudioOutputRoute::class.java, enumAdapterWithFallback(AudioOutputRoute.UNKNOWN))
    .add(NetworkTransport::class.java, enumAdapterWithFallback(NetworkTransport.OTHER))
    .add(SmartSleepEventType::class.java, enumAdapterWithFallback(SmartSleepEventType.SURFACE_CLASSIFIED))
    .add(SmartSleepOutcomeType::class.java, enumAdapterWithFallback(SmartSleepOutcomeType.UNLABELED))
    // a newer backup may name a view type this build does not know: keep the rest of the import
    .add(LibraryViewType::class.java, enumAdapterWithFallback(LibraryViewType.LIST))
    .add(LibraryOrderingOption::class.java, enumAdapterWithFallback(LibraryOrderingOption.TITLE))
    .add(LibraryOrderingDirection::class.java, enumAdapterWithFallback(LibraryOrderingDirection.ASCENDING))
    .build()
