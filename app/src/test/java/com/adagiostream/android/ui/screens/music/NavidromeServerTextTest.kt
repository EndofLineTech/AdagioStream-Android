package com.adagiostream.android.ui.screens.music

import com.adagiostream.android.service.navidrome.NavidromeApi
import com.adagiostream.android.service.navidrome.NavidromeApiException
import com.adagiostream.android.service.navidrome.serverText
import com.adagiostream.android.service.navidrome.userMessage
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Test

/** Which server error text may reach the screen (beads_adagio-mod1, -qvab; PR #123 review). */
class NavidromeServerTextTest {
    private fun api(login: String, password: String = "sesame") =
        NavidromeApi(client = OkHttpClient(), host = "https://music.example.test", username = login, password = password)

    private fun shown(text: String, login: String = "listener", password: String = "sesame") =
        NavidromeApiException.SubsonicError(50, text).serverText(api(login, password))

    @Test
    fun `an empty login rejects nothing on its own`() {
        assertEquals("Playlist not found", shown("Playlist not found", login = ""))
        assertEquals("Playlist not found", shown("Playlist not found", login = "  "))
    }

    @Test
    fun `a short login matches only as a whole word`() {
        assertEquals("Playlist not found", shown("Playlist not found", login = "a"))
        assertEquals(null, shown("Not a playlist", login = "a"))
        assertEquals("Administrator rights needed", shown("Administrator rights needed", login = "admin"))
        assertEquals(null, shown("Playlist of Admin is locked", login = "admin"))
        assertEquals(null, shown("Playlist of x.y is locked", login = "x.y"))
    }

    @Test
    fun `Navidrome's standard not-authorized texts are shown`() {
        assertEquals("User not authorized for the given operation", shown("User not authorized for the given operation"))
        assertEquals("User is not authorized for the given operation.", shown("User is not authorized for the given operation."))
    }

    @Test
    fun `a user named by the server is never shown`() {
        assertEquals(null, shown("User bob is not authorized"))
        assertEquals(null, shown("user 'bob' not found"))
        assertEquals(null, shown("Username carol is locked"))
    }

    @Test
    fun `text holding the password is never shown`() {
        assertEquals(null, shown("bad token for sesame1", password = "sesame1"))
        assertEquals(null, shown("bad token for SESAME1", password = "sesame1"))
    }

    @Test
    fun `a user name in form-encoded text is never shown`() {
        assertEquals(null, shown("User+bob+is+not+authorized"))
        assertEquals("User+not+authorized+for+the+given+operation", shown("User+not+authorized+for+the+given+operation"))
    }

    @Test
    fun `loadErrorMessage never shows unfiltered Navidrome server text`() {
        assertEquals(
            "Subsonic error 50.",
            com.adagiostream.android.network.loadErrorMessage(NavidromeApiException.SubsonicError(50, "User bob is not authorized")),
        )
    }

    @Test
    fun `userMessage filters server text the same way`() {
        val e = NavidromeApiException.SubsonicError(50, "Playlist of listener is locked")
        assertEquals("Subsonic error 50.", e.userMessage(api("listener")))
        assertEquals("Subsonic error 70: Playlist not found", NavidromeApiException.SubsonicError(70, "Playlist not found").userMessage(api("listener")))
    }
}
