package org.grakovne.lissen.persistence.preferences

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.grakovne.lissen.common.AudioFocusLossPolicy
import org.grakovne.lissen.common.ColorScheme
import org.grakovne.lissen.common.LibraryGrouping
import org.grakovne.lissen.common.NetworkTypeAutoCache
import org.grakovne.lissen.domain.EqualizerSettings
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.SeekTime
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.makeDownloadOption
import org.grakovne.lissen.domain.makeId
import org.grakovne.lissen.playback.PlaybackGeometry
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SettingsBackupManager
  @Inject
  constructor(
    private val appearance: AppearancePreferences,
    private val playback: PlaybackPreferences,
    private val library: LibraryPreferences,
    private val download: DownloadPreferences,
    private val connection: ConnectionPreferences,
    private val diagnostics: DiagnosticsPreferences,
  ) {
    fun exportSettings(): SettingsBackup {
      val timerDto = playback.getDefaultTimerOption()?.toDto()

      return SettingsBackup(
        colorScheme = appearance.getColorScheme().name,
        materialYouEnabled = appearance.getMaterialYouColors(),
        playbackSpeed = playback.getPlaybackSpeed(),
        volumeBoost = playback.getPlaybackVolumeBoost(),
        seekTime = playback.getSeekTime(),
        rewindOnPause = playback.getRewindOnPause(),
        equalizer = playback.getEqualizer(),
        audioFocusLossPolicy = playback.getAudioFocusLossPolicy().name,
        softwareCodecsEnabled = playback.getSoftwareCodecsEnabled(),
        hideCompleted = library.getHideCompleted(),
        libraryViewSettings = library.getLibraryViewSettings(),
        libraryGrouping = library.getLibraryGrouping(library.activeLibraryId()).name,
        libraryGroupings = library.getLibraryGroupings().mapValues { (_, grouping) -> grouping.name },
        libraryOrdering = library.getLibraryOrdering(LibraryGrouping.NONE),
        libraryOrderings = library.getLibraryOrderings().mapKeys { (grouping, _) -> grouping.name },
        autoDownloadOptionId = download.getAutoDownloadOption().makeId(),
        autoDownloadNetworkType = download.getAutoDownloadNetworkType().name,
        autoDownloadLibraryTypes = download.getAutoDownloadLibraryTypes().map { it.name },
        autoDownloadDelayed = download.getAutoDownloadDelayed(),
        downloadChaptersCount = download.getDownloadChaptersCount(),
        defaultSleepTimerType = timerDto?.type,
        defaultSleepTimerMinutes = timerDto?.minutes,
        defaultSleepTimerCount = timerDto?.count,
        sleepTimerSettings = playback.getSleepTimerSettings(),
        smartSleepLearnedState =
          playback
            .getSmartSleepLearnedState()
            .copy(lastUnrescuedExpiry = null)
            .takeIf { it != SmartSleepLearnedState.Empty },
        crashReportingEnabled = diagnostics.getAcraEnabled(),
        activityLoggingEnabled = diagnostics.isActivityLoggingEnabled(),
        forceCacheEnabled = library.isForceCache(),
        bypassSsl = connection.getSslBypass(),
        userAgent = connection.getUserAgent(),
        customHeaders = connection.getCustomHeaders(),
        localUrls = connection.getLocalUrls(),
      )
    }

    fun importSettings(backup: SettingsBackup) {
      backup.colorScheme
        ?.let { runCatching { ColorScheme.valueOf(it) }.getOrNull() }
        ?.let { appearance.saveColorScheme(it) }

      backup.materialYouEnabled?.let { appearance.saveMaterialYouColors(it) }
      backup.playbackSpeed
        ?.takeIf { it.isFinite() }
        ?.let { playback.savePlaybackSpeed(PlaybackGeometry.clampPlaybackSpeed(it)) }
      backup.volumeBoost?.let { playback.savePlaybackVolumeBoost(it.coerceIn(MIN_VOLUME_BOOST_DB, MAX_VOLUME_BOOST_DB)) }
      backup.seekTime?.let {
        playback.saveSeekTime(
          SeekTime(
            rewind = it.rewind.coerceIn(MIN_SEEK_SECONDS, MAX_SEEK_SECONDS),
            forward = it.forward.coerceIn(MIN_SEEK_SECONDS, MAX_SEEK_SECONDS),
          ),
        )
      }
      backup.rewindOnPause?.let { playback.saveRewindOnPause(it) }
      backup.equalizer?.let { eq ->
        val sanitizedGains =
          eq.gains
            .take(MAX_EQUALIZER_BANDS)
            .map { it.coerceIn(MIN_EQUALIZER_GAIN_DB, MAX_EQUALIZER_GAIN_DB) }
        playback.saveEqualizer(EqualizerSettings(gains = sanitizedGains))
      }

      backup.audioFocusLossPolicy
        ?.let { runCatching { AudioFocusLossPolicy.valueOf(it) }.getOrNull() }
        ?.let { playback.saveAudioFocusLossPolicy(it) }

      backup.softwareCodecsEnabled?.let { playback.saveSoftwareCodecsEnabled(it) }
      backup.hideCompleted?.let { library.saveHideCompleted(it) }
      backup.libraryViewSettings?.let { library.saveLibraryViewSettings(it) }

      val restoredGroupings =
        backup.libraryGroupings
          ?.mapNotNull { (libraryId, name) -> runCatching { LibraryGrouping.valueOf(name) }.getOrNull()?.let { libraryId to it } }
          ?.toMap()

      restoredGroupings?.let { library.saveLibraryGroupings(it) }

      val activeLibraryId = library.activeLibraryId()

      if (activeLibraryId != null && activeLibraryId !in restoredGroupings.orEmpty()) {
        backup.libraryGrouping
          ?.let { runCatching { LibraryGrouping.valueOf(it) }.getOrNull() }
          ?.let { library.saveLibraryGrouping(activeLibraryId, it) }
      }

      if (backup.libraryOrderings != null || backup.libraryOrdering != null) {
        val restoredOrderings =
          backup.libraryOrderings
            ?.mapNotNull { (groupingName, config) ->
              val grouping = runCatching { LibraryGrouping.valueOf(groupingName) }.getOrNull()
              if (grouping != null && config != null) grouping to config else null
            }?.toMap()
            .orEmpty()
        val mergedOrderings =
          if (LibraryGrouping.NONE !in restoredOrderings && backup.libraryOrdering != null) {
            restoredOrderings + (LibraryGrouping.NONE to backup.libraryOrdering)
          } else {
            restoredOrderings
          }
        library.saveLibraryOrderings(mergedOrderings)
      }
      backup.autoDownloadOptionId?.let { download.saveAutoDownloadOption(it.makeDownloadOption()) }

      backup.autoDownloadNetworkType
        ?.let { runCatching { NetworkTypeAutoCache.valueOf(it) }.getOrNull() }
        ?.let { download.saveAutoDownloadNetworkType(it) }

      backup.autoDownloadLibraryTypes?.let { types ->
        download.saveAutoDownloadLibraryTypes(types.mapNotNull { runCatching { LibraryType.valueOf(it) }.getOrNull() })
      }

      backup.autoDownloadDelayed?.let { download.saveAutoDownloadDelayed(it) }
      backup.downloadChaptersCount?.let {
        download.saveDownloadChaptersCount(it.coerceIn(MIN_DOWNLOAD_CHAPTERS_COUNT, MAX_DOWNLOAD_CHAPTERS_COUNT))
      }

      if (backup.defaultSleepTimerType != null) {
        val validMinutes =
          backup.defaultSleepTimerMinutes
            ?.takeIf { it > 0 }
            ?.coerceAtMost(MAX_SLEEP_TIMER_MINUTES)
        val validCount =
          backup.defaultSleepTimerCount
            ?.takeIf { it > 0 }
            ?.coerceAtMost(MAX_SLEEP_TIMER_CHAPTERS)
        TimerOptionDto(
          type = backup.defaultSleepTimerType,
          minutes = validMinutes,
          count = validCount,
        ).toTimerOption()
          ?.let { playback.saveDefaultTimerOption(it) }
      }

      backup.sleepTimerSettings?.let { playback.saveSleepTimerSettings(it) }
      backup.smartSleepLearnedState?.let { playback.saveSmartSleepLearnedState(it.clamped()) }

      backup.crashReportingEnabled?.let { diagnostics.saveAcraEnabled(it) }
      backup.activityLoggingEnabled?.let { diagnostics.saveActivityLoggingEnabled(it) }

      backup.forceCacheEnabled?.let {
        when (it) {
          true -> library.enableForceCache()
          false -> library.disableForceCache()
        }
      }

      backup.bypassSsl?.let { connection.saveSslBypass(it) }
      backup.userAgent
        ?.let(::sanitizeImportedUserAgent)
        ?.takeIf { it.isNotEmpty() }
        ?.let { connection.saveUserAgent(it) }
      backup.customHeaders?.let { headers ->
        val sanitizedHeaders =
          headers
            .asSequence()
            .map {
              it.copy(
                name = sanitizeImportedHeaderName(it.name),
                value = sanitizeImportedHeaderValue(it.value),
              )
            }.filter { it.name.isNotEmpty() && it.value.isNotEmpty() }
            .distinctBy { it.name }
            .take(MAX_CUSTOM_HEADERS)
            .toList()
        connection.saveCustomHeaders(sanitizedHeaders)
      }
      backup.localUrls?.let { urls ->
        val sanitizedUrls =
          urls
            .asSequence()
            .map { it.copy(route = sanitizeImportedRoute(it.route)) }
            .filter { isSafeImportedLocalUrl(it.route) }
            .distinctBy { it.route }
            .take(MAX_LOCAL_URLS)
            .toList()
        connection.saveLocalUrls(sanitizedUrls)
      }
    }

    companion object {
      private const val MIN_VOLUME_BOOST_DB = 0
      private const val MAX_VOLUME_BOOST_DB = 25
      private const val MIN_SEEK_SECONDS = 1
      private const val MAX_SEEK_SECONDS = 600
      private const val MAX_EQUALIZER_BANDS = 32
      private const val MIN_EQUALIZER_GAIN_DB = -30
      private const val MAX_EQUALIZER_GAIN_DB = 30
      private const val MIN_DOWNLOAD_CHAPTERS_COUNT = 1
      private const val MAX_DOWNLOAD_CHAPTERS_COUNT = 1_000
      private const val MAX_SLEEP_TIMER_MINUTES = 1_440
      private const val MAX_SLEEP_TIMER_CHAPTERS = 1_000
      private const val MAX_USER_AGENT_LENGTH = 512
      private const val MAX_CUSTOM_HEADERS = 50
      private const val MAX_HEADER_NAME_LENGTH = 256
      private const val MAX_HEADER_VALUE_LENGTH = 4_096
      private const val MAX_LOCAL_URLS = 20
      private const val MAX_DNS_LABEL_LENGTH = 63

      private val INVALID_HEADER_NAME_CHARS = Regex("[^!#\$%&'*+\\-.^_`|~0-9A-Za-z]")

      private val PRIVATE_HOST_SUFFIXES =
        listOf(
          ".local",
          ".lan",
          ".internal",
          ".home.arpa",
          ".localdomain",
        )

      internal fun sanitizeImportedHeaderName(raw: String): String =
        raw
          .replace(INVALID_HEADER_NAME_CHARS, "")
          .trim()
          .take(MAX_HEADER_NAME_LENGTH)

      internal fun sanitizeImportedHeaderValue(raw: String): String =
        raw
          .filter { it in '\u0020'..'\u007E' }
          .trim()
          .take(MAX_HEADER_VALUE_LENGTH)

      internal fun sanitizeImportedUserAgent(raw: String): String =
        raw
          .filter { it == '\t' || it in '\u0020'..'\u007E' }
          .trim()
          .take(MAX_USER_AGENT_LENGTH)

      private fun sanitizeImportedRoute(raw: String): String =
        raw
          .filter { it in '\u0020'..'\u007E' }
          .trim()

      internal fun isSafeImportedLocalUrl(route: String): Boolean {
        if (!route.startsWith("http://", ignoreCase = true) && !route.startsWith("https://", ignoreCase = true)) {
          return false
        }
        val url = route.toHttpUrlOrNull() ?: return false
        if (url.scheme != "http" && url.scheme != "https") return false
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return false
        return isPrivateOrLocalHost(url.host)
      }

      internal fun isPrivateOrLocalHost(rawHost: String): Boolean {
        val host =
          rawHost
            .trim()
            .removeSurrounding("[", "]")
            .substringBefore('%')
            .trimEnd('.')
            .lowercase(Locale.ROOT)
        if (host.isEmpty()) return false

        if (':' in host) {
          val groups = parseIpv6Groups(host) ?: return false
          return isPrivateOrLocalIpv6Groups(groups)
        }

        val ipv4 = parseIpv4Octets(host)
        if (ipv4 != null) {
          return isPrivateOrLocalIpv4Octets(ipv4[0], ipv4[1])
        }

        val labels = host.split('.')
        if (labels.any { it.isEmpty() } || labels.last().all(Char::isDigit)) return false

        if (host == "localhost" || host.endsWith(".localhost")) return true
        if (PRIVATE_HOST_SUFFIXES.any { suffix -> host.endsWith(suffix) && host.length > suffix.length }) {
          return true
        }

        // Single-label LAN hostnames resolved via local router search domain (e.g. "audiobookshelf", "nas")
        if (labels.size == 1) {
          val label = labels[0]
          if (label.startsWith("0x") && label.length > 2 && label.drop(2).all { it in '0'..'9' || it in 'a'..'f' }) {
            return false
          }
          return label.length in 1..MAX_DNS_LABEL_LENGTH &&
            label.first() != '-' &&
            label.last() != '-' &&
            label.any { it in 'a'..'z' } &&
            label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
        }

        return false
      }

      private fun parseIpv4Octets(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val octets = IntArray(4)
        for (i in 0 until 4) {
          val part = parts[i]
          if (part.isEmpty() || part.length > 3 || !part.all(Char::isDigit)) return null
          if (part.length > 1 && part[0] == '0') return null
          val value = part.toIntOrNull() ?: return null
          if (value !in 0..255) return null
          octets[i] = value
        }
        return octets
      }

      private fun isPrivateOrLocalIpv4Octets(
        b0: Int,
        b1: Int,
      ): Boolean =
        b0 == 10 ||
          (b0 == 172 && b1 in 16..31) ||
          (b0 == 192 && b1 == 168) ||
          b0 == 127 ||
          (b0 == 169 && b1 == 254) ||
          (b0 == 100 && b1 in 64..127)

      private fun parseIpv6Groups(host: String): IntArray? {
        val doubleColonCount = host.windowed(2).count { it == "::" }
        if (doubleColonCount > 1 || ":::" in host) return null

        val halves = host.split("::", limit = 2)
        val leftTokens = if (halves[0].isEmpty()) emptyList() else halves[0].split(':')
        val rightTokens =
          if (halves.size == 2 && halves[1].isNotEmpty()) {
            halves[1].split(':')
          } else {
            emptyList()
          }

        val rightExpanded = expandIpv6Tokens(rightTokens, allowTrailingIpv4 = true) ?: return null
        val leftExpanded =
          expandIpv6Tokens(
            leftTokens,
            allowTrailingIpv4 = halves.size == 1 && rightTokens.isEmpty(),
          ) ?: return null

        val totalGroups = leftExpanded.size + rightExpanded.size
        if (halves.size == 1 && totalGroups != 8) return null
        if (halves.size == 2 && totalGroups >= 8) return null

        val groups = IntArray(8)
        leftExpanded.forEachIndexed { index, value -> groups[index] = value }
        val rightOffset = 8 - rightExpanded.size
        rightExpanded.forEachIndexed { index, value -> groups[rightOffset + index] = value }
        return groups
      }

      private fun expandIpv6Tokens(
        tokens: List<String>,
        allowTrailingIpv4: Boolean,
      ): List<Int>? {
        if (tokens.isEmpty()) return emptyList()
        val result = ArrayList<Int>(tokens.size + 1)
        for ((index, token) in tokens.withIndex()) {
          if (allowTrailingIpv4 && index == tokens.lastIndex && '.' in token) {
            val ipv4 = parseIpv4Octets(token) ?: return null
            result += (ipv4[0] shl 8) or ipv4[1]
            result += (ipv4[2] shl 8) or ipv4[3]
          } else {
            if (token.isEmpty() || token.length > 4) return null
            val group = token.toIntOrNull(16) ?: return null
            if (group !in 0..0xffff) return null
            result += group
          }
        }
        return result
      }

      private fun isPrivateOrLocalIpv6Groups(groups: IntArray): Boolean {
        if (groups.all { it == 0 }) return false
        val firstFiveZero = (0..4).all { groups[it] == 0 }
        // ::1 loopback
        if (firstFiveZero && groups[5] == 0 && groups[6] == 0 && groups[7] == 1) return true
        // ::ffff:a.b.c.d IPv4-mapped or ::a.b.c.d IPv4-compatible
        if (firstFiveZero && (groups[5] == 0xffff || groups[5] == 0)) {
          val b0 = (groups[6] ushr 8) and 0xff
          val b1 = groups[6] and 0xff
          return isPrivateOrLocalIpv4Octets(b0, b1)
        }
        // fc00::/7 Unique Local Address or fe80::/10 Link-Local
        return (groups[0] and 0xfe00) == 0xfc00 || (groups[0] and 0xffc0) == 0xfe80
      }
    }
  }
