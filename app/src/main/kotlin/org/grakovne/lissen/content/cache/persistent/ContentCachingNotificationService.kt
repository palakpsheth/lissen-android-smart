package org.grakovne.lissen.content.cache.persistent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import dagger.hilt.android.qualifiers.ApplicationContext
import org.grakovne.lissen.R
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.DetailedItem
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ContentCachingNotificationService
  @Inject
  constructor(
    @param:ApplicationContext private val context: Context,
    private val formatter: DownloadNotificationFormatter,
  ) {
    constructor(context: Context) : this(context, DownloadNotificationFormatter())

    private val service = context.getSystemService(NotificationManager::class.java)
    private val lock = Any()

    @Volatile
    private var cachedChannelId: String? = null

    private var lastNotifiedAtMillis: Long = 0L
    private var lastNotifiedAction: DownloadNotificationAction? = null
    private var lastNotifiedPaused: Boolean? = null
    private var lastNotifiedError: Boolean? = null
    private var lastNotifiedTitle: String? = null

    fun cancel() {
      synchronized(lock) {
        lastNotifiedAtMillis = 0L
        lastNotifiedAction = null
        lastNotifiedPaused = null
        lastNotifiedError = null
        lastNotifiedTitle = null
      }
      service.cancel(NOTIFICATION_ID)
    }

    fun buildMinimalForegroundNotification(): Notification {
      val channelId = ensureNotificationChannel()
      return Notification
        .Builder(context, channelId)
        .setContentTitle(context.getString(R.string.notification_content_caching_title))
        .setSmallIcon(R.drawable.ic_downloading)
        .setOngoing(false)
        .setOnlyAlertOnce(true)
        .build()
    }

    fun updateCachingNotification(
      items: List<Pair<DetailedItem, CacheState>>,
      force: Boolean = false,
    ): Notification {
      val content = formatter.format(items)
      val channelId = ensureNotificationChannel()
      val isOngoing = !content.paused && !content.error && items.any { it.second.status == CacheStatus.Caching }
      val titleText = buildTitle(content)
      val bodyText = buildBody(content)

      val builder =
        Notification
          .Builder(context, channelId)
          .setContentTitle(titleText)
          .setContentText(bodyText)
          .setSmallIcon(R.drawable.ic_downloading)
          .setOngoing(isOngoing)
          .setOnlyAlertOnce(true)

      if (!content.error && (isOngoing || content.paused)) {
        when {
          content.indeterminate -> builder.setProgress(100, 0, true)
          content.percent != null -> builder.setProgress(100, content.percent, false)
        }
      }

      if (items.isNotEmpty()) {
        builder.addAction(buildPrimaryAction(content.action))
        if (content.showDelete) {
          builder.addAction(
            buildBroadcastAction(
              label = context.getString(R.string.notification_action_delete),
              action = ContentCachingService.ACTION_DELETE_DOWNLOADS,
              requestCode = REQUEST_CODE_DELETE,
            ),
          )
        }
      }

      val notification = builder.build()
      val shouldNotify =
        synchronized(lock) {
          val now = System.currentTimeMillis()
          val stateChanged =
            force ||
              content.action != lastNotifiedAction ||
              content.paused != lastNotifiedPaused ||
              content.error != lastNotifiedError ||
              titleText != lastNotifiedTitle
          if (stateChanged || now - lastNotifiedAtMillis >= PROGRESS_THROTTLE_MS) {
            lastNotifiedAtMillis = now
            lastNotifiedAction = content.action
            lastNotifiedPaused = content.paused
            lastNotifiedError = content.error
            lastNotifiedTitle = titleText
            true
          } else {
            false
          }
        }

      if (shouldNotify) {
        service.notify(NOTIFICATION_ID, notification)
      }
      return notification
    }

    fun updateErrorNotification(message: String? = null): Notification {
      val channelId = ensureNotificationChannel()
      val description =
        message?.takeIf { it.isNotBlank() }
          ?: context.getString(R.string.notification_content_caching_error_description)

      val notification =
        Notification
          .Builder(context, channelId)
          .setContentTitle(context.getString(R.string.notification_content_caching_error_title))
          .setContentText(description)
          .setSmallIcon(R.drawable.ic_downloading)
          .setOngoing(false)
          .setOnlyAlertOnce(true)
          .addAction(
            buildBroadcastAction(
              label = context.getString(R.string.notification_action_retry),
              action = ContentCachingService.ACTION_RETRY_DOWNLOADS,
              requestCode = REQUEST_CODE_RETRY,
            ),
          ).addAction(
            buildBroadcastAction(
              label = context.getString(R.string.notification_action_delete),
              action = ContentCachingService.ACTION_DELETE_DOWNLOADS,
              requestCode = REQUEST_CODE_DELETE,
            ),
          ).build()

      synchronized(lock) {
        lastNotifiedAtMillis = System.currentTimeMillis()
        lastNotifiedAction = DownloadNotificationAction.RETRY
        lastNotifiedPaused = false
        lastNotifiedError = true
      }
      service.notify(NOTIFICATION_ID, notification)
      return notification
    }

    private fun buildTitle(content: DownloadNotificationContent): String {
      if (content.error) {
        return context.getString(R.string.notification_content_caching_error_title)
      }
      val rawTitle = content.title ?: return context.getString(R.string.notification_content_caching_title)
      val baseTitle =
        if (content.paused) {
          rawTitle
        } else {
          context.getString(R.string.notification_content_caching_title_item, rawTitle)
        }
      return if (content.totalCount > 1) {
        val suffix = context.getString(R.string.notification_download_queue_suffix, content.activeIndex, content.totalCount)
        "$baseTitle · $suffix"
      } else {
        baseTitle
      }
    }

    private fun buildBody(content: DownloadNotificationContent): String {
      if (content.error) {
        return content.errorMessage?.takeIf { it.isNotBlank() }
          ?: context.getString(R.string.notification_content_caching_error_description)
      }
      if (content.paused) {
        return if (content.percent != null) {
          context.getString(R.string.notification_download_paused, content.percent)
        } else {
          context.getString(R.string.notification_download_paused_unknown)
        }
      }
      return when {
        content.percent != null && content.speedText != null && content.etaText != null -> {
          context.getString(R.string.notification_download_progress, content.percent, content.speedText, content.etaText)
        }

        content.percent != null && content.speedText != null -> {
          context.getString(R.string.notification_download_progress_no_eta, content.percent, content.speedText)
        }

        content.percent != null -> {
          context.getString(R.string.notification_download_progress_percent, content.percent)
        }

        else -> {
          content.title.orEmpty()
        }
      }
    }

    private fun buildPrimaryAction(action: DownloadNotificationAction): Notification.Action =
      when (action) {
        DownloadNotificationAction.PAUSE -> {
          buildBroadcastAction(
            label = context.getString(R.string.notification_action_pause),
            action = ContentCachingService.ACTION_PAUSE_DOWNLOADS,
            requestCode = REQUEST_CODE_PAUSE,
          )
        }

        DownloadNotificationAction.RESUME -> {
          buildBroadcastAction(
            label = context.getString(R.string.notification_action_resume),
            action = ContentCachingService.ACTION_RESUME_DOWNLOADS,
            requestCode = REQUEST_CODE_RESUME,
          )
        }

        DownloadNotificationAction.RETRY -> {
          buildBroadcastAction(
            label = context.getString(R.string.notification_action_retry),
            action = ContentCachingService.ACTION_RETRY_DOWNLOADS,
            requestCode = REQUEST_CODE_RETRY,
          )
        }
      }

    private fun buildBroadcastAction(
      label: String,
      action: String,
      requestCode: Int,
    ): Notification.Action {
      val intent =
        Intent(context, DownloadActionReceiver::class.java).apply {
          this.action = action
        }
      val pendingIntent =
        PendingIntent.getBroadcast(
          context,
          requestCode,
          intent,
          PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
      return Notification.Action.Builder(null as Icon?, label, pendingIntent).build()
    }

    private fun ensureNotificationChannel(): String {
      cachedChannelId?.let { return it }
      return synchronized(lock) {
        cachedChannelId?.let { return@synchronized it }
        val channel =
          NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notification_content_caching_channel),
            NotificationManager.IMPORTANCE_LOW,
          )
        service.createNotificationChannel(channel)
        cachedChannelId = CHANNEL_ID
        CHANNEL_ID
      }
    }

    companion object {
      const val NOTIFICATION_ID = 2042025
      private const val CHANNEL_ID = "caching_channel"
      private const val PROGRESS_THROTTLE_MS = 1_000L
      private const val REQUEST_CODE_PAUSE = 1001
      private const val REQUEST_CODE_RESUME = 1002
      private const val REQUEST_CODE_DELETE = 1003
      private const val REQUEST_CODE_RETRY = 1004
    }
  }
