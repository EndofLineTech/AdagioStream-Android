package com.adagiostream.android.service.persistence

import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.model.LovedTrack
import com.adagiostream.android.testutil.FakeAndroidKeyStore
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

/** beads_adagio-8c9: what is stored is never replaced by a list that was not read from it. */
@RunWith(RobolectricTestRunner::class)
class SafeStorageTest {
    @get:Rule
    val keyStore = FakeAndroidKeyStore()

    private val context = RuntimeEnvironment.getApplication()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }
    private val service = PersistenceService(context, json, isUpgradeInstall = { false })
    private val accountsFile = File(context.filesDir, "accounts_v2.enc")

    private val m3u = Account("a", "A", AccountType.M3U("https://example.com/a.m3u"))
    private val all = listOf(
        m3u,
        Account("b", "B", AccountType.XtreamCodes("https://x.example", "user", "s3cret", stripStreamIDs = true), isEnabled = false),
        Account("c", "C", AccountType.Subsonic("https://s.example", "user", "s3cret")),
        Account("d", "D", AccountType.Audiobookshelf("https://abs.example", null, "acc", "ref")),
    )
    private val fromNewerVersion =
        """{"id":"n","name":"New","type":{"type":"jellyfin","host":"https://j.example","apiKey":"s3cret"},"isEnabled":true}"""

    /** Writes the file as the released version does: 12-byte IV, then AES-GCM over the JSON list. */
    private fun writeAccountsFile(text: String) {
        val key = FakeAndroidKeyStore.key ?: FakeAndroidKeyStore.newKey().also { FakeAndroidKeyStore.key = it }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
        accountsFile.writeBytes(cipher.iv + cipher.doFinal(text.toByteArray()))
    }

    private fun readAccountsFile(): String {
        val data = accountsFile.readBytes()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, FakeAndroidKeyStore.key, GCMParameterSpec(128, data, 0, 12))
        return String(cipher.doFinal(data, 12, data.size - 12))
    }

    private suspend fun storageError(block: suspend () -> Unit): AccountStorageException? =
        try { block(); null } catch (e: AccountStorageException) { e }

    /** Loading and saving are both refused, and the stored bytes stay. */
    private suspend fun assertUnreadableAndKept(what: String) {
        val stored = accountsFile.readBytes()
        for (error in listOf(storageError { service.loadAccounts() }, storageError { service.saveAccounts(listOf(m3u)) })) {
            assertTrue(what, error is AccountsUnreadableException)
            // Coroutines may wrap a copy around it; a decoder's error, which can quote a login, must not be there.
            assertTrue(generateSequence<Throwable>(error) { it.cause }.all { it is AccountStorageException })
        }
        assertArrayEquals(what, stored, accountsFile.readBytes())
    }

    @Test
    fun `accounts saved by the released version load unchanged`() = runTest {
        writeAccountsFile(json.encodeToString(all))
        assertEquals(all, service.loadAccounts())
    }

    @Test
    fun `accounts round trip, and none stored is not an error`() = runTest {
        assertEquals(emptyList<Account>(), service.loadAccounts())
        service.saveAccounts(all)
        assertEquals(all, service.loadAccounts())
        // The released version can still read the file.
        assertEquals(all, json.decodeFromString<List<Account>>(readAccountsFile()))
    }

    @Test
    fun `accounts that can't be read are an error and are never saved over`() = runTest {
        writeAccountsFile("""[{"id":"a","name":"A","type":{"type":"m3u","url":"https://u:s3cr""")
        assertUnreadableAndKept("broken JSON")
        writeAccountsFile("{}")
        assertUnreadableAndKept("not a list")
        writeAccountsFile(json.encodeToString(all))
        val complete = accountsFile.readBytes()
        accountsFile.writeBytes(complete.copyOf(complete.size / 2))
        assertUnreadableAndKept("half-written")
        accountsFile.writeBytes(ByteArray(0))
        assertUnreadableAndKept("empty")
        accountsFile.writeBytes(complete)
        FakeAndroidKeyStore.key = FakeAndroidKeyStore.newKey()
        assertUnreadableAndKept("another key")
    }

    @Test
    fun `a key that is missing for a moment is not replaced`() = runTest {
        service.saveAccounts(all)
        val key = FakeAndroidKeyStore.key
        FakeAndroidKeyStore.key = null
        assertUnreadableAndKept("no key")
        assertNull(FakeAndroidKeyStore.key)

        FakeAndroidKeyStore.key = key
        FakeAndroidKeyStore.unavailable = true
        assertUnreadableAndKept("keystore not answering")

        FakeAndroidKeyStore.unavailable = false
        assertEquals(all, service.loadAccounts())
    }

    @Test
    fun `an account of an unknown type hides only itself and survives saves`() = runTest {
        writeAccountsFile("[$fromNewerVersion,${json.encodeToString(m3u)}]")
        assertEquals(listOf(m3u), service.loadAccounts())

        service.saveAccounts(listOf(m3u.copy(name = "Renamed")))
        service.saveAccounts(emptyList())

        assertEquals(json.parseToJsonElement("[$fromNewerVersion]"), json.parseToJsonElement(readAccountsFile()))
        // None left that this version knows: not the same as no accounts.
        assertEquals(AccountsUnreadableException.NOT_UNDERSTOOD, storageError { service.loadAccounts() }?.message)
    }

    @Test
    fun `a save that fails halfway is reported and keeps the stored accounts`() = runTest {
        service.saveAccounts(all)
        blockWritesOf("accounts_v2.enc")
        val error = storageError { service.saveAccounts(listOf(m3u)) }
        assertNotNull(error)
        assertFalse(error is AccountsUnreadableException)
        assertEquals(all, service.loadAccounts())
    }

    @Test
    fun `delete all data is the way out when the accounts can't be read`() = runTest {
        service.saveAccounts(all)
        val deadKey = FakeAndroidKeyStore.key
        accountsFile.writeBytes(ByteArray(40))
        File(context.filesDir, "favorites.json").writeText("[\"a")
        service.loadFavoriteIds()
        service.saveFavoriteIds(listOf("b"))
        assertEquals(1, keptCopies().size)

        service.deleteAllData()

        assertEquals(emptyList<File>(), keptCopies())
        assertEquals(emptyList<Account>(), service.loadAccounts())
        service.saveAccounts(listOf(m3u))
        assertEquals(listOf(m3u), service.loadAccounts())
        assertTrue(deadKey !== FakeAndroidKeyStore.key)
    }

    @Test
    fun `a failed save keeps the old file`() = runTest {
        service.saveFavoriteIds(listOf("old"))
        blockWritesOf("favorites.json")
        assertTrue(runCatching { service.saveFavoriteIds(listOf("new")) }.isFailure)
        assertEquals(listOf("old"), service.loadFavoriteIds())
    }

    @Test
    fun `an unreadable file is kept as a copy when it is replaced`() = runTest {
        val broken = "[{\"broken"
        listOf("favorites.json", "loved_tracks.json", "custom_playlists.json", "settings.json")
            .forEach { File(context.filesDir, it).writeText(broken) }
        service.loadFavoriteIds()
        service.loadLovedTracks()
        service.loadCustomPlaylistsResult()
        service.loadSettingsResult()

        repeat(2) {
            service.saveFavoriteIds(listOf("b"))
            service.saveLovedTracks(listOf(LovedTrack(artist = "A", title = "T", channelName = "C")))
            service.saveCustomPlaylists(listOf(CustomPlaylist(name = "P")))
            service.saveSettings(AppSettings())
        }

        assertEquals(listOf(broken, broken, broken, broken), keptCopies().map { it.readText() })
        assertEquals(listOf("b"), service.loadFavoriteIds())
        assertEquals("P", service.loadCustomPlaylists().single().name)
    }

    private fun keptCopies() = context.noBackupFilesDir.listFiles().orEmpty().filter { it.name.endsWith(".unreadable") }

    /** A folder where the temporary file goes makes every write fail, like a full disk. */
    private fun blockWritesOf(name: String) = assertTrue(File(context.noBackupFilesDir, "$name.tmp").mkdirs())
}
