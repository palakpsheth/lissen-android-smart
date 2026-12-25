package org.grakovne.lissen.domain

import androidx.annotation.Keep

@Keep
data class CatalogSeries(
  val id: String,
  val name: String,
  val author: String?,
  val bookCount: Int,
  val coverItemIds: List<String>,
  val description: String?,
)
