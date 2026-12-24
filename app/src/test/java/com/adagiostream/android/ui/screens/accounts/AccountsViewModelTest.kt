package com.adagiostream.android.ui.screens.accounts

import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.service.account.AccountManager
import com.adagiostream.android.testutil.MainDispatcherRule
import com.adagiostream.android.service.persistence.AccountsUnreadableException
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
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

    /** parity-t68.67: offered only while the key may be lost, and only after the dialog. */
    @Test
    fun `start over with accounts only is offered while the key may be lost, and asks first`() = runTest {
        val problem = MutableStateFlow<String?>(null)
        every { accountManager.unreadableAccountsError } returns problem
        val vm = AccountsViewModel(accountManager)
        val offered = backgroundScope.launch(mainDispatcherRule.dispatcher) { vm.offersStartOver.collect {} }
        assertFalse(vm.offersStartOver.value)
        problem.value = AccountsUnreadableException.NOT_UNDERSTOOD
        advanceUntilIdle()
        assertFalse("a newer version's accounts: update the app", vm.offersStartOver.value)
        problem.value = AccountsUnreadableException().message
        advanceUntilIdle()
        assertTrue(vm.offersStartOver.value)

        vm.confirmStartOver() // no dialog shown: nothing happens
        vm.requestStartOver()
        assertTrue(vm.confirmingStartOver.value)
        vm.cancelStartOver()
        assertFalse(vm.confirmingStartOver.value)
        advanceUntilIdle()
        coVerify(exactly = 0) { accountManager.startOverWithAccountsOnly() }

        vm.requestStartOver()
        vm.confirmStartOver()
        vm.confirmStartOver()
        advanceUntilIdle()
        assertFalse(vm.confirmingStartOver.value)
        coVerify(exactly = 1) { accountManager.startOverWithAccountsOnly() }
        offered.cancel()
    }

    @Test
    fun `the copy points to the reset where the accounts can't be read`() {
        assertEquals(
            "Your saved accounts can't be read right now. Restart your phone and try again. " +
                "If this keeps happening, start over with accounts only.",
            AccountsUnreadableException().message,
        )
    }
}
