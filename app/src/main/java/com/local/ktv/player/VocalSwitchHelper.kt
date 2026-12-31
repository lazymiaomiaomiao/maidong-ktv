package com.local.ktv.player

import android.media.MediaPlayer
import com.local.ktv.Song

object VocalSwitchHelper {
    @JvmStatic
    fun switchVocal(player: MediaPlayer?, song: Song?, original: Boolean): Boolean {
        if (player == null || song == null || song.accomp <= 0) return false
        return runCatching {
            val volumes = channelVolumes(song, original)
            player.setVolume(volumes[0], volumes[1])
            true
        }.getOrDefault(false)
    }

    @JvmStatic
    fun channelVolumes(song: Song?, original: Boolean): FloatArray = when (song?.accomp) {
        1 -> if (original) floatArrayOf(0f, 1f) else floatArrayOf(1f, 0f)
        2 -> if (original) floatArrayOf(1f, 0f) else floatArrayOf(0f, 1f)
        else -> floatArrayOf(1f, 1f)
    }

    /**
     * 依据 muse.db 的 `songs.accomp` 选择双音轨 TS 的原唱/伴唱轨：
     * - `accomp == 1`（曲库约 2.7%）：第 1 轨(`audioTracks[0]`)=伴唱，第 2 轨(`audioTracks[1]`)=原唱；
     * - `accomp == 2`（曲库约 97.3%，以及缺省值 0）：第 1 轨(`audioTracks[0]`)=原唱，第 2 轨(`audioTracks[1]`)=伴唱。
     */
    @JvmStatic
    fun targetAudioTrackIndex(audioTracks: List<Int>, original: Boolean, accomp: Int): Int? {
        if (audioTracks.size < 2) return null
        val firstIsAccompany = (accomp == 1)
        val wantSecond = if (firstIsAccompany) original else !original
        return if (wantSecond) audioTracks[1] else audioTracks[0]
    }
}
