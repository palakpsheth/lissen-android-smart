package org.grakovne.lissen.content.outbox

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import org.grakovne.lissen.common.RunningComponent

@Module
@InstallIn(SingletonComponent::class)
interface ContentOutboxModule {
  @Binds
  @IntoSet
  fun bindPendingActionProcessor(processor: PendingActionProcessor): RunningComponent
}
