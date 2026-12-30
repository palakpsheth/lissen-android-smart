package org.grakovne.lissen.ui.components

import coil3.ImageLoader
import coil3.fetch.Fetcher
import coil3.key.Keyer
import coil3.request.Options
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.content.LissenMediaProvider
import java.io.File

data class AuthorCoverKey(
  val authorId: String,
  val updatedAt: Long? = null,
  val authorName: String? = null,
)

class AuthorCoverFetcher(
  private val mediaChannel: LissenMediaProvider,
  private val authorId: String,
  private val updatedAt: Long?,
  options: Options,
  private val authorName: String? = null,
) : ImageFetcher(options) {
  override suspend fun resolve(): OperationResult<File> =
    when {
      localOnly -> mediaChannel.fetchPersistentAuthorCover(authorId, authorName)
      else -> mediaChannel.fetchAuthorCover(authorId, updatedAt, authorName)
    }
}

class AuthorCoverFetcherFactory(
  private val mediaChannel: LissenMediaProvider,
) : Fetcher.Factory<AuthorCoverKey> {
  override fun create(
    data: AuthorCoverKey,
    options: Options,
    imageLoader: ImageLoader,
  ): AuthorCoverFetcher =
    AuthorCoverFetcher(
      mediaChannel = mediaChannel,
      authorId = data.authorId,
      updatedAt = data.updatedAt,
      options = options,
      authorName = data.authorName,
    )
}

class AuthorCoverKeyer : Keyer<AuthorCoverKey> {
  override fun key(
    data: AuthorCoverKey,
    options: Options,
  ): String = "author:${data.authorId}:${data.updatedAt ?: 0L}"
}
