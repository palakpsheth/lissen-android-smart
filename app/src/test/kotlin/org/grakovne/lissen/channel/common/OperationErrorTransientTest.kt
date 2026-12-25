package org.grakovne.lissen.channel.common

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OperationErrorTransientTest {
  @Test
  fun `network and internal errors are transient`() {
    assertTrue(OperationError.NetworkError.isTransientFailure())
    assertTrue(OperationError.InternalError.isTransientFailure())
  }

  @Test
  fun `http 408 429 and 5xx are transient`() {
    assertTrue(OperationError.HttpError(408).isTransientFailure())
    assertTrue(OperationError.HttpError(429).isTransientFailure())
    assertTrue(OperationError.HttpError(500).isTransientFailure())
    assertTrue(OperationError.HttpError(503).isTransientFailure())
  }

  @Test
  fun `http 4xx other than 408 and 429 are permanent`() {
    assertFalse(OperationError.HttpError(400).isTransientFailure())
    assertFalse(OperationError.HttpError(401).isTransientFailure())
    assertFalse(OperationError.HttpError(404).isTransientFailure())
    assertFalse(OperationError.Unauthorized.isTransientFailure())
    assertFalse(OperationError.NotFoundError.isTransientFailure())
  }
}
