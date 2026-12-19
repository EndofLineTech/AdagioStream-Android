package com.adagiostream.android.ui.screens.setup

import androidx.lifecycle.viewModelScope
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

    private val accountManager = mockk<AccountManager>(relaxed = true) {
        every { accounts } returns MutableStateFlow(emptyList())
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
}
