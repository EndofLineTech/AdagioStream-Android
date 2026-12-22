package com.adagiostream.android.ui.screens.groups

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.adagiostream.android.service.account.AccountManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class GroupItem(
    val name: String,
    val isEnabled: Boolean,
    val isFavorite: Boolean,
    val channelCount: Int,
)

@HiltViewModel
class GroupManagementViewModel @Inject constructor(
    private val accountManager: AccountManager,
) : ViewModel() {

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    /** Why groups can't be hidden, while the stored accounts can't be read. */
    val accountsError: StateFlow<String?> = accountManager.unreadableAccountsError

    val groupItems: StateFlow<List<GroupItem>> = combine(
        accountManager.allGroupNames,
        accountManager.groupChannelCounts,
        accountManager.favoriteGroupNames,
        accountManager.enabledGroupNames,
        _searchQuery,
    ) { allGroups, channelCounts, favoriteNames, enabledNames, query ->
        fun item(name: String) = GroupItem(
            name = name,
            isEnabled = enabledNames?.contains(name) ?: true,
            isFavorite = name in favoriteNames,
            channelCount = channelCounts[name] ?: 0,
        )
        fun matches(name: String) = query.isBlank() || name.contains(query, ignoreCase = true)
        // iOS: favourites in their saved order (new ones last), then the rest alphabetically.
        favoriteNames.filter { it in allGroups && matches(it) }.map(::item) +
            allGroups.filter { it !in favoriteNames && matches(it) }.sortedWith(String.CASE_INSENSITIVE_ORDER).map(::item)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun toggleEnabled(groupName: String) {
        viewModelScope.launch {
            accountManager.toggleGroupEnabled(groupName)
        }
    }

    fun toggleFavorite(groupName: String) {
        viewModelScope.launch {
            accountManager.toggleGroupFavorite(groupName)
        }
    }

    fun setAllEnabled(enabled: Boolean) {
        viewModelScope.launch {
            accountManager.setAllGroupsEnabled(enabled)
        }
    }

    /**
     * [fromIndex]/[toIndex] are positions within the favourites section. Off while searching: the
     * list is filtered then, and saving it would drop the hidden favourites from the saved order.
     */
    fun onReorder(fromIndex: Int, toIndex: Int) {
        if (_searchQuery.value.isNotBlank()) return
        val visible = groupItems.value.filter { it.isFavorite }.map { it.name }
        val full = accountManager.favoriteGroupNames.value
        if (fromIndex !in visible.indices || toIndex !in visible.indices || fromIndex == toIndex) return
        viewModelScope.launch {
            accountManager.updateFavoriteGroupOrder(reorderFavorites(full, visible, fromIndex, toIndex))
        }
    }
}

/**
 * Moves one favourite within [visible] (the favourites shown, in saved order) and writes the result
 * back into [full], so saved favourites that are not currently shown keep their place.
 */
internal fun reorderFavorites(full: List<String>, visible: List<String>, from: Int, to: Int): List<String> {
    // [visible] can lag behind [full]: a name no longer saved must not push a real favourite out.
    val moved = visible.toMutableList().also { it.add(to, it.removeAt(from)) }.filter { it in full }
    val shown = moved.toSet()
    val it = moved.iterator()
    return full.map { name -> if (name in shown) it.next() else name }
}

/** Favourite-section index of a lazy-list item [key] ("fav_<name>"), or -1 for anything else. */
internal fun favoriteIndexOfKey(favorites: List<GroupItem>, key: Any?): Int =
    favorites.indexOfFirst { "fav_${it.name}" == key }
