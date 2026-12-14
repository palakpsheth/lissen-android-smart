package org.grakovne.lissen.ui.screens.common

import org.grakovne.lissen.domain.AllItemsDownloadOption
import org.grakovne.lissen.domain.CurrentItemDownloadOption
import org.grakovne.lissen.domain.DownloadOption
import org.grakovne.lissen.domain.NumberItemDownloadOption
import org.grakovne.lissen.domain.RemainingItemsDownloadOption
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class DownloadOptionSliderMappingTest {
  private fun countOf(option: DownloadOption?): Int {
    assertInstanceOf(NumberItemDownloadOption::class.java, option)
    return (option as NumberItemDownloadOption).itemsNumber
  }

  @Test
  fun `slider minimum maps to disabled`() = assertNull(DOWNLOAD_OPTION_OFF.toDownloadOption())

  @Test
  fun `slider count maps to NumberItemDownloadOption`() {
    assertEquals(1, countOf(1.toDownloadOption()))
    assertEquals(7, countOf(7.toDownloadOption()))
    assertEquals(DOWNLOAD_OPTION_ALL - 1, countOf((DOWNLOAD_OPTION_ALL - 1).toDownloadOption()))
  }

  @Test
  fun `slider maximum maps to AllItemsDownloadOption`() = assertEquals(AllItemsDownloadOption, DOWNLOAD_OPTION_ALL.toDownloadOption())

  @Test
  fun `disabled option maps to slider minimum`() = assertEquals(DOWNLOAD_OPTION_OFF, null.toSliderValue())

  @Test
  fun `current item maps to one`() = assertEquals(1, CurrentItemDownloadOption.toSliderValue())

  @Test
  fun `all items option maps to slider maximum`() = assertEquals(DOWNLOAD_OPTION_ALL, AllItemsDownloadOption.toSliderValue())

  @Test
  fun `remaining items option maps to slider maximum`() = assertEquals(DOWNLOAD_OPTION_ALL, RemainingItemsDownloadOption.toSliderValue())

  @Test
  fun `legacy number item above maximum is clamped`() = assertEquals(DOWNLOAD_OPTION_ALL, NumberItemDownloadOption(5000).toSliderValue())

  @Test
  fun `legacy maximum count reads back as all items`() =
    assertEquals(AllItemsDownloadOption, NumberItemDownloadOption(DOWNLOAD_OPTION_ALL).toSliderValue().toDownloadOption())

  @Test
  fun `all items selection roundtrips through slider value`() =
    assertEquals(AllItemsDownloadOption, AllItemsDownloadOption.toSliderValue().toDownloadOption())
}
