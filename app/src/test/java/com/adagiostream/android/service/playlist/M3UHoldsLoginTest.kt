package com.adagiostream.android.service.playlist

import com.adagiostream.android.service.playlist.CustomPlaylistManager.Companion.m3uHoldsLogin
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** parity-ycn: any line of a shared M3U with a login, not only the stream address, asks before sharing. */
class M3UHoldsLoginTest {
    private fun file(extinf: String, url: String = "https://radio.example/stream.mp3") = "#EXTM3U\n$extinf\n$url\n"

    @Test
    fun extinfWithLoginLogo() {
        assertTrue(m3uHoldsLogin(file("""#EXTINF:-1 tvg-logo="https://cdn.example/logo.png?token=abc123" group-title="Radio",Jazz""")))
        assertTrue(m3uHoldsLogin(file("""#EXTINF:-1 tvg-logo="http://bob:s3cret@cdn.example/logo.png" group-title="Radio",Jazz""")))
    }

    @Test
    fun encodedLogin() {
        assertTrue(m3uHoldsLogin(file("#EXTINF:-1 group-title=\"Radio\",Jazz", "http://bob%3As3cret%40iptv.example/live/1.ts")))
        assertTrue(m3uHoldsLogin(file("#EXTINF:-1 group-title=\"Radio\",Jazz", "https://radio.example/play?u=http%3A%2F%2Fbob%3As3cret%40iptv.example%2Fx")))
    }

    @Test
    fun subsonicQuery() {
        assertTrue(m3uHoldsLogin(file("#EXTINF:-1 group-title=\"Music\",Song", "https://music.example/rest/stream?id=1&u=bob&t=abc123&s=salt")))
    }

    @Test
    fun ordinaryExtinf_noLogin() {
        assertFalse(m3uHoldsLogin(file("""#EXTINF:-1 tvg-logo="https://cdn.example/logo.png" group-title="Jazz & Blues",Smooth Jazz 24/7""")))
    }
}
