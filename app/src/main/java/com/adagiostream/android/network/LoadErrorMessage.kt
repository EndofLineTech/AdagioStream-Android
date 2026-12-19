package com.adagiostream.android.network

import com.adagiostream.android.service.account.channelLoadErrorMessage
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApiException
import com.adagiostream.android.service.navidrome.NavidromeApiException
import java.io.IOException

/** Why a library could not be loaded, for the user: never an address or login, which other messages can hold. */
internal fun loadErrorMessage(e: Throwable): String = when (e) {
    is AudiobookshelfApiException, is NavidromeApiException -> e.message.orEmpty()
    is IOException, is IllegalArgumentException -> channelLoadErrorMessage(e)
    else -> "Unexpected error (${e.javaClass.simpleName})"
}
