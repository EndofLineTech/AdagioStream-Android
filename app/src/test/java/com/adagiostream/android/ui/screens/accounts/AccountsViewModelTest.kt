package com.adagiostream.android.ui.screens.accounts

import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.service.account.AccountManager
import com.adagiostream.android.testutil.MainDispatcherRule
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** beads_adagio-295 PO decision: the trash icon asks before deleting. */
@OptIn(ExperimentalCoroutinesApi::class)
class AccountsViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val accountManager = mockk<AccountManager>(relaxed = true)
    private val abs = Account("a1", "My ABS", AccountType.Audiobookshelf(host = "https://abs.example"))
    private val m3u = Account("m1", "My M3U", AccountType.M3U(url = "https://example.com/list.m3u"))

    @Test
    fun `requestDelete shows the dialog without deleting`() = runTest {
        val vm = AccountsViewModel(accountManager)
        vm.requestDelete(abs)
        advanceUntilIdle()
        assertEquals(abs, vm.pendingDelete.value)
        coVerify(exactly = 0) { accountManager.deleteAccount(any()) }
    }

    @Test
    fun `cancel dismisses without deleting`() = runTest {
        val vm = AccountsViewModel(accountManager)
        vm.requestDelete(abs)
        vm.cancelDelete()
        vm.confirmDelete() // no pending target left — must be a no-op
        advanceUntilIdle()
        assertNull(vm.pendingDelete.value)
        coVerify(exactly = 0) { accountManager.deleteAccount(any()) }
    }

    @Test
    fun `confirm deletes the pending account and dismisses`() = runTest {
        val vm = AccountsViewModel(accountManager)
        vm.requestDelete(abs)
        vm.confirmDelete()
        advanceUntilIdle()
        assertNull(vm.pendingDelete.value)
        coVerify(exactly = 1) { accountManager.deleteAccount("a1") }
    }

    @Test
    fun `double confirm deletes exactly once`() = runTest {
        val vm = AccountsViewModel(accountManager)
        vm.requestDelete(abs)
        vm.confirmDelete()
        vm.confirmDelete()
        advanceUntilIdle()
        coVerify(exactly = 1) { accountManager.deleteAccount("a1") }
    }

    @Test
    fun `message warns about downloads only for Audiobookshelf`() {
        val absMsg = deleteAccountMessage(abs)
        assertTrue(absMsg.contains("My ABS"))
        assertTrue(absMsg.contains("downloaded audiobooks and podcast episodes"))
        val m3uMsg = deleteAccountMessage(m3u)
        assertTrue(m3uMsg.contains("My M3U"))
        assertFalse(m3uMsg.contains("download"))
    }
}
