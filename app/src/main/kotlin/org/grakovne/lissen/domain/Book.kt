package org.grakovne.lissen.domain

import androidx.annotation.Keep

@Keep
data class Book(
  val id: String,
  val subtitle: String?,
  val series: String?,
  val title: String,
  val author: String?,
  val publishedYear: String? = null,
  val createdAt: Long? = null,
  val updatedAt: Long? = null,
)
