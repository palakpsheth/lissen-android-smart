package org.grakovne.lissen.channel.audiobookshelf.common.oauth

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private const val MAX_OAUTH_CODE_LENGTH = 512
private val OAUTH_CODE_PATTERN = Regex("[\\x21-\\x7E]+")

/**
 * Builds the ABS OAuth callback URL, or null when the host is not a valid http(s) URL or the
 * authorization code is not a bounded printable-ASCII string. The host is the user-configured
 * Audiobookshelf server URL (private/LAN addresses are allowed); the code is percent-encoded by
 * [HttpUrl.Builder.addQueryParameter].
 */
internal fun buildOAuthCallbackUrl(
  host: String,
  code: String,
  state: String,
  verifier: String,
): HttpUrl? {
  val base = host.toHttpUrlOrNull() ?: return null
  if (code.isEmpty() || code.length > MAX_OAUTH_CODE_LENGTH) return null
  if (!code.matches(OAUTH_CODE_PATTERN)) return null
  return base
    .newBuilder()
    .addPathSegments("auth/openid/callback")
    .addQueryParameter("state", state)
    .addQueryParameter("code", code)
    .addQueryParameter("code_verifier", verifier)
    .build()
}
