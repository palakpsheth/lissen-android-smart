package org.grakovne.lissen.channel.audiobookshelf.common.api

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ApiCachePolicyTest {
  @Test
  fun `library metadata paths use the metadata ttl`() {
    assertEquals(3_600, ApiCachePolicy.ttlSeconds("/api/libraries"))
    assertEquals(3_600, ApiCachePolicy.ttlSeconds("/api/libraries/lib-1/items"))
    assertEquals(3_600, ApiCachePolicy.ttlSeconds("/api/items/book-1"))
    assertEquals(3_600, ApiCachePolicy.ttlSeconds("/abs/api/libraries"))
    assertEquals(3_600, ApiCachePolicy.ttlSeconds("/api/media"))
  }

  @Test
  fun `progress carrying paths use the progress ttl`() {
    assertEquals(60, ApiCachePolicy.ttlSeconds("/api/me"))
    assertEquals(60, ApiCachePolicy.ttlSeconds("/api/me/progress/book-1"))
    assertEquals(60, ApiCachePolicy.ttlSeconds("/api/libraries/lib-1/personalized"))
    assertEquals(60, ApiCachePolicy.ttlSeconds("/abs/api/me"))
    assertEquals(60, ApiCachePolicy.ttlSeconds("/abs/api/me/progress/book-1"))
    assertEquals(60, ApiCachePolicy.ttlSeconds("/abs/api/libraries/lib-1/personalized"))
  }

  @Test
  fun `progress path predicate`() {
    assertTrue(ApiCachePolicy.isProgressPath("/api/me"))
    assertTrue(ApiCachePolicy.isProgressPath("/api/me/"))
    assertTrue(ApiCachePolicy.isProgressPath("/api/me/progress/book-1"))
    assertTrue(ApiCachePolicy.isProgressPath("/api/libraries/lib-1/personalized"))
    assertTrue(ApiCachePolicy.isProgressPath("/abs/api/me"))
    assertTrue(ApiCachePolicy.isProgressPath("/abs/api/me/progress/book-1"))
    assertTrue(ApiCachePolicy.isProgressPath("/abs/api/libraries/lib-1/personalized"))
    assertFalse(ApiCachePolicy.isProgressPath("/api/libraries/lib-1/items"))
    assertFalse(ApiCachePolicy.isProgressPath("/api/media"))
  }

  @Test
  fun `progress url predicate and ttl treat progress-filtered library queries as progress`() {
    val hideCompletedUrl = "https://abs.example/api/libraries/lib-1/items?filter=progress.bm90LWZpbmlzaGVk".toHttpUrl()
    val notStartedUrl = "https://abs.example/abs/api/libraries/lib-1/items?limit=100&filter=progress.bm90LXN0YXJ0ZWQ%3D".toHttpUrl()
    val personalizedUrl = "https://abs.example/abs/api/libraries/lib-1/personalized".toHttpUrl()
    val seriesFilterUrl = "https://abs.example/api/libraries/lib-1/items?filter=series.c2VyaWVzLTE%3D".toHttpUrl()
    val plainItemsUrl = "https://abs.example/api/libraries/lib-1/items?limit=0&collapseseries=0".toHttpUrl()
    val malformedFilterUrl = "https://abs.example/api/libraries/lib-1/items?filter=progress".toHttpUrl()

    assertTrue(ApiCachePolicy.isProgressUrl(hideCompletedUrl))
    assertTrue(ApiCachePolicy.isProgressUrl(notStartedUrl))
    assertTrue(ApiCachePolicy.isProgressUrl(personalizedUrl))
    assertEquals(60, ApiCachePolicy.ttlSeconds(hideCompletedUrl))
    assertEquals(60, ApiCachePolicy.ttlSeconds(notStartedUrl))
    assertEquals(60, ApiCachePolicy.ttlSeconds(personalizedUrl))

    assertFalse(ApiCachePolicy.isProgressUrl(seriesFilterUrl))
    assertFalse(ApiCachePolicy.isProgressUrl(plainItemsUrl))
    assertFalse(ApiCachePolicy.isProgressUrl(malformedFilterUrl))
    assertEquals(3_600, ApiCachePolicy.ttlSeconds(seriesFilterUrl))
    assertEquals(3_600, ApiCachePolicy.ttlSeconds(plainItemsUrl))
    assertEquals(3_600, ApiCachePolicy.ttlSeconds(malformedFilterUrl))
  }
}
