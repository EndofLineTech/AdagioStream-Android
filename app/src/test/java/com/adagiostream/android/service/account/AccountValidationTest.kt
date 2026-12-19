package com.adagiostream.android.service.account

import com.adagiostream.android.testutil.TestFixtures
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

/** parity-t68.30: iOS ProviderManager.validateProvider wording and retry behaviour for M3U/Xtream. */
@OptIn(ExperimentalCoroutinesApi::class)
class AccountValidationTest {

    @Test
    fun `non-empty channel list passes`() = runTest {
        validateChannelAccount("Mine") { listOf(TestFixtures.makeChannel()) }
    }

    @Test
    fun `empty channel list is rejected with iOS wording`() = runTest {
        val e = runCatching { validateChannelAccount("Mine") { emptyList() } }.exceptionOrNull()
        assertEquals("Mine: playlist returned no channels", e?.message)
    }

    @Test
    fun `failure is retried once after two seconds then reported with the account name`() = runTest {
        var calls = 0
        val e = runCatching {
            validateChannelAccount("Mine") { calls++; throw IOException("HTTP 503") }
        }.exceptionOrNull()
        assertEquals("Mine: HTTP 503", e?.message)
        assertEquals(2, calls)
        assertEquals(2000L, currentTime)
    }

    @Test
    fun `a second attempt that succeeds passes`() = runTest {
        var calls = 0
        validateChannelAccount("Mine") {
            if (calls++ == 0) throw IOException("blip") else listOf(TestFixtures.makeChannel())
        }
    }

    @Test
    fun `credentials in the failure message are redacted`() = runTest {
        val e = runCatching {
            validateChannelAccount("Mine") { throw IOException("failed http://h.example/get.php?username=bob&password=hunter2") }
        }.exceptionOrNull()
        assertEquals(false, e?.message?.contains("hunter2"))
    }

    @Test
    fun `cancellation is not turned into a validation error`() = runTest {
        val e = runCatching {
            validateChannelAccount("Mine") { throw kotlinx.coroutines.CancellationException("x") }
        }.exceptionOrNull()
        assertEquals(true, e is kotlinx.coroutines.CancellationException)
    }
}
