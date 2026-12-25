package org.grakovne.lissen.content.cache.persistent

import android.os.StatFs
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

fun interface StorageSpaceProvider {
  fun availableBytes(): Long
}

@Singleton
class StatFsStorageSpaceProvider
  internal constructor(
    private val properties: OfflineBookStorageProperties,
    private val statFsAvailableBytes: (File) -> Long,
  ) : StorageSpaceProvider {
    @Inject
    constructor(
      properties: OfflineBookStorageProperties,
    ) : this(
      properties = properties,
      statFsAvailableBytes = { root -> StatFs(root.absolutePath).availableBytes },
    )

    override fun availableBytes(): Long {
      val root = properties.provideActiveStorage().apply { mkdirs() }
      return statFsAvailableBytes(root)
    }
  }

@Module
@InstallIn(SingletonComponent::class)
interface StorageSpaceModule {
  @Binds
  @Singleton
  fun bindStorageSpaceProvider(impl: StatFsStorageSpaceProvider): StorageSpaceProvider
}
