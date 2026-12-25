package org.grakovne.lissen.channel.audiobookshelf.common.api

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
}
