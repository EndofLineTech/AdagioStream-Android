package com.adagiostream.android.service.persistence

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.adagiostream.android.util.DebugLogger
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.util.UrlSanitizer
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.model.LovedTrack
import com.adagiostream.android.model.SortMode
import com.adagiostream.android.service.download.downloadRoots
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

sealed interface SettingsLoadResult {
    val settings: AppSettings?

    data class Loaded(override val settings: AppSettings) : SettingsLoadResult
    data class MigrationUninitialized(override val settings: AppSettings) : SettingsLoadResult
    data class FreshInstall(override val settings: AppSettings) : SettingsLoadResult
    data class ExistingInstallWithoutSettings(override val settings: AppSettings) : SettingsLoadResult
    data class Failure(val cause: Throwable) : SettingsLoadResult {
        override val settings: AppSettings? = null
    }

    fun settingsOrThrow(): AppSettings = settings ?: throw SettingsLoadException(
        (this as Failure).cause,
    )
}

class SettingsLoadException(cause: Throwable) : IllegalStateException("Settings could not be loaded", cause)

/** [message] is fixed text for the user. No cause: a decoder's message can quote the stored logins. */
open class AccountStorageException(message: String) : Exception(message)

/**
 * Why stored [what] (a plural, such as "playlists") can't be read, for the user; iOS's StoredDataProblem, word for
 * word. [forGood]: read, but this version doesn't understand it. Else it can't be read now: it may be again after a
 * restart, and Android can't tell when it never will (parity-e7i).
 */
fun unreadableMessage(what: String, forGood: Boolean): String = if (forGood) {
    "Your $what can't be read by this version of the app. Update the app, or $DELETE_ALL"
} else {
    "Your $what can't be read right now. Restart your phone and try again. If this keeps happening, $DELETE_ALL"
}

private const val DELETE_ALL = "start over with Settings → Advanced → Delete All My Data."

/** [message] is [unreadableMessage]. No cause, as for [AccountStorageException]. */
class StoredDataUnreadableException(what: String, forGood: Boolean) : Exception(unreadableMessage(what, forGood))

/**
 * A stored favourite "old:N": entry N of the old favourites file, kept aside, that is not tied to one account's
 * channel yet (beads_adagio-bxtw). Hidden, and matched again at later loads.
 */
const val OLD_FAVORITE = "old:"

/** N of an [OLD_FAVORITE] entry, else null. */
fun oldFavoriteIndex(id: String): Int? = if (id.startsWith(OLD_FAVORITE)) id.removePrefix(OLD_FAVORITE).toIntOrNull() else null

/**
 * What the kept copy holds of an old favourite `name|stream address` [key] (beads_adagio-cahj): no login, only a NUL,
 * a SHA-256 of [key] to match it by, a space and one of its address ([oldFavoriteAddressHash], ubwe), a line break and
 * what an export shows of it ([exportedFavorite]). Versions before ubwe don't match one with the address hash.
 * ponytail: a fast hash, guessable offline from a weak password; the file is out of backups and transfers.
 */
fun keptOldFavorite(key: String): String =
    "\u0000${sha256(key)}${oldFavoriteAddressHash(key)?.let { " $it" }.orEmpty()}\n${exportedFavorite(key)}"

/** What an old favourite is matched by: the hash of a `name|stream address`, or the one a [keptOldFavorite] holds. */
fun oldFavoriteHash(entry: String): String =
    if (entry.startsWith('\u0000')) entry.substring(1).substringBefore('\n').substringBefore(' ') else sha256(entry)

/**
 * The hash of an old favourite's stream address alone, to find a channel renamed since (ubwe); null when it has none,
 * or is a [keptOldFavorite] kept before ubwe.
 */
fun oldFavoriteAddressHash(entry: String): String? = if (entry.startsWith('\u0000')) {
    entry.substringBefore('\n').substringAfter(' ', "").ifEmpty { null }
} else {
    favoriteAddressStart.find(entry)?.let { sha256(entry.substring(it.range.first + 1)) }
}

/**
 * What an export shows of an old favourite `name|stream address` (as before beads_adagio-bxtw), or of a
 * [keptOldFavorite]: only what [UrlSanitizer.address] keeps of the address, as for the playlist entries, as a stream
 * address often holds a login. The address starts at the first `|` before `scheme://`, as a name can hold a `|` too,
 * and a `:` (`UK|BBC: One`).
 */
fun exportedFavorite(entry: String): String {
    if (entry.startsWith('\u0000')) return entry.substringAfter('\n')
    val split = favoriteAddressStart.find(entry)?.range?.first ?: return UrlSanitizer.redact(entry)
    return UrlSanitizer.redact(entry.substring(0, split)) + "|" + UrlSanitizer.address(entry.substring(split + 1))
}

/** The channel name of an old favourite `name|stream address`, or of a [keptOldFavorite]: never its address (63ba). */
fun exportedFavoriteName(entry: String): String {
    val shown = if (entry.startsWith('\u0000')) entry.substringAfter('\n') else entry
    return UrlSanitizer.redact(favoriteAddressStart.find(shown)?.let { shown.substring(0, it.range.first) } ?: shown)
}

private val favoriteAddressStart = Regex("""\|(?=[a-zA-Z][a-zA-Z0-9+.-]*://)""")

internal fun sha256(text: String): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

/**
 * The channel ID of a stored favourite. An account's channel is stored with what finds it again in the same account
 * added anew, after lines: AccountManager.favoriteEntry. Channel IDs hold no line break.
 */
fun favoriteId(entry: String): String = entry.substringBefore('\n')

/** What Export My Data takes from storage. */
data class StoredForExport(
    val lovedTracks: List<LovedTrack>,
    val playlists: List<CustomPlaylist>,
    val settings: AppSettings,
    /**
     * As stored, also those of accounts that are off: [favoriteId]s with what finds them again, or
     * `name|stream address` (before beads_adagio-bxtw, and for each [OLD_FAVORITE] entry).
     */
    val favorites: List<String> = emptyList(),
)

/** iOS's DataExportService message: an export without the accounts this version can't read would look complete. */
class UnknownAccountsException : AccountStorageException(
    "Some of your saved accounts can't be read by this version of the app, so nothing was exported. " +
        "Update the app and try again.",
)

/** Accounts are stored but can't be read, so they must not be saved over. */
class AccountsUnreadableException(message: String = NOT_NOW) : AccountStorageException(message) {
    companion object {
        /**
         * Also for a lost key: Android can't tell that from a keystore that fails for a while. The way out is the
         * Accounts screen's PersistenceService.startOverWithAccountsOnly (parity-t68.67).
         */
        const val NOT_NOW = "Your saved accounts can't be read right now. Restart your phone and try again. " +
            "If this keeps happening, start over with accounts only."
        val NOT_UNDERSTOOD = unreadableMessage("saved accounts", forGood = true)
    }
}

class PersistenceService(
    private val context: Context,
    private val json: Json,
    private val isUpgradeInstall: () -> Boolean = {
        runCatching {
            val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            packageInfo.lastUpdateTime > packageInfo.firstInstallTime
        }.getOrDefault(false)
    },
    /** Where the synced writes run; always with [mutex] held, so they land in call order. */
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutex = Mutex()

    private val files = SafeFiles { context.noBackupFilesDir }

    private inline fun <T> tracked(file: File, crossinline read: () -> T): T = files.tracked(file) { read() }

    /** Synchronized with [loadSettingsResultSync], which can't wait for [mutex]. */
    @Synchronized
    private fun writeSafely(file: File, content: ByteArray) = files.write(file, content)

    /** Not cancellable, and neither is [onWritten]: what is in memory must not differ from what was written. */
    private suspend fun write(file: File, content: String, onWritten: () -> Unit = {}) =
        withContext(NonCancellable + ioDispatcher) {
            writeSafely(file, content.toByteArray())
            onWritten()
        }

    companion object {
        private const val KEYSTORE_ALIAS = "adagio_master_key"
        private const val GCM_TAG_LENGTH = 128
        private const val GCM_IV_LENGTH = 12
    }

    // ponytail: lazy, not eager — AndroidKeyStore is only needed by the
    // encrypted-accounts path (encrypt/decrypt below). Eager init made this
    // whole class impossible to construct under Robolectric (no AndroidKeyStore
    // provider) even for callers that never touch accounts, e.g. last-played
    // persistence (baw.10). Note this relocates any keystore failure from
    // DI-construction time to first encrypted-accounts use — a scoping
    // improvement, not identical failure timing.
    private val keyStore: KeyStore by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }

    private fun existingKey(): SecretKey? =
        (keyStore.getEntry(KEYSTORE_ALIAS, null) as KeyStore.SecretKeyEntry?)?.secretKey

    /** Replaces any key under the alias, so only while no accounts are stored with it. */
    private fun createKey(): SecretKey {
        check(!encryptedAccountsFile.exists())
        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            "AndroidKeyStore",
        )
        keyGenerator.init(
            KeyGenParameterSpec.Builder(
                KEYSTORE_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return keyGenerator.generateKey()
    }

    private val encryptedAccountsFile: File
        get() = File(context.filesDir, "accounts_v2.enc")

    // Legacy files for cleanup
    private val legacyEncryptedFile: File
        get() = File(context.filesDir, "accounts_encrypted.json")
    private val legacyAccountsFile: File
        get() = File(context.filesDir, "accounts.json")
    private val legacyProvidersFile: File
        get() = File(context.filesDir, "providers.json")

    /** Before beads_adagio-bxtw: `name|stream address`, which can hold a login. */
    private val favoritesFile: File
        get() = File(context.filesDir, "favorites.json")
    /** Channel IDs ("<account id>:<id sent>", or a playlist entry's ID; see [favoriteId]) and [OLD_FAVORITE] entries. */
    private val favoriteChannelsFile: File
        get() = File(context.filesDir, "favorite_channels.json")
    /**
     * The old favourites [OLD_FAVORITE] entries stand for, by their place: [keptOldFavorite]s, and "" for one no entry
     * needs. Not backed up. Copies kept by builds before beads_adagio-cahj hold the old file as it was.
     */
    private val oldFavoritesCopy: File
        get() = File(context.noBackupFilesDir, "favorites_before_ids.json")

    private val settingsFile: File
        get() = File(context.filesDir, "settings.json")

    private fun encrypt(plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, existingKey() ?: createKey())
        val iv = cipher.iv // GCM generates a random IV
        val ciphertext = cipher.doFinal(plaintext)
        // Format: [IV (12 bytes)] [ciphertext + GCM tag]
        return iv + ciphertext
    }

    private fun decrypt(data: ByteArray): ByteArray {
        val iv = data.copyOfRange(0, GCM_IV_LENGTH)
        val ciphertext = data.copyOfRange(GCM_IV_LENGTH, data.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, checkNotNull(existingKey()), GCMParameterSpec(GCM_TAG_LENGTH, iv))
        return cipher.doFinal(ciphertext)
    }

    /**
     * The stored list, undecoded. Throws [AccountsUnreadableException] when there is one that can't be read. A file
     * shorter than an IV and a tag, such as an empty one left by an older version, holds nothing to recover with
     * any key: it is set aside and reads as none (parity-t68.67). Call with [mutex] held.
     */
    private fun readStoredAccounts(): List<JsonElement> {
        if (!encryptedAccountsFile.exists()) return emptyList()
        if (encryptedAccountsFile.length() < GCM_IV_LENGTH + GCM_TAG_LENGTH / 8) {
            try {
                setAccountsAside()
            } catch (_: Exception) {
                throw AccountsUnreadableException()
            }
            return emptyList()
        }
        val text = try {
            String(decrypt(encryptedAccountsFile.readBytes()), Charsets.UTF_8)
        } catch (_: Exception) {
            throw AccountsUnreadableException()
        }
        return try {
            json.parseToJsonElement(text).jsonArray
        } catch (_: IllegalArgumentException) {
            throw AccountsUnreadableException(AccountsUnreadableException.NOT_UNDERSTOOD)
        }
    }

    /**
     * What the log cleaner hides by value. Not the music and audiobook user names: they aren't secret, and hiding
     * every `admin` would garble the log; the patterns still hide them inside a login.
     */
    private fun loginSecrets(account: Account): List<String> = when (val type = account.type) {
        is AccountType.M3U -> listOfNotNull(type.url, type.epgUrl).flatMap(::urlSecrets)
        is AccountType.XtreamCodes -> urlSecrets(type.host) + type.username + type.password
        is AccountType.Subsonic -> urlSecrets(type.host) + type.password
        is AccountType.Audiobookshelf -> urlSecrets(type.host) + listOfNotNull(type.accessToken, type.refreshToken)
    }

    /** The login in an address: its user info and the values of its login parameters. */
    private fun urlSecrets(url: String): List<String> {
        val parsed = url.toHttpUrlOrNull() ?: return rawUserInfo(url)
        return listOf(parsed.username, parsed.password) + parsed.queryParameterNames.flatMap { name ->
            parsed.queryParameterValues(name).filterNotNull().filter { UrlSanitizer.isLoginParamValue(name, it) }
        }
    }

    /**
     * OkHttp reads no address with a raw `/ # ?` in its password: then all from `://` to the last `@`, split at its
     * first `:`. ponytail: an address it refuses for another reason, with an `@` in its query, gives a wrong secret
     * that is only hidden too often.
     */
    private fun rawUserInfo(url: String): List<String> {
        val info = url.substringAfter("://", "").substringBeforeLast('@', "")
        return if (info.isEmpty()) emptyList() else listOf(info.substringBefore(':'), info.substringAfter(':', ""))
    }

    private fun secretsOf(accounts: List<Account>): Set<String> = accounts.flatMap(::loginSecrets).toSet()

    /** What the log cleaner hides by value now. Guarded by [mutex]. */
    private var heldSecrets: Set<String> = emptySet()

    /**
     * Has the log cleaner hide [secrets] from now on. Secrets it drops are first cleaned out of the log files, as
     * older lines can hold them (i950). Never in the way of loading or saving.
     */
    private fun rememberSecrets(secrets: Set<String>) {
        val dropped = heldSecrets - secrets
        heldSecrets = secrets
        try {
            if (dropped.isNotEmpty()) DebugLogger.cleanFiles(UrlSanitizer.logCleaner(dropped))
            UrlSanitizer.rememberSecrets(secrets)
        } catch (_: Exception) {
            DebugLogger.log("Log cleaner: the saved secrets could not be taken")
        }
    }

    /**
     * The stored accounts' secrets for the log cleaner, at start before anything logs (i950). Never throws. Left to
     * a load or save under way, which sets them.
     */
    fun rememberStoredSecrets() {
        if (!mutex.tryLock()) return
        try {
            if (heldSecrets.isEmpty()) rememberSecrets(secretsOf(readStoredAccounts().mapNotNull(::decodeAccount)))
        } catch (_: Exception) {
        } finally {
            mutex.unlock()
        }
    }

    /** Null for an account this version can't decode, such as a type added by a newer one. */
    private fun decodeAccount(stored: JsonElement): Account? = try {
        json.decodeFromJsonElement<Account>(stored)
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun secureDelete(file: File) {
        try {
            val length = file.length()
            file.outputStream().use { out ->
                val zeros = ByteArray(minOf(length, 8192L).toInt())
                var remaining = length
                while (remaining > 0) {
                    val chunk = minOf(remaining, zeros.size.toLong()).toInt()
                    out.write(zeros, 0, chunk)
                    remaining -= chunk
                }
                out.fd.sync()
            }
        } catch (_: Exception) {
            // Best-effort; proceed to delete regardless
        }
        file.delete()
    }

    private fun cleanupLegacyFiles() {
        if (legacyEncryptedFile.exists()) secureDelete(legacyEncryptedFile)
        if (legacyAccountsFile.exists()) secureDelete(legacyAccountsFile)
        if (legacyProvidersFile.exists()) secureDelete(legacyProvidersFile)
    }

    /** Throws [AccountsUnreadableException] when accounts are stored but none can be read. */
    suspend fun loadAccounts(): List<Account> = mutex.withLock {
        // Clean up any old-format files (prerelease — no migration)
        cleanupLegacyFiles()
        val stored = readStoredAccounts()
        val accounts = stored.mapNotNull(::decodeAccount)
        if (accounts.isEmpty() && stored.isNotEmpty()) {
            throw AccountsUnreadableException(AccountsUnreadableException.NOT_UNDERSTOOD)
        }
        rememberSecrets(secretsOf(accounts))
        accounts
    }

    /**
     * Moves the accounts file to a copy that nothing reads, in [Context.getNoBackupFilesDir] as SafeFiles keeps
     * them, which Delete All My Data clears. Throws and leaves it in its place when it can't. Call with [mutex] held.
     */
    private fun setAccountsAside() {
        val copy = generateSequence(System.currentTimeMillis()) { it + 1 }
            .map { File(context.noBackupFilesDir, "${encryptedAccountsFile.name}.$it${SafeFiles.UNREADABLE}") }
            .first { !it.exists() }
        Files.move(encryptedAccountsFile.toPath(), copy.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    }

    /**
     * parity-t68.67, only after the user confirms: accounts that can't be read are set aside as a copy nothing reads,
     * and the app starts with none. Nothing else changes. Accounts that can be read by now stay. Throws
     * [AccountStorageException], with nothing changed, when the file can't be set aside.
     */
    suspend fun startOverWithAccountsOnly(): Unit = mutex.withLock {
        withContext(NonCancellable + ioDispatcher) {
            if (runCatching { readStoredAccounts() }.isSuccess) return@withContext
            try {
                setAccountsAside()
            } catch (_: Exception) {
                throw AccountStorageException("Your saved accounts could not be set aside, so nothing was changed. Try again.")
            }
            // A key that no longer works would keep new accounts from being saved. One that does stays, with the copy.
            if (runCatching { decrypt(encrypt(ByteArray(0))) }.isFailure) runCatching { keyStore.deleteEntry(KEYSTORE_ALIAS) }
        }
    }

    /** For a background worker, which changes no account: one that can't be read is one it can't use now. */
    suspend fun loadAccountsOrEmpty(): List<Account> = try {
        loadAccounts()
    } catch (_: AccountsUnreadableException) {
        emptyList()
    }

    /**
     * Stores [accounts], or throws [AccountStorageException] and leaves the stored ones as they were. Stored
     * accounts that this version can't decode are kept, at the end of the list.
     */
    suspend fun saveAccounts(accounts: List<Account>): Unit = mutex.withLock {
        // Old and new until written: a failed save may log the new ones, and the old ones stay in use.
        rememberSecrets(heldSecrets + secretsOf(accounts))
        withContext(NonCancellable + ioDispatcher) {
            val undecodable = readStoredAccounts().filter { decodeAccount(it) == null }
            try {
                val all = JsonArray(accounts.map { json.encodeToJsonElement(it) } + undecodable)
                writeSafely(encryptedAccountsFile, encrypt(json.encodeToString(all).toByteArray()))
            } catch (_: Exception) {
                throw AccountStorageException(
                    "Your accounts could not be saved on this device, so nothing was changed. Try again.",
                )
            }
            // Here, as a save cancelled meanwhile is still written.
            rememberSecrets(secretsOf(accounts))
        }
    }

    /**
     * The list stored in [file]. Content that is broken for good reads as empty; the next save keeps a copy of it.
     * Throws when the file can't be read for the moment: then it must not be saved over.
     */
    private inline fun <reified T> readList(file: File): List<T> {
        if (!file.exists()) return emptyList()
        val raw = tracked(file) { file.readText() }
        return try {
            tracked(file) { json.decodeFromString<List<T>>(raw) }
        } catch (_: IllegalArgumentException) {
            emptyList()
        }
    }

    /** Like [readList], but a [file] broken for good is an error too: [StoredDataUnreadableException] about [what]. */
    private inline fun <reified T> readForExport(file: File, what: String): T? {
        if (!file.exists()) return null
        val raw = try {
            tracked(file) { file.readText() }
        } catch (_: Exception) {
            throw StoredDataUnreadableException(what, forGood = false)
        }
        return try {
            tracked(file) { json.decodeFromString<T>(raw) }
        } catch (_: IllegalArgumentException) {
            throw StoredDataUnreadableException(what, forGood = true)
        }
    }

    /**
     * Everything stored that Export My Data takes from here, or [StoredDataUnreadableException] naming what can't be
     * read: an export without it would look complete (as on iOS). [UnknownAccountsException] while an account is
     * stored that this version can't decode; [AccountsUnreadableException] when the accounts can't be read.
     */
    suspend fun loadForExport(): StoredForExport = mutex.withLock { withContext(ioDispatcher) { exportSync() } }

    /** Call with [mutex] held, off Main (deuc.7). */
    private fun exportSync(): StoredForExport {
        if (readStoredAccounts().any { decodeAccount(it) == null }) throw UnknownAccountsException()
        // Both files after a downgrade and upgrade (B4).
        val ids = readForExport<List<String>>(favoriteChannelsFile, "favorites").orEmpty()
        val old = if (ids.any { oldFavoriteIndex(it) != null }) readForExport<List<String>>(oldFavoritesCopy, "favorites") else null
        val favorites = ids.map { id -> oldFavoriteIndex(id)?.let { old?.getOrNull(it) } ?: id } +
            readForExport<List<String>>(favoritesFile, "favorites").orEmpty()
        val lovedTracks = readForExport<List<LovedTrack>>(lovedTracksFile, "loved songs").orEmpty()
        val playlists = readForExport<List<CustomPlaylist>>(customPlaylistsFile, "playlists").orEmpty()
        // One read, so a second one can't quietly give the defaults instead (deuc.4).
        val existed = settingsFile.exists()
        val settings = when (val result = loadSettingsResultSync()) {
            is SettingsLoadResult.Failure -> throw StoredDataUnreadableException("settings", forGood = false)
            // A file that is there and gives the stand-in was read, but is broken.
            is SettingsLoadResult.ExistingInstallWithoutSettings ->
                if (existed) throw StoredDataUnreadableException("settings", forGood = true) else result.settings
            else -> result.settingsOrThrow()
        }
        return StoredForExport(lovedTracks, playlists, settings, favorites)
    }

    /**
     * Also when [favoriteChannelsFile] is there: the old app saved favourites after a downgrade, which are converted
     * and added to it (B4).
     */
    private fun favoritesNeedConversionNow() = favoritesFile.exists()

    /** Whether the favourites are still stored by `name|stream address`, until [convertFavorites]. */
    suspend fun favoritesNeedConversion(): Boolean = mutex.withLock { favoritesNeedConversionNow() }

    /**
     * The stored favourites, in the old form while [favoritesNeedConversion]. Throws when the stored ones can't be
     * read for the moment; see [readList].
     */
    suspend fun loadFavoriteIds(): List<String> = mutex.withLock {
        if (favoritesNeedConversionNow()) return@withLock readList(favoritesFile)
        val ids = readList<String>(favoriteChannelsFile)
        // A broken file reads as empty: then the copy is only hashed (B5).
        val readWell = ids.isNotEmpty() || !favoriteChannelsFile.exists() ||
            runCatching { json.decodeFromString<List<String>>(favoriteChannelsFile.readText()) }.isSuccess
        runCatching { keepOldFavoritesFor(ids, prune = readWell) }
        ids
    }

    /** The old favourites the [OLD_FAVORITE] entries stand for; see [readList]. */
    suspend fun loadOldFavorites(): List<String> = mutex.withLock { readList(oldFavoritesCopy) }

    /**
     * The `name|stream address` favourites not matched yet, or their [keptOldFavorite]: the old file until
     * [convertFavorites], and those of the [OLD_FAVORITE] entries. A playlist entry they name keeps its name until
     * then (ey3n). Throws as [readList].
     */
    suspend fun pendingOldFavorites(): List<String> = mutex.withLock {
        val kept = if (!oldFavoritesCopy.exists()) emptyList() else {
            val old = readList<String>(oldFavoritesCopy)
            readList<String>(favoriteChannelsFile).mapNotNull { id -> oldFavoriteIndex(id)?.let(old::getOrNull)?.ifEmpty { null } }
        }
        (if (favoritesNeedConversionNow()) readList<String>(favoritesFile) else emptyList()) + kept
    }

    /** In the form they were loaded in. */
    suspend fun saveFavoriteIds(ids: List<String>) = mutex.withLock {
        if (favoritesNeedConversionNow()) return@withLock write(favoritesFile, json.encodeToString(ids))
        write(favoriteChannelsFile, json.encodeToString(ids))
        runCatching { keepOldFavoritesFor(ids, prune = true) }
    }

    /**
     * Stores the favourites by channel ID instead of `name|stream address` (beads_adagio-bxtw), and answers them as
     * stored: [ids], whose [OLD_FAVORITE] entries stand for entries of the old file, after those stored by channel ID
     * already (B4), once each. First the copy, out of backups, with only those old entries not matched yet, hashed
     * ([keptOldFavorite]); then the favourites; then the old file goes. Throws, with the old file still in use, when
     * the copy or the favourites can't be written, or when a file can't be read or the old one decoded: then it stays
     * as before, to be replaced by a save that keeps a copy of it (SafeFiles).
     */
    suspend fun convertFavorites(ids: List<String>): List<String> = mutex.withLock {
        check(favoritesNeedConversionNow())
        val old = tracked(favoritesFile) { json.decodeFromString<List<String>>(favoritesFile.readText()) }
        val stored = readList<String>(favoriteChannelsFile)
        val copy = readList<String>(oldFavoritesCopy)
        // After the entries the stored favourites can name, also those of a broken copy, which SafeFiles keeps aside.
        val offset = maxOf(copy.size, (stored.mapNotNull(::oldFavoriteIndex).maxOrNull() ?: -1) + 1)
        val all = copy + List(offset - copy.size) { "" } + old
        val merged = (stored + ids.map { id -> oldFavoriteIndex(id)?.let { "$OLD_FAVORITE${it + offset}" } ?: id })
            .distinctBy { id -> oldFavoriteIndex(id)?.let { "\u0000" + all[it].ifEmpty { id }.let(::oldFavoriteHash) } ?: favoriteId(id) }
        writeOldFavorites(keptFor(merged, all, prune = !favoritesKeptAside()))
        write(favoriteChannelsFile, json.encodeToString(merged))
        runCatching { files.delete(favoritesFile) }
        merged
    }

    /** [all] old favourites hashed, and with [prune], "" for each that [ids] don't need. */
    private fun keptFor(ids: List<String>, all: List<String>, prune: Boolean): List<String> {
        val needed = ids.mapNotNullTo(HashSet(), ::oldFavoriteIndex)
        return all.mapIndexed { i, entry ->
            when {
                entry.isEmpty() || (prune && i !in needed) -> ""
                entry.startsWith('\u0000') -> entry
                else -> keptOldFavorite(entry)
            }
        }.dropLastWhile { it.isEmpty() }
    }

    private suspend fun writeOldFavorites(kept: List<String>) {
        if (kept.isEmpty()) files.delete(oldFavoritesCopy) else write(oldFavoritesCopy, json.encodeToString(kept))
    }

    /**
     * The copy hashed, and with [prune] only what [ids] need (B3). A copy that can't be decoded stays as it is. No
     * login stays with the favourites once converted: tried again at each load and save when it fails.
     */
    private suspend fun keepOldFavoritesFor(ids: List<String>, prune: Boolean) {
        if (!oldFavoritesCopy.exists()) return
        val copy = json.decodeFromString<List<String>>(tracked(oldFavoritesCopy) { oldFavoritesCopy.readText() })
        val kept = keptFor(ids, copy, prune && !favoritesKeptAside())
        if (kept != copy) writeOldFavorites(kept)
    }

    /** A broken favourites file was set aside (SafeFiles): its [OLD_FAVORITE] entries may still need the copy (B5). */
    private fun favoritesKeptAside() = context.noBackupFilesDir.listFiles().orEmpty()
        .any { it.name.startsWith("${favoriteChannelsFile.name}.") && it.name.endsWith(SafeFiles.UNREADABLE) }

    /**
     * Live settings — seeded from disk on first access, updated on every
     * [saveSettings] (baw.12). Lets managers/ViewModels react to settings
     * changed elsewhere (e.g. the offline-mode toggle in Settings) without
     * re-reading the file.
     */
    private val _settings by lazy {
        MutableStateFlow(
            loadSettingsSync(),
        )
    }
    val settings: StateFlow<AppSettings> get() = _settings

    @Synchronized
    fun loadSettingsResultSync(): SettingsLoadResult {
        return try {
            if (settingsFile.exists()) {
                val raw = tracked(settingsFile) { settingsFile.readText() }
                val decoded = try {
                    tracked(settingsFile) { json.decodeFromString<AppSettings>(raw) }
                        .let { it.copy(bufferDurationSeconds = it.bufferDurationSeconds.coerceIn(AppSettings.BUFFER_SECONDS)) }
                } catch (_: IllegalArgumentException) {
                    // Read, but broken for good: go on with defaults. The next save keeps a copy of the file.
                    return SettingsLoadResult.ExistingInstallWithoutSettings(standIn())
                }
                val keys = json.parseToJsonElement(raw).jsonObject
                // parity-74c: settings are saved with every field, so a missing sort was A-Z, the default then.
                val kept = decoded.copy(
                    sortMode = if ("sortMode" in keys) decoded.sortMode else SortMode.ALPHABETICAL,
                    groupSortMode = if ("groupSortMode" in keys) decoded.groupSortMode else SortMode.ALPHABETICAL,
                )
                if ("sxmChannelGroups" in keys) {
                    SettingsLoadResult.Loaded(kept)
                } else {
                    // Existing settings predate explicit group selection.
                    SettingsLoadResult.MigrationUninitialized(kept.copy(sxmChannelGroups = null))
                }
            } else {
                val existingInstall = isUpgradeInstall() || listOf(
                    encryptedAccountsFile,
                    favoritesFile,
                    favoriteChannelsFile,
                    lovedTracksFile,
                    lastPlayedFile,
                    customPlaylistsFile,
                ).any { it.exists() }
                val initial = if (existingInstall) {
                    // It sorted A-Z before; only a new install starts in provider order (parity-74c).
                    AppSettings(sxmChannelGroups = null, sortMode = SortMode.ALPHABETICAL, groupSortMode = SortMode.ALPHABETICAL)
                } else {
                    AppSettings(sxmChannelGroups = emptySet())
                }
                // Persist install classification before account/setup writes can
                // make a fresh install look like an upgrade on the next launch.
                writeSafely(settingsFile, json.encodeToString(initial).toByteArray())
                if (existingInstall) {
                    SettingsLoadResult.ExistingInstallWithoutSettings(initial)
                } else {
                    SettingsLoadResult.FreshInstall(initial)
                }
            }
        } catch (error: Exception) {
            SettingsLoadResult.Failure(error)
        }
    }

    /**
     * For settings that exist but can't be used. Setup was done, or at least begun: never start with it again.
     * An existing install, so it keeps the A-Z it had (parity-74c).
     */
    private fun standIn() = AppSettings(
        sxmChannelGroups = null,
        setupCompleted = settingsFile.exists(),
        sortMode = SortMode.ALPHABETICAL,
        groupSortMode = SortMode.ALPHABETICAL,
    )

    fun loadSettingsSync(): AppSettings = loadSettingsResultSync().settings ?: standIn()

    suspend fun loadSettings(): AppSettings = mutex.withLock {
        loadSettingsSync()
    }

    suspend fun loadSettingsResult(): SettingsLoadResult = mutex.withLock {
        loadSettingsResultSync()
    }

    suspend fun saveSettings(settings: AppSettings) = mutex.withLock {
        write(settingsFile, json.encodeToString(settings)) { _settings.value = settings }
    }

    suspend fun updateSettings(transform: (AppSettings) -> AppSettings): AppSettings = mutex.withLock {
        val updated = transform(loadSettingsResultSync().settingsOrThrow())
        write(settingsFile, json.encodeToString(updated)) { _settings.value = updated }
        updated
    }

    /**
     * beads_adagio-fgnl: the startup stream and car resume station by their new channel [ids]. Written only when the
     * settings were read as they are stored and something changed; answers whether so.
     */
    suspend fun renameChannelIdsInSettings(ids: Map<String, String>): Boolean = mutex.withLock {
        val stored = (loadSettingsResultSync() as? SettingsLoadResult.Loaded)?.settings ?: return@withLock false
        val renamed = stored.copy(
            startupStreamID = stored.startupStreamID?.let { ids[it] ?: it },
            carResumeStation = stored.carResumeStation?.let { it.copy(id = ids[it.id] ?: it.id) },
        )
        if (renamed == stored) return@withLock false
        write(settingsFile, json.encodeToString(renamed)) { _settings.value = renamed }
        true
    }

    /** beads_adagio-fgnl: the last played channel by its new ID in [ids]; answers whether it was written. */
    suspend fun renameLastPlayedChannel(ids: Map<String, String>): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val text = lastPlayedFile.takeIf { it.exists() }?.readText()?.ifBlank { null } ?: return@withLock false
            val entry = runCatching { json.decodeFromString<LastPlayed>(text) }.getOrElse { LastPlayed.Channel(text) }
            val renamed = ids[(entry as? LastPlayed.Channel)?.channelId] ?: return@withLock false
            writeSafely(lastPlayedFile, json.encodeToString<LastPlayed>(LastPlayed.Channel(renamed)).toByteArray())
            true
        }
    }

    suspend fun clearAllFavorites(): Unit = mutex.withLock {
        Files.deleteIfExists(favoritesFile.toPath())
        Files.deleteIfExists(favoriteChannelsFile.toPath())
        Files.deleteIfExists(oldFavoritesCopy.toPath())
    }

    private val deviceIdFile: File
        get() = File(context.filesDir, "device_id.txt")

    /**
     * Stable per-install device id (beads_adagio-59p.1.5) — required by
     * Audiobookshelf's `POST /api/items/{id}/play` deviceInfo. Generated once
     * (random UUID) and persisted for the life of the install; not a hardware
     * identifier. Synchronous, mirroring [loadSettingsSync].
     */
    fun deviceId(): String {
        val existing = try {
            if (deviceIdFile.exists()) deviceIdFile.readText().trim().ifEmpty { null } else null
        } catch (_: Exception) {
            null
        }
        if (existing != null) return existing
        val generated = java.util.UUID.randomUUID().toString()
        try {
            deviceIdFile.writeText(generated)
        } catch (_: Exception) {
            // Best-effort: an unpersisted id just rotates next launch.
        }
        return generated
    }

    private val lovedTracksFile: File
        get() = File(context.filesDir, "loved_tracks.json")

    /** Throws when the stored ones can't be read for the moment; see [readList]. */
    suspend fun loadLovedTracks(): List<LovedTrack> = mutex.withLock { readList(lovedTracksFile) }

    suspend fun saveLovedTracks(tracks: List<LovedTrack>) = mutex.withLock {
        write(lovedTracksFile, json.encodeToString(tracks))
    }

    private val lastPlayedFile: File
        get() = File(context.filesDir, "last_played.txt")

    // Position sidecar (baw.14): the full LastPlayed.LibraryTrack (whole queue)
    // is written ONCE per queue by saveLastPlayed; pause/periodic ticks only
    // rewrite this tiny "index positionMs" file, so the hot playback path never
    // re-serializes the Track list. Cleared by any full saveLastPlayed().
    private val lastPlayedPositionFile: File
        get() = File(context.filesDir, "last_played_pos.txt")

    /** What plays could not be saved, so a position would end up on the item before it. */
    private var isLastPlayedOutdated = false

    suspend fun saveLastPlayed(lastPlayed: LastPlayed) = saveWhilePlaying {
        isLastPlayedOutdated = true
        writeSafely(lastPlayedFile, json.encodeToString(lastPlayed).toByteArray())
        lastPlayedPositionFile.delete() // full save supersedes any stale sidecar
        isLastPlayedOutdated = false
    }

    /** Runs unasked all through playback, so a full disk must not end that. */
    private suspend fun saveWhilePlaying(write: () -> Unit) = withContext(Dispatchers.IO) {
        mutex.withLock {
            try {
                write()
            } catch (e: IOException) {
                DebugLogger.log("Saving what plays failed: ${e::class.simpleName}", DebugLogger.Category.PLAYER)
            }
        }
    }

    /** Cheap position-only update against the queue already saved by [saveLastPlayed] (baw.14). */
    suspend fun saveLastPlayedPosition(index: Int, positionMs: Long) = saveWhilePlaying {
        if (!isLastPlayedOutdated) lastPlayedPositionFile.writeText("$index $positionMs")
    }

    /**
     * Loads the last-played entry (baw.10). Pre-baw.10 files store a bare
     * channel-id string (no JSON) — if decoding as [LastPlayed] fails, the raw
     * text is treated as a legacy channel id rather than discarded (a garbage
     * id simply resolves to nothing downstream in ResumptionPolicy). A library
     * entry is overlaid with the position sidecar when present (baw.14).
     */
    suspend fun loadLastPlayed(): LastPlayed? = withContext(Dispatchers.IO) {
        mutex.withLock {
            try {
                if (!lastPlayedFile.exists()) return@withLock null
                val text = lastPlayedFile.readText()
                if (text.isBlank()) return@withLock null
                val entry = try {
                    json.decodeFromString<LastPlayed>(text)
                } catch (_: Exception) {
                    LastPlayed.Channel(text) // legacy plain-text format (or corrupt JSON)
                }
                if (entry is LastPlayed.LibraryTrack && lastPlayedPositionFile.exists()) {
                    runCatching {
                        val (index, positionMs) = lastPlayedPositionFile.readText().split(" ")
                        entry.copy(index = index.toInt(), positionMs = positionMs.toLong())
                    }.getOrDefault(entry) // corrupt sidecar → keep full-save values
                } else {
                    entry
                }
            } catch (_: Exception) {
                null
            }
        }
    }

    private val customPlaylistsFile: File
        get() = File(context.filesDir, "custom_playlists.json")

    private fun readCustomPlaylists(): List<CustomPlaylist> =
        if (customPlaylistsFile.exists()) {
            tracked(customPlaylistsFile) { json.decodeFromString<List<CustomPlaylist>>(customPlaylistsFile.readText()) }
        } else {
            emptyList()
        }

    /**
     * Preserves load failure so complete-inventory migration cannot consume partial local data. An
     * IllegalArgumentException means broken for good; after any other failure, don't save over the stored ones.
     */
    suspend fun loadCustomPlaylistsResult(): Result<List<CustomPlaylist>> = mutex.withLock {
        runCatching { readCustomPlaylists() }
    }

    suspend fun saveCustomPlaylists(playlists: List<CustomPlaylist>) = mutex.withLock {
        write(customPlaylistsFile, json.encodeToString(playlists))
    }

    /** Deletes what it can, and throws when something is left. */
    suspend fun deleteAllData() = mutex.withLock {
        val files = listOf(
            encryptedAccountsFile,
            legacyEncryptedFile,
            legacyAccountsFile,
            legacyProvidersFile,
            favoritesFile,
            favoriteChannelsFile,
            oldFavoritesCopy,
            settingsFile,
            lovedTracksFile,
            lastPlayedFile,
            lastPlayedPositionFile,
            customPlaylistsFile,
            deviceIdFile,
        )
        files.forEach { file ->
            if (file.exists()) {
                if (file == encryptedAccountsFile || file == legacyEncryptedFile || file == legacyAccountsFile) {
                    secureDelete(file)
                } else {
                    file.delete()
                }
            }
        }

        // Clear image cache
        val cacheDir = context.cacheDir
        cacheDir.listFiles()?.forEach { it.deleteRecursively() }

        // Clear SharedPreferences
        val prefsDir = File(context.applicationInfo.dataDir, "shared_prefs")
        prefsDir.listFiles()?.forEach { it.delete() }

        // Clear temp files
        context.filesDir.listFiles()?.forEach { file ->
            if (file.name.endsWith(SafeFiles.TEMPORARY)) file.delete()
        }
        // Not the whole folder: WorkManager keeps its database there.
        val copies = context.noBackupFilesDir.listFiles().orEmpty()
            .filter { it.name.endsWith(SafeFiles.TEMPORARY) || it.name.endsWith(SafeFiles.UNREADABLE) }
        copies.forEach { it.delete() }
        // Downloads (beads_adagio-awjr): also partial files and those no row names. Book transfers are stopped before;
        // a music transfer still unwinding deletes what it writes after this once it finds its row gone (TrackDownloader).
        val downloads = downloadRoots(context).onEach { it.deleteRecursively() }
        val left = (files + copies + downloads).any { it.exists() }

        // A key that no longer works would keep new accounts from being saved.
        runCatching { keyStore.deleteEntry(KEYSTORE_ALIAS) }

        // A user-requested reset is a fresh start even when PackageManager still
        // reports that this package was upgraded in the past.
        val resetSettings = AppSettings(sxmChannelGroups = emptySet())
        write(settingsFile, json.encodeToString(resetSettings)) { _settings.value = resetSettings }
        if (left) throw IOException("Not everything could be deleted")
    }
}
