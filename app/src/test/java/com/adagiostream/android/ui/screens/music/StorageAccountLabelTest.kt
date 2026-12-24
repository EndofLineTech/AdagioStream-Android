package com.adagiostream.android.ui.screens.music

import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Storage screen: which account each download belongs to (beads_adagio-0q85, parity-t38). */
class StorageAccountLabelTest {

    private fun abs(id: String, name: String, user: String? = "alice") =
        Account(id, name, AccountType.Audiobookshelf(host = "https://books.example.tv", username = user))

    private val home = abs("a1", "Home")
    private val work = abs("a2", "Work", user = "bob")

    private fun storageAccountLabel(accountId: String, accounts: List<Account>?) =
        storageAccountLabel(accountId, storageAccountLabels(accounts))

    @Test
    fun `labels a download with its account's display name`() {
        assertEquals("Home", storageAccountLabel("a1", listOf(home, work)))
        assertEquals("Work", storageAccountLabel("a2", listOf(home, work)))
    }

    @Test
    fun `two copies of one book from two accounts are told apart`() {
        assertNotEquals(storageAccountLabel("a1", listOf(home, work)), storageAccountLabel("a2", listOf(home, work)))
    }

    @Test
    fun `a known list without the account says Removed account`() {
        assertEquals("Removed account", storageAccountLabel("gone", listOf(home)))
        assertEquals("Removed account", storageAccountLabel("gone", emptyList()))
    }

    @Test
    fun `an unread or unreadable account list gives no label`() {
        assertNull(storageAccountLabel("a1", null))
        assertNull(storageAccountLabel("gone", null))
    }

    @Test
    fun `an ownerless download shows nothing extra`() {
        assertNull(storageAccountLabel("", listOf(home)))
        assertNull(storageAccountLabel("  ", listOf(home)))
    }

    @Test
    fun `never shows a login or host, cleaned as the export cleans it`() {
        val accounts = listOf(
            abs("u", "alice"),
            abs("h", "books.example.tv"),
            abs("e", "alice@books"),
        )
        for (id in listOf("u", "h", "e")) assertEquals("Audiobookshelf", storageAccountLabel(id, accounts))
    }

    @Test
    fun `audiobook row subtitle puts the account first, so truncation keeps it`() {
        assertEquals("Home · Author", storageSubtitle("Author", "Home"))
        assertEquals("Home", storageSubtitle("", "Home"))
        assertEquals("Author", storageSubtitle("Author", null))
    }
}
