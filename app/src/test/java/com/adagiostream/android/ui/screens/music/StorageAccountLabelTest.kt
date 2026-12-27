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
    fun `a name that is a piece of the host shows the default, as iOS (beads_adagio-ss6w)`() {
        val accounts = listOf(abs("x", "Example"), abs("b", "BOOKS"), abs("t", " ple "))
        for (id in listOf("x", "b", "t")) assertEquals("Audiobookshelf", storageAccountLabel(id, accounts))
    }

    @Test
    fun `an ordinary name not in the host still shows, short host pieces too`() {
        val accounts = listOf(abs("h", "Home"), abs("f", "Family"), abs("s", "tv"))
        assertEquals("Home", storageAccountLabel("h", accounts))
        assertEquals("Family", storageAccountLabel("f", accounts))
        assertEquals("tv", storageAccountLabel("s", accounts))
    }

    @Test
    fun `audiobook row subtitle puts the account first, so truncation keeps it`() {
        assertEquals("Home · Author", storageSubtitle("Author", "Home"))
        assertEquals("Home", storageSubtitle("", "Home"))
        assertEquals("Author", storageSubtitle("Author", null))
    }
}
