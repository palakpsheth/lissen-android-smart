package org.grakovne.lissen.channel.audiobookshelf.common.oauth

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class OAuthCallbackUrlTest {
  @Test
  fun `a valid host and code produce the callback url`() {
    val url = buildOAuthCallbackUrl("https://abs.example.com:8443/audiobookshelf", "abc-123_X", "st", "vf")
    assertEquals(
      "https://abs.example.com:8443/audiobookshelf/auth/openid/callback?state=st&code=abc-123_X&code_verifier=vf",
      url.toString(),
    )
  }

  @Test
  fun `hosts with a trailing slash and a bare host produce one path separator`() {
    assertEquals(
      "https://abs.example.com/audiobookshelf/auth/openid/callback?state=st&code=abc&code_verifier=vf",
      buildOAuthCallbackUrl("https://abs.example.com/audiobookshelf/", "abc", "st", "vf").toString(),
    )
    assertEquals(
      "https://abs.example.com/auth/openid/callback?state=st&code=abc&code_verifier=vf",
      buildOAuthCallbackUrl("https://abs.example.com/", "abc", "st", "vf").toString(),
    )
  }

  @Test
  fun `opaque codes with reserved characters are encoded, not rejected`() {
    assertEquals(
      "https://abs.example.com/auth/openid/callback?state=st&code=abc%2Bdef%2Fghi%3D%3D&code_verifier=vf",
      buildOAuthCallbackUrl("https://abs.example.com", "abc+def/ghi==", "st", "vf").toString(),
    )
    assertEquals(
      "https://abs.example.com/auth/openid/callback?state=st&code=YQ%3D%3D&code_verifier=vf",
      buildOAuthCallbackUrl("https://abs.example.com", "YQ==", "st", "vf").toString(),
    )
    assertEquals(
      "https://abs.example.com/auth/openid/callback?state=st&code=abc%26state%3Devil&code_verifier=vf",
      buildOAuthCallbackUrl("https://abs.example.com", "abc&state=evil", "st", "vf").toString(),
    )
  }

  @Test
  fun `non http hosts are rejected`() {
    listOf("ftp://abs.example.com", "file:///etc/passwd", "not a url", "").forEach {
      assertNull(buildOAuthCallbackUrl(it, "abc", "st", "vf"), "host '$it' must be rejected")
    }
  }

  @Test
  fun `missing, non-printable or oversized codes are rejected`() {
    listOf("", "a b", "abc\ndef", "abc\u0000", "x".repeat(513)).forEach {
      assertNull(buildOAuthCallbackUrl("https://abs.example.com", it, "st", "vf"), "code '$it' must be rejected")
    }
  }

  @Test
  fun `boundary values and plain http hosts are accepted`() {
    assertEquals(
      "https://abs.example.com/auth/openid/callback?state=st&code=%21&code_verifier=vf",
      buildOAuthCallbackUrl("https://abs.example.com", "!", "st", "vf").toString(),
    )
    assertEquals(
      "http://abs.example.com/auth/openid/callback?state=st&code=%7E&code_verifier=vf",
      buildOAuthCallbackUrl("http://abs.example.com", "~", "st", "vf").toString(),
    )
    val longCode = "x".repeat(512)
    assertEquals(
      "https://abs.example.com/auth/openid/callback?state=st&code=$longCode&code_verifier=vf",
      buildOAuthCallbackUrl("https://abs.example.com", longCode, "st", "vf").toString(),
    )
  }

  @Test
  fun `state and verifier are percent-encoded`() {
    assertEquals(
      "https://abs.example.com/auth/openid/callback?state=s%26t&code=abc&code_verifier=v%3Df%2B",
      buildOAuthCallbackUrl("https://abs.example.com", "abc", "s&t", "v=f+").toString(),
    )
  }
}
