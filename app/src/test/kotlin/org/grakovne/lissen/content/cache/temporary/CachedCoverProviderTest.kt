package org.grakovne.lissen.content.cache.temporary

import android.content.Context
import coil3.request.Options
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.grakovne.lissen.channel.common.MediaChannel
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.cache.common.ensureSrgb
import org.grakovne.lissen.content.cache.common.withBlur
import org.grakovne.lissen.content.cache.persistent.LocalCacheRepository
import org.grakovne.lissen.ui.components.AuthorCoverFetcherFactory
import org.grakovne.lissen.ui.components.AuthorCoverKey
import org.grakovne.lissen.ui.components.AuthorCoverKeyer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class CachedCoverProviderTest {
  @AfterEach
  fun tearDown() {
    unmockkAll()
  }

  @Test
  fun `AuthorCoverKeyer encodes authorId and updatedAt defaulting null to 0`() {
    val options = mockk<Options>(relaxed = true)
    val keyer = AuthorCoverKeyer()

    assertEquals("author:aut-1:0", keyer.key(AuthorCoverKey("aut-1", null), options))
    assertEquals("author:aut-1:1700000500", keyer.key(AuthorCoverKey("aut-1", 1_700_000_500L), options))
    assertNotEquals(
      keyer.key(AuthorCoverKey("aut-1", 1_700_000_500L), options),
      keyer.key(AuthorCoverKey("aut-1", 1_700_000_999L), options),
    )
  }

  @Test
  fun `AuthorCoverFetcher forwards updatedAt to mediaChannel fetchAuthorCover`(
    @TempDir dir: File,
  ) = runBlocking {
    val localCache = mockk<LocalCacheRepository>(relaxed = true)
    val mediaProvider = mockk<LissenMediaProvider>(relaxed = true)
    val options = Options(context = mockk(relaxed = true))
    val file = File(dir, "portrait.jpg").apply { writeText("JPEG1") }
    coEvery { mediaProvider.fetchAuthorCover("aut-1", 42_000L) } returns OperationResult.Success(file)

    val fetcher =
      AuthorCoverFetcherFactory(localCache, mediaProvider)
        .create(AuthorCoverKey("aut-1", 42_000L), options, mockk(relaxed = true))
    fetcher.fetch()

    coVerify(exactly = 1) { mediaProvider.fetchAuthorCover("aut-1", 42_000L) }
    Unit
  }

  @Test
  fun `provideAuthorCover reuses disk cache while updatedAt is unchanged and invalidates when updatedAt advances`(
    @TempDir dir: File,
  ) = runBlocking {
    mockkStatic(
      "org.grakovne.lissen.content.cache.common.ImageBlurKt",
      "org.grakovne.lissen.content.cache.common.ImageColorSpaceKt",
    )
    val context = mockk<Context>(relaxed = true) { every { cacheDir } returns dir }
    every { any<File>().withBlur(any()) } answers { firstArg() }
    every { any<File>().ensureSrgb() } answers { firstArg() }

    val properties = ShortTermCacheStorageProperties(context)
    val provider = CachedCoverProvider(context, properties, CoverCachePruner())
    val channel = mockk<MediaChannel>()

    coEvery { channel.fetchAuthorCover("aut-1") } answers {
      OperationResult.Success(File(dir, "net-1.jpg").apply { writeText("PORTRAIT_V1") })
    }

    val v1 = provider.provideAuthorCover(channel, "aut-1", updatedAt = 1_000L) as OperationResult.Success
    assertEquals("PORTRAIT_V1", v1.data.readText())

    // Same updatedAt -> served from disk without hitting network again
    val v1Cached = provider.provideAuthorCover(channel, "aut-1", updatedAt = 1_000L) as OperationResult.Success
    assertEquals("PORTRAIT_V1", v1Cached.data.readText())
    coVerify(exactly = 1) { channel.fetchAuthorCover("aut-1") }

    // Advanced updatedAt -> invalidates stale disk cover and fetches V2
    coEvery { channel.fetchAuthorCover("aut-1") } answers {
      OperationResult.Success(File(dir, "net-2.jpg").apply { writeText("PORTRAIT_V2") })
    }
    val v2 = provider.provideAuthorCover(channel, "aut-1", updatedAt = 2_000L) as OperationResult.Success
    assertEquals("PORTRAIT_V2", v2.data.readText())
    coVerify(exactly = 2) { channel.fetchAuthorCover("aut-1") }

    // Transient NetworkError after updatedAt bump -> preserves PORTRAIT_V2 + old .ver stamp on disk
    coEvery { channel.fetchAuthorCover("aut-1") } returns OperationResult.Error(OperationError.NetworkError)
    val preserved = provider.provideAuthorCover(channel, "aut-1", updatedAt = 2_500L) as OperationResult.Success
    assertEquals("PORTRAIT_V2", preserved.data.readText())
    assertEquals("PORTRAIT_V2", properties.provideCoverPath("aut-1").readText())

    // Subsequent retry at the same bumped updatedAt (2_500L) still refreshes because .ver stayed at 2_000L
    coEvery { channel.fetchAuthorCover("aut-1") } answers {
      OperationResult.Success(File(dir, "net-2b.jpg").apply { writeText("PORTRAIT_V2_5") })
    }
    val v2Refreshed = provider.provideAuthorCover(channel, "aut-1", updatedAt = 2_500L) as OperationResult.Success
    assertEquals("PORTRAIT_V2_5", v2Refreshed.data.readText())

    // Portrait deleted on server (updatedAt advances to 3_000L and /image returns 404) -> evicts stale disk file & stamp
    coEvery { channel.fetchAuthorCover("aut-1") } returns OperationResult.Error(OperationError.NotFoundError)
    val deleted = provider.provideAuthorCover(channel, "aut-1", updatedAt = 3_000L)
    assertInstanceOf(OperationResult.Error::class.java, deleted)
    assertEquals(OperationError.NotFoundError, (deleted as OperationResult.Error).code)
    assertFalse(properties.provideCoverPath("aut-1").exists())
    assertFalse(File(properties.provideCoverPath("aut-1").parentFile, "${properties.provideCoverPath("aut-1").name}.ver").exists())
  }
}
