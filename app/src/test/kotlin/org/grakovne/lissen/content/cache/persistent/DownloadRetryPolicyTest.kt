package org.grakovne.lissen.content.cache.persistent

import org.grakovne.lissen.channel.common.OperationError
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DownloadRetryPolicyTest {
  private val policy = DownloadRetryPolicy()

  @Test
  fun `retry delays are 2s 5s 15s then null`() {
    assertEquals(2_000L, policy.delayForRetry(0))
    assertEquals(5_000L, policy.delayForRetry(1))
    assertEquals(15_000L, policy.delayForRetry(2))
    assertNull(policy.delayForRetry(3))
  }

  @Test
  fun `negative retry index and indices past maxRetries return null`() {
    val capped = DownloadRetryPolicy(maxRetries = 1)
    assertNull(policy.delayForRetry(-1))
    assertEquals(2_000L, capped.delayForRetry(0))
    assertNull(capped.delayForRetry(1))
  }

  @Test
  fun `io and 408 429 5xx are transient`() {
    assertTrue(policy.isTransient(OperationError.NetworkError))
    assertTrue(policy.isTransient(OperationError.InternalError))
    assertTrue(policy.isTransient(OperationError.HttpError(408)))
    assertTrue(policy.isTransient(OperationError.HttpError(429)))
    assertTrue(policy.isTransient(OperationError.HttpError(503)))
  }

  @Test
  fun `400 401 403 404 are permanent`() {
    assertFalse(policy.isTransient(OperationError.HttpError(400)))
    assertFalse(policy.isTransient(OperationError.HttpError(401)))
    assertFalse(policy.isTransient(OperationError.HttpError(403)))
    assertFalse(policy.isTransient(OperationError.HttpError(404)))
    assertFalse(policy.isTransient(OperationError.NotFoundError))
    assertFalse(policy.isTransient(OperationError.Unauthorized))
  }
}
