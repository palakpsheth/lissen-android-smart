package org.grakovne.lissen.content.cache.persistent

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import org.grakovne.lissen.R
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.LibraryType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ContentCachingNotificationServiceTest {
  @get:Rule
  val notificationPermissionRule: GrantPermissionRule =
    GrantPermissionRule.grant(Manifest.permission.POST_NOTIFICATIONS)

  private lateinit var context: Context
  private lateinit var notificationManager: NotificationManager
  private lateinit var notificationService: ContentCachingNotificationService

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    notificationManager = context.getSystemService(NotificationManager::class.java)
    notificationService = ContentCachingNotificationService(context, DownloadNotificationFormatter())
    notificationService.cancel()
  }

  @After
  fun tearDown() {
    notificationService.cancel()
  }

  @Test
  fun activeDownloadNotificationIncludesPercentSpeedEtaQueueIndexAndPauseDeleteActions() {
    val items =
      listOf(
        detailedItem("b1", "Book 1") to CacheState(CacheStatus.Completed, progress = 1.0),
        detailedItem("b2", "Black Ops") to
          CacheState(
            status = CacheStatus.Caching,
            progress = 0.42,
            bytesDone = 420,
            bytesTotal = 1_000,
            bytesPerSecond = 3_200_000,
            etaSeconds = 725,
          ),
        detailedItem("b3", "Book 3") to
          CacheState(
            status = CacheStatus.Caching,
            progress = 0.0,
            bytesDone = 0,
            bytesTotal = 1_000,
          ),
      )

    val notification = notificationService.updateCachingNotification(items, force = true)
    val posted = awaitActiveNotification { titleOf(it).contains("Black Ops") }

    val title = titleOf(notification)
    val text = textOf(notification)

    assertTrue("Expected book title in '$title'", title.contains("Black Ops"))
    assertTrue("Expected queue position '2 of 3' in '$title'", title.contains("2 of 3"))
    // 420 / (1_000 + 1_000) across active items b2 + b3
    assertTrue("Expected percent '21%' in '$text'", text.contains("21%"))
    assertTrue("Expected speed '3.2 MB/s' in '$text'", text.contains("3.2 MB/s"))
    assertTrue("Expected ETA '12 min 05 s' in '$text'", text.contains("12 min 05 s"))
    assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
    assertEquals(
      listOf(
        context.getString(R.string.notification_action_pause),
        context.getString(R.string.notification_action_delete),
      ),
      notification.actions.map { it.title.toString() },
    )
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      assertTrue(notification.actions[0].actionIntent.isBroadcast)
      assertTrue(notification.actions[1].actionIntent.isBroadcast)
    }
    assertNotNull(posted)
  }

  @Test
  fun errorNotificationUsesErrorTitleMessageAndRetryDeleteActions() {
    val items =
      listOf(
        detailedItem("b1", "Black Ops") to
          CacheState(
            status = CacheStatus.Error,
            message = "Not enough free space",
          ),
      )

    val notification = notificationService.updateCachingNotification(items, force = true)
    val expectedTitle = context.getString(R.string.notification_content_caching_error_title)
    val posted = awaitActiveNotification { titleOf(it) == expectedTitle }

    assertEquals(expectedTitle, titleOf(notification))
    assertEquals("Not enough free space", textOf(notification))
    assertEquals(0, notification.flags and Notification.FLAG_ONGOING_EVENT)
    assertEquals(
      listOf(
        context.getString(R.string.notification_action_retry),
        context.getString(R.string.notification_action_delete),
      ),
      notification.actions.map { it.title.toString() },
    )
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      assertTrue(notification.actions[0].actionIntent.isBroadcast)
      assertTrue(notification.actions[1].actionIntent.isBroadcast)
    }
    assertNotNull(posted)
  }

  private fun awaitActiveNotification(predicate: (Notification) -> Boolean): Notification {
    val deadline = SystemClock.elapsedRealtime() + 2_500L
    while (SystemClock.elapsedRealtime() < deadline) {
      val match =
        notificationManager
          .activeNotifications
          .firstOrNull { it.id == ContentCachingNotificationService.NOTIFICATION_ID && predicate(it.notification) }
          ?.notification
      if (match != null) return match
      SystemClock.sleep(50L)
    }
    throw AssertionError("Timed out waiting for notification ${ContentCachingNotificationService.NOTIFICATION_ID}")
  }

  private fun titleOf(notification: Notification): String =
    notification.extras
      .getCharSequence(Notification.EXTRA_TITLE)
      ?.toString()
      .orEmpty()

  private fun textOf(notification: Notification): String =
    notification.extras
      .getCharSequence(Notification.EXTRA_TEXT)
      ?.toString()
      .orEmpty()

  private fun detailedItem(
    id: String,
    title: String,
  ) = DetailedItem(
    id = id,
    title = title,
    subtitle = null,
    author = null,
    narrator = null,
    publisher = null,
    series = emptyList(),
    year = null,
    abstract = null,
    files = emptyList(),
    chapters = emptyList(),
    progress = null,
    libraryId = "lib-1",
    libraryType = LibraryType.LIBRARY,
    localProvided = false,
    createdAt = 0L,
    updatedAt = 0L,
  )
}
