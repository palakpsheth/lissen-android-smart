package org.grakovne.lissen.channel.common

fun OperationError.isTransientFailure(): Boolean =
  when (this) {
    OperationError.NetworkError,
    OperationError.InternalError,
    -> true

    is OperationError.HttpError -> code == 408 || code == 429 || code in 500..599

    else -> false
  }
