package com.adagiostream.android.ui.screens.setup

import androidx.lifecycle.viewModelScope
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.Channel
import com.adagiostream.android.service.account.AccountManager
import com.adagiostream.android.service.account.AccountValidationException
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.testutil.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** parity-t68.30: first-run setup runs the same pre-save check as Settings. */
@OptIn(ExperimentalCoroutinesApi::class)
class SetupViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val saved = MutableStateFlow(emptyList<Account>())
    private val accountManager = mockk<AccountManager>(relaxed = true) {
        every { accounts } returns saved
        every { allGroupNames } returns MutableStateFlow(emptySet<String>())
        every { channels } returns MutableStateFlow(emptyList())
        every { groups } returns MutableStateFlow(emptyList())
    }

    private fun viewModel() = SetupViewModel(mockk<PersistenceService>(relaxed = true), accountManager).also {
        it.setIsXtream(false)
        it.setName("Mine")
        it.setUrl("https://example.com/list.m3u")
    }

    @Test
    fun `a failed check saves nothing, keeps what was typed and shows the message`() = runTest {
        coEvery { accountManager.validateAccount(any()) } throws
            AccountValidationException("Mine: playlist returned no channels")
        val vm = viewModel()

        vm.saveAccount()
        advanceUntilIdle()

        coVerify(exactly = 0) { accountManager.addAccount(any(), any()) }
        assertEquals("Mine: playlist returned no channels", vm.errorMessage.value)
        assertEquals("https://example.com/list.m3u", vm.url.value)
        assertFalse(vm.isSaving.value)
    }

    @Test
    fun `a passing check adds the account`() = runTest {
        coEvery { accountManager.addAccount(any(), any()) } returns AccountManager.AddAccountResult(0, 0)
        val vm = viewModel()

        vm.saveAccount()
        advanceUntilIdle()

        coVerify(exactly = 1) { accountManager.validateAccount(any()) }
        coVerify(exactly = 1) { accountManager.addAccount(any(), true) }
    }

    @Test
    fun `cancel that lands as the check passes saves nothing`() = runTest {
        val gate = CompletableDeferred<Unit>()
        lateinit var vm: SetupViewModel
        coEvery { accountManager.validateAccount(any()) } coAnswers { gate.await(); vm.cancelSave() }
        vm = viewModel()

        vm.saveAccount()
        gate.complete(Unit)
        advanceUntilIdle()

        coVerify(exactly = 0) { accountManager.addAccount(any(), any()) }
        assertNull(vm.errorMessage.value)
    }

    @Test
    fun `once the check passed cancel no longer stops the save`() = runTest {
        val gate = CompletableDeferred<Unit>()
        coEvery { accountManager.addAccount(any(), any()) } coAnswers {
            gate.await()
            AccountManager.AddAccountResult(0, 0)
        }
        val vm = viewModel()

        vm.saveAccount()
        advanceUntilIdle()
        assertFalse(vm.canCancelSave.value)
        vm.cancelSave()
        vm.viewModelScope.cancel()
        gate.complete(Unit)
        advanceUntilIdle()

        assertTrue(vm.setupComplete.value)
        assertFalse(vm.isSaving.value)
    }

    @Test
    fun `back during the check cancels it and shows no error`() = runTest {
        val gate = CompletableDeferred<Unit>()
        coEvery { accountManager.validateAccount(any()) } coAnswers { gate.await() }
        val vm = viewModel()
        vm.goToAccountDetails()

        vm.saveAccount()
        vm.goBack()
        gate.complete(Unit)
        advanceUntilIdle()

        coVerify(exactly = 0) { accountManager.addAccount(any(), any()) }
        assertEquals(SetupStep.CONNECTION_TYPE, vm.currentStep.value)
        assertFalse(vm.isSaving.value)
        assertNull(vm.errorMessage.value)
    }

    @Test
    fun `a second save while one is running is ignored`() = runTest {
        coEvery { accountManager.addAccount(any(), any()) } returns AccountManager.AddAccountResult(0, 0)
        val gate = CompletableDeferred<Unit>()
        coEvery { accountManager.validateAccount(any()) } coAnswers { gate.await() }
        val vm = viewModel()

        vm.saveAccount()
        vm.saveAccount()
        gate.complete(Unit)
        advanceUntilIdle()

        coVerify(exactly = 1) { accountManager.addAccount(any(), any()) }
    }

    /** Saves once, as if a one-group playlist loaded, so the group step is showing. */
    private fun kotlinx.coroutines.test.TestScope.savedOnce(): SetupViewModel {
        every { accountManager.allGroupNames } returns MutableStateFlow(setOf("News"))
        every { accountManager.channels } answers {
            MutableStateFlow(saved.value.map { Channel(id = "c", name = "c", streamURL = "https://s", group = "News", accountId = it.id) })
        }
        coEvery { accountManager.addAccount(any(), any()) } coAnswers {
            saved.update { it + firstArg<Account>() }
            AccountManager.AddAccountResult(1, 1)
        }
        coEvery { accountManager.updateAccount(any()) } coAnswers {
            saved.update { list -> list.map { if (it.id == firstArg<Account>().id) firstArg() else it } }
        }
        val vm = viewModel()
        vm.goToAccountDetails()
        vm.saveAccount()
        advanceUntilIdle()
        assertEquals(SetupStep.GROUP_SELECTION, vm.currentStep.value)
        return vm
    }

    @Test
    fun `saving again after Back updates the account instead of adding another`() = runTest {
        val vm = savedOnce()
        val id = saved.value.single().id
        vm.goBack()
        vm.setName("Renamed")
        vm.setUrl("https://example.com/other.m3u")
        vm.saveAccount()
        advanceUntilIdle()

        assertEquals(listOf(id to "Renamed"), saved.value.map { it.id to it.name })
        assertEquals(SetupStep.GROUP_SELECTION, vm.currentStep.value)
        // A new playlist starts with every group on, as on the first save.
        coVerify(exactly = 1) { accountManager.setAllGroupsEnabled(true) }
    }

    @Test
    fun `saving an unchanged address again keeps the group choices`() = runTest {
        val vm = savedOnce()
        vm.goBack()
        vm.saveAccount()
        advanceUntilIdle()

        assertEquals(1, saved.value.size)
        coVerify(exactly = 0) { accountManager.setAllGroupsEnabled(any()) }
    }

    @Test
    fun `Add New Account on the welcome step adds another account`() = runTest {
        val vm = savedOnce()
        repeat(3) { vm.goBack() }
        vm.goToConnectionType()
        vm.saveAccount()
        advanceUntilIdle()

        assertEquals(2, saved.value.size)
    }

    @Test
    fun `changing only the guide address keeps the group choices`() = runTest {
        val vm = savedOnce()
        vm.goBack()
        vm.setEpgUrl("https://example.com/guide.xml")
        vm.saveAccount()
        advanceUntilIdle()

        assertEquals("https://example.com/guide.xml", (saved.value.single().type as AccountType.M3U).epgUrl)
        coVerify(exactly = 0) { accountManager.setAllGroupsEnabled(any()) }
    }

    /** beads_adagio-8c9: not first-run setup, the user has accounts. */
    @Test
    fun `setup is left at once when the stored accounts can't be read`() = runTest {
        coEvery { accountManager.storedAccountsUnreadable() } returns true
        val vm = viewModel()
        advanceUntilIdle()
        assertTrue(vm.setupComplete.value)
    }

    /** beads_adagio-8c9: there must always be a way on. */
    @Test
    fun `setup ends even when that can't be stored`() = runTest {
        val persistence = mockk<PersistenceService>(relaxed = true) {
            coEvery { updateSettings(any()) } throws java.io.IOException("disk full")
        }
        val vm = SetupViewModel(persistence, accountManager)
        vm.skip()
        advanceUntilIdle()
        assertTrue(vm.setupComplete.value)
    }
}
