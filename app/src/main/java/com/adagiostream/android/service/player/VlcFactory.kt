package com.adagiostream.android.service.player

import android.content.Context
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.MediaPlayer

/**
 * The only place libVLC instances and players are built (beads_adagio-ir7.10).
 *
 * AdagioStream is audio-only, so every instance runs with `--no-video --no-spu`:
 * video and sub-picture decoders are never created, which removes the decoder
 * attack surface of the CVEs fixed in libVLC 3.0.22/3.0.24. The demuxer still
 * parses every track in the container; only decoding is skipped.
 * `--no-sub-autodetect-file` stops libVLC from opening sidecar subtitle files.
 * `--verbose=-1` turns off libVLC's own lines in Android's log: its errors name the stream's whole address, login
 * included, in release builds too (beads_adagio-hgd).
 * [VlcFactoryTest] flags (best-effort source scan) direct LibVLC/MediaPlayer construction elsewhere.
 */
object VlcFactory {
    val AUDIO_ONLY = listOf("--no-video", "--no-spu", "--no-sub-autodetect-file", "--verbose=-1")

    /** Caller options first, audio-only flags last: libVLC lets the last occurrence win. */
    fun options(extra: List<String>): List<String> = extra + AUDIO_ONLY

    fun libVLC(context: Context, extra: List<String>): LibVLC = LibVLC(context, options(extra))

    fun mediaPlayer(libVLC: LibVLC): MediaPlayer = MediaPlayer(libVLC)
}
