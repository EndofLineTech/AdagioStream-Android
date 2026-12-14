package com.adagiostream.android.service.player

import android.content.Context
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.MediaPlayer

/**
 * The only place libVLC instances and players are built (beads_adagio-ir7.10).
 *
 * AdagioStream is audio-only, so every instance runs with `--no-video --no-spu`:
 * the video decode and sub-picture stages never run, which removes the attack
 * surface of the CVEs fixed in libVLC 3.0.22/3.0.24 in those paths.
 * VlcFactoryTest fails the build if `LibVLC(` or `MediaPlayer(` appears anywhere else.
 */
object VlcFactory {
    val AUDIO_ONLY = listOf("--no-video", "--no-spu")

    /** Caller options first, audio-only flags last: libVLC lets the last occurrence win. */
    fun options(extra: List<String>): List<String> = extra + AUDIO_ONLY

    fun libVLC(context: Context, extra: List<String>): LibVLC = LibVLC(context, options(extra))

    fun mediaPlayer(libVLC: LibVLC): MediaPlayer = MediaPlayer(libVLC)
}
