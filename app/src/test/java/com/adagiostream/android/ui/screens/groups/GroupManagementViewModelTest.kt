package com.adagiostream.android.ui.screens.groups

import com.adagiostream.android.util.moveWithin
import com.adagiostream.android.service.account.AccountManager
import com.adagiostream.android.testutil.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Favourite group order in Group Management (iOS: saved order, new favourites last, never lost). */
@OptIn(ExperimentalCoroutinesApi::class)
class GroupManagementViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val saved = slot<List<String>>()
    private lateinit var accountManager: AccountManager

    private fun viewModel(
        favorites: List<String>,
        all: Set<String> = setOf("Alpha", "Bravo", "Charlie", "Delta", "Echo"),
    ): GroupManagementViewModel {
        accountManager = mockk<AccountManager>(relaxed = true) {
            every { allGroupNames } returns MutableStateFlow(all)
            every { groupChannelCounts } returns MutableStateFlow(emptyMap())
            every { customGroupChannelCounts } returns MutableStateFlow(emptyMap())
            every { favoriteGroupNames } returns MutableStateFlow(favorites)
            every { enabledGroupNames } returns MutableStateFlow(null)
            coEvery { updateFavoriteGroupOrder(capture(saved)) } returns Unit
        }
        return GroupManagementViewModel(accountManager)
    }

    private fun kotlinx.coroutines.test.TestScope.items(vm: GroupManagementViewModel): List<GroupItem> {
        backgroundScope.launch { vm.groupItems.collect {} }
        advanceUntilIdle()
        return vm.groupItems.value
    }

    @Test
    fun `saved favourite order is shown, then the rest alphabetically`() = runTest {
        val vm = viewModel(favorites = listOf("Echo", "Bravo", "Delta"))
        assertEquals(listOf("Echo", "Bravo", "Delta", "Alpha", "Charlie"), items(vm).map { it.name })
    }

    @Test
    fun `moving one position moves the right item`() = runTest {
        val vm = viewModel(favorites = listOf("Echo", "Bravo", "Delta"))
        items(vm)
        vm.onReorder(0, 1) // Move Down on the first favourite
        advanceUntilIdle()
        assertEquals(listOf("Bravo", "Echo", "Delta"), saved.captured)
    }

    @Test
    fun `the last favourite can be moved up`() = runTest {
        val vm = viewModel(favorites = listOf("Echo", "Bravo", "Delta"))
        items(vm)
        vm.onReorder(2, 1)
        advanceUntilIdle()
        assertEquals(listOf("Echo", "Delta", "Bravo"), saved.captured)
    }

    @Test
    fun `a drag across the whole list matches the same move`() = runTest {
        val vm = viewModel(favorites = listOf("Echo", "Bravo", "Delta"))
        items(vm)
        vm.onReorder(2, 0)
        advanceUntilIdle()
        assertEquals(listOf("Delta", "Echo", "Bravo"), saved.captured)
    }

    @Test
    fun `favourite drag keys map to section indices regardless of the header`() {
        val favorites = listOf(
            GroupItem("Echo", true, true, 0), GroupItem("Bravo", true, true, 0),
        )
        assertEquals(1, favoriteIndexOfKey(favorites, "fav_Bravo"))
        assertEquals(-1, favoriteIndexOfKey(favorites, "favorites_footer"))
        assertEquals(-1, favoriteIndexOfKey(favorites, null))
    }

    @Test
    fun `reordering is off while searching and never changes the saved order`() = runTest {
        val vm = viewModel(favorites = listOf("Echo", "Bravo", "Delta"))
        items(vm)
        vm.updateSearchQuery("e") // matches Echo and Delta only
        advanceUntilIdle()
        vm.onReorder(0, 1)
        advanceUntilIdle()
        coVerify(exactly = 0) { accountManager.updateFavoriteGroupOrder(any()) }
    }

    @Test
    fun `a favourite missing from the visible groups is kept when others are reordered`() {
        val full = listOf("Echo", "Gone", "Bravo", "Delta")
        val visible = listOf("Echo", "Bravo", "Delta")
        assertEquals(
            listOf("Bravo", "Gone", "Echo", "Delta"),
            moveWithin(full, visible, 0, 1),
        )
    }

    @Test
    fun `reorder drops no favourite when the shown list has one that is no longer saved`() {
        val full = listOf("Bravo", "Echo", "Delta")
        val visible = listOf("Bravo", "Removed", "Echo", "Delta")
        assertEquals(listOf("Echo", "Bravo", "Delta"), moveWithin(full, visible, 2, 0))
    }

    /** beads_adagio-kid0: a failed toggle or delete on the Accounts screen is not this screen's. */
    @Test
    fun `only the accounts that can't be read are shown, not another screen's failed change`() {
        val accounts = mockk<AccountManager>(relaxed = true) {
            every { accountsError } returns MutableStateFlow("Could not save the change.")
            every { unreadableAccountsError } returns MutableStateFlow(null)
        }
        assertEquals(null, GroupManagementViewModel(accounts).accountsError.value)

        every { accounts.unreadableAccountsError } returns MutableStateFlow("Your saved accounts can't be read right now.")
        assertEquals("Your saved accounts can't be read right now.", GroupManagementViewModel(accounts).accountsError.value)
    }
}
