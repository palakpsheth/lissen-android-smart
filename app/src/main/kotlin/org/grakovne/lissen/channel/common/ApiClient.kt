package org.grakovne.lissen.channel.common

import android.content.Context
import com.squareup.moshi.Moshi
import okhttp3.Cache
import okhttp3.Interceptor
import org.grakovne.lissen.channel.audiobookshelf.common.api.RefreshScope
import org.grakovne.lissen.channel.audiobookshelf.common.model.user.PersonalizedFeedSeriesAdapter
import org.grakovne.lissen.channel.audiobookshelf.library.model.LibrarySeriesListAdapter
import org.grakovne.lissen.domain.connection.ServerRequestHeader
import org.grakovne.lissen.domain.fixUriScheme
import org.grakovne.lissen.persistence.preferences.ConnectionPreferences
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory

class ApiClient(
  host: String,
  requestHeaders: List<ServerRequestHeader>?,
  session: SessionPreferences,
  connection: ConnectionPreferences,
  context: Context,
  interceptors: List<Interceptor> = emptyList(),
  cache: Cache? = null,
  refreshScope: RefreshScope? = null,
  networkAvailable: (() -> Boolean)? = null,
  hasAlternateHost: () -> Boolean = { false },
  cacheResponses: Boolean = false,
) {
  val httpClient =
    createOkHttpClient(
      requestHeaders = requestHeaders,
      session = session,
      connection = connection,
      context = context,
      interceptors = interceptors,
      cache = cache,
      refreshScope = refreshScope,
      networkAvailable = networkAvailable,
      hasAlternateHost = hasAlternateHost,
      cacheResponses = cacheResponses,
    )

  val retrofit: Retrofit? =
    runCatching {
      Retrofit
        .Builder()
        .baseUrl(host.fixUriScheme())
        .client(httpClient)
        .addConverterFactory(MoshiConverterFactory.create(moshi))
        .build()
    }.getOrNull()

  companion object {
    private val moshi: Moshi =
      Moshi
        .Builder()
        .add(PersonalizedFeedSeriesAdapter())
        .add(LibrarySeriesListAdapter())
        .build()
  }
}
