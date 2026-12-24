package com.adagiostream.android.service.persistence

import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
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

    @org.junit.After
    fun forgetSecrets() = com.adagiostream.android.util.UrlSanitizer.rememberSecrets(emptyList())

    @Test
    fun `the log cleaner hides the secrets of the accounts saved and loaded (w002, x2vo)`() = runTest {
        val accounts = listOf(
            Account("m", "M", AccountType.M3U("http://zedd:Pw0rd!@tv.example/get.php?username=m3uUser&password=m3u+Pass&type=m3u_plus", epgUrl = "http://tv.example/xmltv.php?token=epgTok9")),
            Account("x", "X", AccountType.XtreamCodes("http://xt.example", "xtUser7", "xtPass 7")),
            Account("s", "S", AccountType.Subsonic("https://s.example", "subUser", "subPass9")),
            Account("a", "A", AccountType.Audiobookshelf("https://abs.example", "absUser", "accTok1", "refTok1")),
        )
        val secrets = listOf("zedd", "Pw0rd!", "m3uUser", "m3u Pass", "epgTok9", "xtUser7", "xtPass 7", "subPass9", "accTok1", "refTok1")
        val text = { secrets.joinToString(" | ") { "/$it/" } }
        val sanitize = { s: String -> com.adagiostream.android.util.UrlSanitizer.redactLog(s) }

        service.saveAccounts(accounts)
        secrets.forEach { assertFalse(it, sanitize(text()).contains(it)) }
        assertEquals("m3u_plus subUser absUser", sanitize("m3u_plus subUser absUser")) // not secrets

        com.adagiostream.android.util.UrlSanitizer.rememberSecrets(emptyList())
        service.loadAccounts()
        secrets.forEach { assertFalse(it, sanitize(text()).contains(it)) }
    }

    @Test
    fun `a failed save keeps the stored accounts' secrets hidden, and logins in a host are hidden too (PR 112)`() = runTest {
        val accounts = listOf(
            Account("x", "X", AccountType.XtreamCodes("http://hostUsr1:hostPw1@xt.example", "xtUser7", "xtPass77")),
            Account("s", "S", AccountType.Subsonic("https://subHost2:subHostPw2@s.example", "u", "subPass9")),
            Account("a", "A", AccountType.Audiobookshelf("https://absHost3:absHostPw3@abs.example", null, "accTok1", null)),
            Account("m", "M", AccountType.M3U("http://tv.example/get.php?apikey=apiKey55&mac=00ab11cd")),
        )
        val sanitize = { t: String -> com.adagiostream.android.util.UrlSanitizer.redactLog(t) }
        val secrets = listOf("hostUsr1", "hostPw1", "subHost2", "subHostPw2", "absHost3", "absHostPw3", "xtUser7", "xtPass77", "apiKey55", "00ab11cd")
        service.saveAccounts(accounts)
        secrets.forEach { assertFalse(it, sanitize("/$it/").contains(it)) }

        blockWritesOf("accounts_v2.enc")
        val tried = Account("t", "T", AccountType.XtreamCodes("http://t.example", "triedUsr", "triedPw1"))
        assertNotNull(storageError { service.saveAccounts(listOf(m3u, tried)) })
        (secrets + "triedUsr" + "triedPw1").forEach { assertFalse(it, sanitize("/$it/").contains(it)) }
    }

    private val sanitizer = com.adagiostream.android.util.UrlSanitizer
    private val logFile get() = File(context.filesDir, "adagiostream-debug.log")

    @Test
    fun `a save that drops an account's secrets cleans them out of the log first (i950)`() = runTest {
        com.adagiostream.android.util.DebugLogger.init(context)
        val kept = Account("k", "K", AccountType.XtreamCodes("http://k.example", "keptUsr1", "keptPw11"))
        val gone = Account("g", "G", AccountType.XtreamCodes("http://g.example", "goneUsr1", "gonePw11"))
        service.saveAccounts(listOf(kept, gone))
        logFile.writeText("[t] test goneUsr1 gonePw11 keptPw11\n")

        service.saveAccounts(listOf(kept.copy(type = AccountType.XtreamCodes("http://k.example", "keptUsr1", "newPw111"))))

        assertEquals("[t] test **** **** ****\n", com.adagiostream.android.util.DebugLogger.shareableLogFile()!!.readText())
        assertEquals("goneUsr1 keptPw11 **** ****", sanitizer.redactLog("goneUsr1 keptPw11 keptUsr1 newPw111"))
        logFile.delete()
    }

    @Test
    fun `a save cancelled while it writes still hides the new secrets and drops the old (i950)`() = runTest {
        val io = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)
        val service = PersistenceService(context, json, isUpgradeInstall = { false }, ioDispatcher = io)
        service.saveAccounts(listOf(Account("o", "O", AccountType.Subsonic("https://s.example", "u", "oldPw111"))))
        val saving = launch(UnconfinedTestDispatcher(testScheduler)) {
            service.saveAccounts(listOf(Account("n", "N", AccountType.Subsonic("https://s.example", "u", "newPw111"))))
        }
        saving.cancel() // the write is waiting for its thread
        saving.join()
        assertEquals("oldPw111 ****", sanitizer.redactLog("oldPw111 newPw111"))
    }

    @Test
    fun `a login with a raw slash, hash or question mark in a host is remembered (i950)`() = runTest {
        service.saveAccounts(listOf(Account("x", "X", AccountType.XtreamCodes("http://hostUsr9:pa/ss#9?@xt.example", "u", "xtPass77"))))
        assertEquals("a **** ****", sanitizer.redactLog("a hostUsr9 pa/ss#9?"))
    }

    @Test
    fun `a parameter that only ends in a login name keeps a short value out of the secrets (i950)`() = runTest {
        service.saveAccounts(listOf(Account("m", "M", AccountType.M3U("http://tv.example/get.php?bypass=true&sortkey=name&apikey=apiKey55&x_sid=sid9"))))
        assertEquals("true name **** ****", sanitizer.redactLog("true name apiKey55 sid9"))
    }

    @Test
    fun `the stored accounts' secrets are known before the first load (i950)`() {
        writeAccountsFile(json.encodeToString(listOf(Account("x", "X", AccountType.XtreamCodes("http://x.example", "earlyUsr", "earlyPw1")))))
        service.rememberStoredSecrets()
        assertEquals("**** ****", sanitizer.redactLog("earlyUsr earlyPw1"))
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
        accountsFile.writeBytes(ByteArray(28)) // an IV and a tag: could be readable with the right key
        assertUnreadableAndKept("28 bytes")
        accountsFile.writeBytes(complete)
        FakeAndroidKeyStore.key = FakeAndroidKeyStore.newKey()
        assertUnreadableAndKept("another key")
    }

    /** parity-t68.67: under an IV and a tag (28 bytes) nothing can be recovered, whatever the key. */
    @Test
    fun `an accounts file with nothing recoverable is no accounts, kept as a copy`() = runTest {
        for (size in listOf(0, 27)) {
            val left = ByteArray(size) { 7 }
            accountsFile.writeBytes(left)
            assertEquals("$size bytes", emptyList<Account>(), service.loadAccounts())
            assertArrayEquals("$size bytes", left, keptCopies().single().readBytes())
            service.saveAccounts(listOf(m3u))
            assertEquals(listOf(m3u), service.loadAccounts())
            assertEquals("the copy is only kept", 1, keptCopies().size)
            keptCopies().forEach { it.delete() }
            accountsFile.delete()
        }
    }

    private val song = LovedTrack(artist = "A", title = "T", channelName = "C")

    /** Name to content of every file the app keeps, but the accounts and kept copies. */
    private fun everythingElse(): Map<String, String> = listOf(context.filesDir, context.noBackupFilesDir)
        .flatMap { it.walkTopDown().filter(File::isFile) }
        .filter { it != accountsFile && !it.name.endsWith(".unreadable") }
        .associate { it.path to it.readText() }

    /** parity-t68.67: offered while the key may be lost for good, only after the user confirms. */
    @Test
    fun `start over with accounts only sets the accounts aside and keeps everything else`() = runTest {
        for ((what, loseKey) in listOf<Pair<String, () -> Unit>>(
            "key gone" to { FakeAndroidKeyStore.key = null },
            "another key" to { FakeAndroidKeyStore.key = FakeAndroidKeyStore.newKey() },
        )) {
            service.saveAccounts(all)
            service.saveFavoriteIds(listOf("a:1"))
            service.saveLovedTracks(listOf(song))
            service.saveCustomPlaylists(listOf(CustomPlaylist(name = "P")))
            service.saveSettings(AppSettings(debugLoggingEnabled = true, sxmChannelGroups = emptySet()))
            val download = File(context.filesDir, "downloads/book.mp3").apply { parentFile!!.mkdirs(); writeText("audio") }
            val accounts = accountsFile.readBytes()
            val before = everythingElse()
            loseKey()
            assertUnreadableAndKept(what)

            service.startOverWithAccountsOnly()

            assertEquals(what, emptyList<Account>(), service.loadAccounts())
            assertArrayEquals(what, accounts, keptCopies().single().readBytes())
            assertEquals(what, before, everythingElse())
            assertTrue(download.exists())
            service.saveAccounts(listOf(m3u))
            assertEquals(what, listOf(m3u), service.loadAccounts())
            keptCopies().forEach { it.delete() }
        }
    }

    @Test
    fun `start over with accounts only leaves accounts that can be read again`() = runTest {
        service.saveAccounts(all)
        service.startOverWithAccountsOnly()
        assertEquals(all, service.loadAccounts())
        assertEquals(emptyList<File>(), keptCopies())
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

        val temporary = File(context.noBackupFilesDir, "accounts_v2.enc.tmp").apply { writeText("left by a crash") }

        service.deleteAllData()

        assertFalse(temporary.exists())
        assertEquals(emptyList<File>(), keptCopies())
        assertEquals(emptyList<Account>(), service.loadAccounts())
        service.saveAccounts(listOf(m3u))
        assertEquals(listOf(m3u), service.loadAccounts())
        assertTrue(deadKey !== FakeAndroidKeyStore.key)
    }

    @Test
    fun `a failed save keeps the old file`() = runTest {
        service.saveFavoriteIds(listOf("old"))
        blockWritesOf("favorite_channels.json")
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
        assertEquals("P", service.loadCustomPlaylistsResult().getOrThrow().single().name)
    }

    private fun keptCopies() = context.noBackupFilesDir.listFiles().orEmpty().filter { it.name.endsWith(".unreadable") }

    /** A folder where the temporary file goes makes every write fail, like a full disk. */
    private fun blockWritesOf(name: String) = assertTrue(File(context.noBackupFilesDir, "$name.tmp").mkdirs())

    private val settingsFile = File(context.filesDir, "settings.json")

    @Test
    fun `broken settings are set aside and the app goes on with defaults, not with setup`() = runTest {
        settingsFile.writeText("{not valid settings")
        assertTrue(service.loadSettingsSync().setupCompleted)

        service.updateSettings { it.copy(debugLoggingEnabled = true) }

        assertEquals(listOf("{not valid settings"), keptCopies().map { it.readText() })
        assertTrue(service.loadSettings().debugLoggingEnabled)
        assertTrue(service.loadSettings().setupCompleted)
    }

    @Test
    fun `settings that can't be read for a moment are never replaced`() = runTest {
        service.saveSettings(AppSettings(setupCompleted = true, debugLoggingEnabled = true))
        val good = File(context.filesDir, "good")
        assertTrue(settingsFile.renameTo(good))
        assertTrue(settingsFile.mkdir()) // exists, but reading it fails
        assertTrue("not first-run setup", service.loadSettingsSync().setupCompleted)
        assertTrue(runCatching { service.updateSettings { it } }.isFailure)
        assertTrue(settingsFile.isDirectory)
        assertEquals(emptyList<File>(), keptCopies())

        assertTrue(settingsFile.delete() && good.renameTo(settingsFile))
        assertTrue(service.updateSettings { it.copy(sxmChannelGroups = emptySet()) }.debugLoggingEnabled)
    }

    @Test
    fun `last played is written safely too`() = runTest {
        service.saveLastPlayed(LastPlayed.Channel("old"))
        blockWritesOf("last_played.txt")
        service.saveLastPlayed(LastPlayed.Channel("new")) // must not end playback
        assertEquals(LastPlayed.Channel("old"), service.loadLastPlayed())
    }

    @Test
    fun `an unreadable file stays in place when replacing it fails after the copy was made`() = runTest {
        val file = File(context.filesDir, "favorites.json").apply { writeText("[\"broken") }
        service.loadFavoriteIds()
        assertTrue(context.filesDir.setWritable(false)) // the copy goes elsewhere; only the last step fails
        try {
            repeat(2) { assertTrue(runCatching { service.saveFavoriteIds(listOf("new")) }.isFailure) }
        } finally {
            context.filesDir.setWritable(true)
        }
        assertEquals("[\"broken", file.readText())
        assertEquals(emptyList<File>(), keptCopies())

        service.saveFavoriteIds(listOf("new"))
        assertEquals(listOf("[\"broken"), keptCopies().map { it.readText() })
        assertEquals(listOf("new"), service.loadFavoriteIds())
    }

    @Test
    fun `settings written as their screen closes are also the ones in memory`() = runTest {
        val io = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)
        val service = PersistenceService(context, json, isUpgradeInstall = { false }, ioDispatcher = io)
        service.settings.value
        val saving = launch(UnconfinedTestDispatcher(testScheduler)) {
            service.updateSettings { it.copy(debugLoggingEnabled = true) }
        }
        saving.cancel() // the write is waiting for its thread
        saving.join()
        assertTrue(service.loadSettingsSync().debugLoggingEnabled)
        assertTrue(service.settings.value.debugLoggingEnabled)
    }

    @Test
    fun `the first read of missing settings does not overwrite a save made meanwhile`() = runTest {
        settingsFile.delete() // the app class has created it
        var save: Thread? = null
        lateinit var service: PersistenceService
        // Asked after the read found no file and before it creates one.
        service = PersistenceService(context, json, isUpgradeInstall = {
            if (save == null) {
                save = thread { runBlocking { service.saveSettings(AppSettings(debugLoggingEnabled = true)) } }
                save!!.join(1_000) // either saved, or held back until this read is done
            }
            false
        })
        service.loadSettingsSync()
        save!!.join()
        assertTrue(service.loadSettingsSync().debugLoggingEnabled)
    }

    @Test
    fun `lists that can't be read for a moment are an error, not empty`() = runTest {
        service.saveFavoriteIds(listOf("old"))
        service.saveLovedTracks(listOf(LovedTrack(artist = "A", title = "T", channelName = "C")))
        service.saveCustomPlaylists(listOf(CustomPlaylist(name = "P")))
        val reads = mapOf<String, suspend () -> Any?>(
            "favorite_channels.json" to { service.loadFavoriteIds() },
            "loved_tracks.json" to { service.loadLovedTracks() },
            "custom_playlists.json" to { service.loadCustomPlaylistsResult().getOrThrow() },
        )
        for ((name, read) in reads) {
            val file = File(context.filesDir, name)
            val good = File(context.filesDir, "good")
            assertTrue(file.renameTo(good) && file.mkdir()) // exists, but reading it fails
            assertTrue(name, runCatching { read() }.exceptionOrNull() is java.io.IOException)
            assertTrue(file.delete() && good.renameTo(file))
            assertEquals(name, 1, (read() as List<*>).size)
        }
    }

    @Test
    fun `delete all data removes the rest when one file can't be deleted, and says so`() = runTest {
        service.saveAccounts(all)
        val stuck = File(context.filesDir, "favorites.json").apply { mkdir() }
        val inIt = File(stuck, "x").apply { writeText("x") }
        service.saveCustomPlaylists(listOf(CustomPlaylist(name = "P")))

        assertTrue(runCatching { service.deleteAllData() }.isFailure)
        assertFalse(accountsFile.exists())
        assertEquals(emptyList<CustomPlaylist>(), service.loadCustomPlaylistsResult().getOrThrow())

        assertTrue(inIt.delete())
        service.deleteAllData()
        assertFalse(stuck.exists())
    }

    // beads_adagio-awjr: downloads too, in both folders, also partial files no row names; and the device id.
    @Test
    fun `delete all data removes the downloads folders and the device id`() = runTest {
        service.deviceId()
        val external = context.getExternalFilesDir(android.os.Environment.DIRECTORY_MUSIC)!!
        val left = listOf(
            File(external, "downloads/track1.mp3"),
            File(context.filesDir, "downloads/abs_old_book1_9.m4b"),
        ).onEach { it.parentFile!!.mkdirs(); it.writeText("x") }

        service.deleteAllData()

        assertFalse(File(context.filesDir, "device_id.txt").exists())
        left.forEach { assertFalse(it.path, it.exists()) }
    }

    @Test
    fun `delete all data removes everything else when the new settings can't be written`() = runTest {
        service.saveAccounts(all)
        service.saveSettings(AppSettings(debugLoggingEnabled = true))
        blockWritesOf("settings.json")
        File(context.noBackupFilesDir, "settings.json.tmp/x").writeText("x")
        assertTrue(runCatching { service.deleteAllData() }.isFailure)
        assertFalse(accountsFile.exists())
        settingsFile.delete() // the app may have made one at its start
    }

    /** beads_adagio-g9c: an export without a part the user has would look complete, so there is none (as on iOS). */
    @Test
    fun `the export reads everything stored, or says which part can't be read`() = runTest {
        assertEquals(StoredForExport(emptyList(), emptyList(), service.loadSettings()), service.loadForExport())
        service.saveFavoriteIds(listOf("old"))
        val songs = listOf(LovedTrack(artist = "A", title = "T", channelName = "C"))
        service.saveLovedTracks(songs)
        val playlists = listOf(CustomPlaylist(name = "P"))
        service.saveCustomPlaylists(playlists)
        service.saveSettings(AppSettings(debugLoggingEnabled = true, sxmChannelGroups = emptySet()))
        assertEquals(StoredForExport(songs, playlists, service.loadSettings(), listOf("old")), service.loadForExport())
        assertTrue(service.loadForExport().settings.debugLoggingEnabled)

        val way = "start over with Settings → Advanced → Delete All My Data."
        for ((name, what) in listOf(
            "favorite_channels.json" to "favorites",
            "loved_tracks.json" to "loved songs",
            "custom_playlists.json" to "playlists",
            "settings.json" to "settings",
        )) {
            val file = File(context.filesDir, name)
            val good = File(context.filesDir, "good")
            assertTrue(file.renameTo(good) && file.mkdir()) // exists, but reading it fails
            assertEquals(
                "Your $what can't be read right now. Restart your phone and try again. If this keeps happening, $way",
                runCatching { service.loadForExport() }.exceptionOrNull()?.message,
            )
            assertTrue(file.delete())
            file.writeText("{broken")
            assertEquals(
                "Your $what can't be read by this version of the app. Update the app, or $way",
                runCatching { service.loadForExport() }.exceptionOrNull()?.message,
            )
            assertTrue(file.delete() && good.renameTo(file))
        }
        assertEquals(songs, service.loadForExport().lovedTracks)
    }

    /** deuc.6: the export's read of a broken file doesn't count as a good read, so the next save keeps a copy. */
    @Test
    fun `a broken file still gets its copy after a failed export read`() = runTest {
        File(context.filesDir, "custom_playlists.json").writeText("[{broken")
        assertTrue(runCatching { service.loadForExport() }.isFailure)
        service.saveCustomPlaylists(listOf(CustomPlaylist(name = "P")))

        settingsFile.writeText("{broken")
        assertTrue(runCatching { service.loadForExport() }.isFailure)
        service.saveSettings(AppSettings())

        assertEquals(setOf("[{broken", "{broken"), keptCopies().map { it.readText() }.toSet())
    }

    /** deuc.7: Export My Data is started on Main, so its reads go to the IO dispatcher, as the writes do. */
    @Test
    fun `the export reads off the calling thread`() = runTest {
        var readOn: String? = null
        val io = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "export-io") }
        val onIo = PersistenceService(
            context, json, isUpgradeInstall = { readOn = Thread.currentThread().name; false },
            ioDispatcher = io.asCoroutineDispatcher(),
        )
        settingsFile.delete() // the app may have made one at its start
        try {
            onIo.loadForExport() // no settings file yet: classifying the install is one of its reads
        } finally {
            io.shutdown()
        }
        assertEquals("export-io", readOn)
    }

    /** beads_adagio-lqf4: as on iOS, an export without the accounts this version can't read would look complete. */
    @Test
    fun `the export is refused while an account of an unknown type is stored`() = runTest {
        writeAccountsFile("[$fromNewerVersion,${json.encodeToString(m3u)}]")
        assertEquals(
            "Some of your saved accounts can't be read by this version of the app, so nothing was exported. " +
                "Update the app and try again.",
            runCatching { service.loadForExport() }.exceptionOrNull()?.message,
        )
        writeAccountsFile(json.encodeToString(listOf(m3u)))
        assertEquals(emptyList<String>(), service.loadForExport().favorites)
        // A disabled account is known, so not refused.
        writeAccountsFile(json.encodeToString(all))
        assertEquals(emptyList<String>(), service.loadForExport().favorites)
    }

    /** beads_adagio-lqf4: the stored favourites, also those of accounts that are off or failed to load. */
    @Test
    fun `the export takes the favourites from the stored file`() = runTest {
        service.saveFavoriteIds(listOf("Jazz FM|http://tv.example/1.ts", "Off Air|http://off.example/2.ts"))
        assertEquals(listOf("Jazz FM|http://tv.example/1.ts", "Off Air|http://off.example/2.ts"), service.loadForExport().favorites)
    }
}
