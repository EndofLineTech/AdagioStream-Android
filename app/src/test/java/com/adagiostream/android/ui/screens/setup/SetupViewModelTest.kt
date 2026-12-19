package com.adagiostream.android.ui.screens.setup

import com.adagiostream.android.service.account.AccountManager
import com.adagiostream.android.service.account.AccountValidationException
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.testutil.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
