package com.adagiostream.android.network

import com.adagiostream.android.service.account.channelLoadErrorMessage
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApiException
import com.adagiostream.android.service.navidrome.NavidromeApi
import com.adagiostream.android.service.navidrome.NavidromeApiException
import com.adagiostream.android.service.navidrome.userMessage
import java.io.IOException

/** Why a library could not be loaded, for the user: never an address or login, which other messages can hold. */
internal fun loadErrorMessage(e: Throwable, api: NavidromeApi? = null): String = when (e) {
    // A Subsonic error's message is the server's raw text: filtered like every Navidrome error, against
    // [api]'s login and password when the caller has it (PR #123 review).
    is NavidromeApiException.SubsonicError -> e.userMessage(api)
    is AudiobookshelfApiException, is NavidromeApiException -> e.message.orEmpty()
    is IOException, is IllegalArgumentException -> channelLoadErrorMessage(e)
    else -> "Unexpected error (${e.javaClass.simpleName})"
}
