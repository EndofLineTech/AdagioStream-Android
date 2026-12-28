package com.adagiostream.android.ui.screens.groups

import com.adagiostream.android.model.nameOrder
import com.adagiostream.android.util.moveWithin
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
    /** Only custom playlist channels, which hiding never hides: no Hide (parity-t68.49). */
    val isCustomOnly: Boolean = false,
)

@HiltViewModel
class GroupManagementViewModel @Inject constructor(
    private val accountManager: AccountManager,
) : ViewModel() {

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    /** Why groups can't be hidden, while the stored accounts can't be read. */
    val accountsError: StateFlow<String?> = accountManager.unreadableAccountsError

    /** null = every group on (Enable All greys out, as on iOS); empty = every one off (Disable All does). */
    val enabledGroupNames: StateFlow<Set<String>?> = accountManager.enabledGroupNames

    val groupItems: StateFlow<List<GroupItem>> = combine(
        combine(accountManager.allGroupNames, accountManager.customGroupChannelCounts, ::Pair),
        accountManager.groupChannelCounts,
        accountManager.favoriteGroupNames,
        accountManager.enabledGroupNames,
        _searchQuery,
    ) { (providerGroups, customCounts), channelCounts, favoriteNames, enabledNames, query ->
        val allGroups = providerGroups + customCounts.keys
        fun item(name: String) = (name !in providerGroups).let { customOnly ->
            GroupItem(
                name = name,
                isEnabled = customOnly || enabledNames?.contains(name) ?: true,
                isFavorite = name in favoriteNames,
                channelCount = if (customOnly) customCounts.getValue(name) else channelCounts[name] ?: 0,
                isCustomOnly = customOnly,
            )
        }
        fun matches(name: String) = query.isBlank() || name.contains(query, ignoreCase = true)
        // iOS: favourites in their saved order (new ones last), then the rest alphabetically.
        favoriteNames.filter { it in allGroups && matches(it) }.map(::item) +
            allGroups.filter { it !in favoriteNames && matches(it) }.sortedWith(nameOrder()).map(::item)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun toggleEnabled(groupName: String) {
        if (groupItems.value.any { it.name == groupName && it.isCustomOnly }) return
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
            accountManager.updateFavoriteGroupOrder(moveWithin(full, visible, fromIndex, toIndex))
        }
    }
}

/** Favourite-section index of a lazy-list item [key] ("fav_<name>"), or -1 for anything else. */
internal fun favoriteIndexOfKey(favorites: List<GroupItem>, key: Any?): Int =
    favorites.indexOfFirst { "fav_${it.name}" == key }
