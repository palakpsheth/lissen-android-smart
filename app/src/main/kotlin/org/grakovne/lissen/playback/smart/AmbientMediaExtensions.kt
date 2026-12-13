package org.grakovne.lissen.playback.smart

import androidx.media3.common.MediaItem
import androidx.media3.common.Player

fun MediaItem?.isAmbientMedia(): Boolean = this?.mediaId?.startsWith(AMBIENT_MEDIA_ID_PREFIX) == true

fun Player.isAmbientMediaActive(): Boolean = currentMediaItem.isAmbientMedia()
