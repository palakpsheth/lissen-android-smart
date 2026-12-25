package org.grakovne.lissen.content.outbox

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Job
import org.grakovne.lissen.content.cache.persistent.LocalCacheRepository
import javax.inject.Singleton

interface AccountDataResetter {
  fun resetAsync(): Job

  suspend fun reset()
}

/**
 * Temporary Wave 3.0 Hilt binding so component generation stays green across Waves 3.0-3C
 * before Wave 3.5 replaces this with AccountDataResetterImpl and a @Binds module.
 */
@Module
@InstallIn(SingletonComponent::class)
internal object TemporaryAccountDataResetterModule {
  @Provides
  @Singleton
  fun provideTemporaryAccountDataResetter(localCacheRepository: LocalCacheRepository): AccountDataResetter =
    object : AccountDataResetter {
      override fun resetAsync(): Job = Job().apply { complete() }

      override suspend fun reset() {
        localCacheRepository.dropAllOfflineSessions()
      }
    }
}
