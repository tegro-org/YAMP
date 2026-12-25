package org.tegro.yamp.data.account

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tegro.yamp.data.provider.jellyfin.JellyfinAccount
import org.tegro.yamp.data.security.SecureStorage
import org.tegro.yamp.domain.account.AccountId
import org.tegro.yamp.domain.account.AccountLock
import org.tegro.yamp.domain.model.UserAccount

/** docs/credential-storage.md §2-§4 and §8: the storage, the Keystore table and the one-time migration, failure paths first. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AccountVaultTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val anna = UserAccount(uid = "1", login = "anna", displayName = "Anna", token = "token-anna", lastActiveTimestamp = 1L)
    private val boris = UserAccount(uid = "2", login = "boris", displayName = "Boris", token = "token-boris", lastActiveTimestamp = 1L)
    private val alex = JellyfinAccount(
        serverUrl = "https://music.example.org", serverId = "srv", serverName = "Home", userId = "u1", userName = "alex",
        token = "token-alex", addedAt = 1L
    )
    private val keystore = FakeKeystore()
    private val disk = FakeDisk().also { keystore.disk = it::open }
    private var databaseAccounts = emptyList<String>()

    private fun prefs(name: String): SharedPreferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)

    /** A new instance over the same files is a new process. */
    private fun yandex(scope: TestScope = TestScope()) = AccountVault(
        context, AccountSchemas.yandex(context, keystore), keystore, disk::open, { databaseAccounts }, scope
    )

    private fun jellyfin(scope: TestScope = TestScope()) = AccountVault(
        context, AccountSchemas.jellyfin(context, keystore), keystore, disk::open, { databaseAccounts }, scope
    )

    private fun <T> AccountVault<T>.list() = section().value

    private fun yandexList(vararg accounts: UserAccount) = Json.encodeToString(ListSerializer(UserAccount.serializer()), accounts.toList())

    private fun jellyfinList(vararg accounts: JellyfinAccount) =
        Json.encodeToString(ListSerializer(JellyfinAccount.serializer()), accounts.toList())

    /** What 0.12.0 left where the Keystore works. */
    private fun oldSealed(vararg accounts: UserAccount = arrayOf(anna, boris)) {
        keystore.open("auth_secure", "old").edit().putString("accounts_list_json", yandexList(*accounts)).commit()
    }

    private fun raw(name: String): Map<String, *> = prefs(name).all.toMap()

    private val newFiles get() = listOf("accounts", "account_tokens", "account_tokens_plain")

    private fun assertNoTokenInClear() {
        assertFalse(raw("accounts").values.joinToString().contains("token-"))
        assertFalse(raw("account_tokens").values.any { (it as String).startsWith("token-") })
    }

    // --- Sources

    @Test
    fun theSealedListIsMigratedAndTheNamesAreInPlainTheTokensSealed() {
        oldSealed()

        val vault = yandex()

        assertEquals(listOf(anna, boris), vault.list())
        assertTrue(vault.locks.value.isEmpty())
        assertNoTokenInClear()
        assertTrue(raw("accounts").getValue("yandex").toString().contains("Anna"))
        assertEquals(setOf("yandex:1", "yandex:2"), raw("account_tokens").keys)
        assertTrue("nothing in plain where the Keystore works", raw("account_tokens_plain").isEmpty())
        assertEquals(listOf(anna, boris), yandex().list())
    }

    @Test
    fun theAndroidxListIsMigrated() {
        keystore.androidx = prefs("auth_prefs")
        prefs("auth_prefs").edit().putString("accounts_list_json", yandexList(anna)).commit()

        assertEquals(listOf(anna), yandex().list())
        assertEquals(setOf("yandex:1"), raw("account_tokens").keys)
    }

    @Test
    fun thePlainListIsMigratedIntoTheSealedStore() {
        prefs("auth_prefs_fallback").edit().putString("accounts_list_json", yandexList(anna)).commit()

        assertEquals(listOf(anna), yandex().list())
        assertEquals(setOf("yandex:1"), raw("account_tokens").keys)
        assertTrue(raw("account_tokens_plain").isEmpty())
    }

    @Test
    fun theSealedListWinsOverThePlainOne() {
        oldSealed(anna)
        prefs("auth_prefs_fallback").edit().putString("accounts_list_json", yandexList(boris)).commit()

        assertEquals(listOf(anna), yandex().list())
    }

    @Test
    fun theJellyfinListsAreMigrated() {
        keystore.open("jellyfin_secure", "old").edit().putString("jellyfin_accounts_json", jellyfinList(alex)).commit()

        assertEquals(listOf(alex), jellyfin().list())
        assertEquals(setOf("jellyfin:srv/u1"), raw("account_tokens").keys)
        assertFalse(raw("accounts").getValue("jellyfin").toString().contains("token-alex"))
    }

    @Test
    fun thePlainJellyfinListIsMigrated() {
        prefs("jellyfin_prefs_fallback").edit().putString("jellyfin_accounts_json", jellyfinList(alex)).commit()

        assertEquals(listOf(alex), jellyfin().list())
    }

    @Test
    fun theDebugStashAndTheSingleTokenAreMigratedToo() {
        keystore.open("auth_secure", "old").edit()
            .putString("yandex_token", "token-single")
            .putString("debug_hidden_accounts_json", yandexList(boris)).commit()

        val vault = yandex()

        assertEquals(listOf("me" to "token-single"), vault.list().map { it.uid to it.token })
        assertEquals(listOf(boris), vault.section(AccountSchemas.HIDDEN).value)
        assertEquals(setOf("yandex:me", "hidden/yandex:2"), raw("account_tokens").keys)
        assertEquals(listOf(boris), yandex().section(AccountSchemas.HIDDEN).value)
    }

    // --- An old list that cannot be read

    @Test
    fun anUnreadableListIsLeftAloneAndTheAccountsAreStillShownLocked() = runTest {
        oldSealed()
        prefs("account_order").edit().putString("order", """["yandex:2","jellyfin:srv/u1","yandex:9"]""").commit()
        prefs("removed_accounts").edit().putString("yandex:9", "Gone").commit()
        databaseAccounts = listOf("yandex:1", "yandex:2", "yandex:9", "local:device")
        keystore.failReads = true
        val before = raw("auth_secure")

        val vault = yandex(TestScope(StandardTestDispatcher(testScheduler)))

        assertFalse(vault.listReadable)
        assertEquals("at once, from the order", listOf("yandex:2"), vault.list().map { "yandex:${it.uid}" })
        assertEquals(AccountLock.CHECKING, vault.locks.value[AccountId.yandex("2")])
        runCurrent()
        assertEquals("then from queues and downloads; the removed one stays removed", listOf("2", "1"), vault.list().map { it.uid })
        advanceUntilIdle()
        assertEquals(
            mapOf(AccountId.yandex("2") to AccountLock.UNREADABLE, AccountId.yandex("1") to AccountLock.UNREADABLE),
            vault.locks.value
        )
        assertEquals("Yandex account", vault.list().first().displayName)
        assertEquals("the old file is as it was", before, raw("auth_secure"))
        assertTrue(newFiles.all { raw(it).isEmpty() })
    }

    @Test
    fun aListThatCannotBeParsedIsLeftAlone() {
        keystore.open("auth_secure", "old").edit().putString("accounts_list_json", "[{broken").commit()
        val before = raw("auth_secure")

        val vault = yandex()

        assertFalse(vault.listReadable)
        assertEquals(before, raw("auth_secure"))
        assertTrue(newFiles.all { raw(it).isEmpty() })
    }

    @Test
    fun aJellyfinPlaceholderKnowsItsUserButNoServerAddress() {
        keystore.open("jellyfin_secure", "old").edit().putString("jellyfin_accounts_json", "broken").commit()
        prefs("account_order").edit().putString("order", """["jellyfin:srv/u1"]""").commit()

        val shown = jellyfin().list().single()

        assertEquals("jellyfin:srv/u1", shown.id.value)
        assertEquals("", shown.serverUrl)
        assertEquals("Jellyfin account", shown.label)
    }

    @Test
    fun aListReadableLaterAddsOnlyWhatIsMissing() {
        oldSealed(anna, boris, anna.copy(uid = "3", token = "token-clara"))
        databaseAccounts = listOf("yandex:2")
        prefs("account_order").edit().putString("order", """["yandex:1","yandex:2"]""").commit()
        keystore.failOldReads = true
        val first = yandex()
        // Meanwhile: the user signs Anna in again, and removes Boris
        assertTrue(first.save(first.list().map { if (it.uid == "1") it.copy(token = "token-anna-new") else it }))
        assertTrue(first.save(first.list().filterNot { it.uid == "2" }))
        prefs("removed_accounts").edit().putString("yandex:2", "Boris").commit()

        keystore.failOldReads = false
        val later = yandex()

        assertEquals(listOf("1" to "token-anna-new", "3" to "token-clara"), later.list().map { it.uid to it.token })
        assertTrue(later.listReadable)
        assertEquals(listOf("1", "3"), yandex().list().map { it.uid })
    }

    // --- Failures at each step, and a kill between them

    private fun failedStepLosesNothing(breakIt: () -> Unit) {
        oldSealed()
        val before = raw("auth_secure")
        breakIt()

        val first = yandex()

        assertEquals("usable from the old list", listOf(anna, boris), first.list())
        assertEquals(before, raw("auth_secure"))
        disk.heal()
        assertEquals(listOf(anna, boris), yandex().list())
        assertEquals("the start that migrated keeps the old file", before, raw("auth_secure"))
        assertEquals(listOf(anna, boris), yandex().list())
        assertTrue("the start after that deletes it", raw("auth_secure").isEmpty())
        assertEquals(listOf(anna, boris), yandex().list())
    }

    @Test
    fun theFirstTokenWriteFails() = failedStepLosesNothing { disk.fail("account_tokens") { it == 1 } }

    @Test
    fun aKillAfterOneToken() = failedStepLosesNothing { disk.fail("account_tokens") { it >= 2 } }

    @Test
    fun aKillBetweenTheTokensAndTheRecords() = failedStepLosesNothing { disk.fail("accounts") { it == 1 } }

    @Test
    fun aKillBetweenTheRecordsAndTheMarker() = failedStepLosesNothing { disk.fail("accounts") { it == 2 } }

    @Test
    fun aDiskThatWritesNothing() = failedStepLosesNothing {
        disk.fail("account_tokens") { true }
        disk.fail("accounts") { true }
    }

    @Test
    fun theOldFileStaysWhileANewTokenDoesNotRead() {
        oldSealed()
        yandex()
        keystore.failKeys += "yandex:2"

        val vault = yandex()

        assertFalse(raw("auth_secure").isEmpty())
        assertEquals("one bad value locks one account", setOf(AccountId.yandex("2")), vault.locks.value.keys)
        assertEquals("token-anna", vault.list().first().token)
    }

    @Test
    fun aRetryThatSucceedsUnlocks() = runTest {
        oldSealed()
        yandex()
        keystore.failReads = true
        val vault = yandex(TestScope(StandardTestDispatcher(testScheduler)))
        assertEquals(2, vault.locks.value.size)

        advanceTimeBy(500)
        assertEquals(AccountLock.CHECKING, vault.locks.value[AccountId.yandex("1")])
        keystore.failReads = false
        advanceUntilIdle()

        assertTrue(vault.locks.value.isEmpty())
        assertEquals(listOf(anna, boris), vault.list())
    }

    // --- The Keystore table

    @Test
    fun aBrokenKeystoreOverSealedDataWritesNoPlainFileAndSignInIsRefused() = runTest {
        oldSealed()
        keystore.works = false
        val before = raw("auth_secure")
        val vault = yandex(TestScope(StandardTestDispatcher(testScheduler)))
        advanceUntilIdle()

        assertFalse(vault.save(vault.list() + UserAccount(uid = "temp_1", token = "token-new")))

        assertTrue(newFiles.all { raw(it).isEmpty() })
        assertEquals(before, raw("auth_secure"))
    }

    @Test
    fun aKeystoreThatBreaksLaterLocksTheAccountsAndRecoversByItself() {
        oldSealed()
        yandex()
        yandex()
        keystore.works = false

        val broken = yandex()

        assertEquals(listOf("Anna", "Boris"), broken.list().map { it.displayName })
        assertEquals(2, broken.locks.value.size)
        assertFalse(broken.save(broken.list() + UserAccount(uid = "temp_1", token = "token-new")))
        assertTrue(raw("account_tokens_plain").isEmpty())

        keystore.works = true
        assertEquals(listOf(anna, boris), yandex().list())
    }

    @Test
    fun aDeviceThatNeverHadSealedStorageKeepsUsingThePlainFile() {
        keystore.works = false
        prefs("auth_prefs_fallback").edit().putString("accounts_list_json", yandexList(anna)).commit()

        val vault = yandex()
        assertTrue(vault.save(vault.list() + boris))

        assertEquals(setOf("yandex:1", "yandex:2"), raw("account_tokens_plain").keys)
        assertTrue(raw("account_tokens").isEmpty())
        assertEquals(listOf(anna, boris), yandex().list())
        assertTrue(raw("auth_prefs_fallback").isEmpty())
    }

    @Test
    fun plainTokensMoveIntoTheSealedStoreOnceTheKeystoreWorks() {
        keystore.works = false
        assertTrue(yandex().save(listOf(anna)))

        keystore.works = true
        val vault = yandex()

        assertEquals(listOf(anna), vault.list())
        assertEquals(setOf("yandex:1"), raw("account_tokens").keys)
        assertTrue(raw("account_tokens_plain").isEmpty())
        assertNoTokenInClear()
    }

    @Test
    fun sealedOldDataWinsOverStrayPlainTokens() {
        oldSealed(anna)
        prefs("account_tokens_plain").edit().putString("yandex:1", "token-stray").commit()

        assertEquals(listOf(anna), yandex().list())
    }

    /** A Jellyfin id holds the section mark itself. */
    @Test
    fun aPlainJellyfinTokenMovesIntoTheSealedStoreToo() {
        keystore.works = false
        assertTrue(jellyfin().save(listOf(alex)))

        keystore.works = true

        assertEquals(listOf(alex), jellyfin().list())
        assertEquals(setOf("jellyfin:srv/u1"), raw("account_tokens").keys)
        assertTrue(raw("account_tokens_plain").isEmpty())
    }

    // --- Values and files that must not be lost or in the way

    @Test
    fun anUnreadableOptionalValueDoesNotHoldTheListBack() {
        oldSealed()
        keystore.open("auth_secure", "old").edit()
            .putString("yandex_token", "token-single")
            .putString("debug_hidden_accounts_json", yandexList(boris)).commit()
        keystore.failKeys += listOf("yandex_token", "debug_hidden_accounts_json")

        val vault = yandex()

        assertTrue(vault.listReadable)
        assertEquals(listOf(anna, boris), vault.list())
        assertTrue(vault.locks.value.isEmpty())
    }

    @Test
    fun anUnreadableSingleTokenWithNoListIsNotMigratedAsNothing() {
        keystore.open("auth_secure", "old").edit().putString("yandex_token", "token-single").commit()
        keystore.failKeys += "yandex_token"

        val vault = yandex()

        assertFalse(vault.listReadable)
        assertTrue(newFiles.all { raw(it).isEmpty() })
    }

    private fun plainListAfterTwoLaterStarts(plain: String): Pair<Map<String, *>, Map<String, *>> {
        oldSealed(anna)
        prefs("auth_prefs_fallback").edit().putString("accounts_list_json", plain).commit()
        val before = raw("auth_prefs_fallback")
        repeat(3) { assertEquals(listOf(anna), yandex().list()) }
        assertTrue("the sealed file is deleted as usual", raw("auth_secure").isEmpty())
        return before to raw("auth_prefs_fallback")
    }

    @Test
    fun aPlainListWithAnAccountOfItsOwnIsLeftUntouched() {
        val (before, after) = plainListAfterTwoLaterStarts(yandexList(anna, boris))

        assertEquals(before, after)
    }

    @Test
    fun aPlainListThatCannotBeParsedIsLeftUntouched() {
        val (before, after) = plainListAfterTwoLaterStarts("[{broken")

        assertEquals(before, after)
    }

    @Test
    fun aPlainListThatAddsNothingIsDeleted() {
        val (_, after) = plainListAfterTwoLaterStarts(yandexList(anna.copy(token = "token-old")))

        assertTrue(after.isEmpty())
    }

    // --- Writes

    @Test
    fun aSignInThatCannotBeStoredChangesNothing() {
        val vault = yandex()
        assertTrue(vault.save(listOf(anna)))
        for (file in listOf("account_tokens", "accounts")) {
            val before = newFiles.map(::raw)
            disk.fail(file) { it == 1 }

            assertFalse(file, vault.save(listOf(anna, boris)))
            disk.fail(file) { it == 1 }
            assertFalse(file, vault.save(listOf(anna.copy(token = "token-anna-new"))))
            disk.heal()

            assertEquals(file, listOf(anna), vault.list())
            assertEquals(file, before, newFiles.map(::raw))
        }
    }

    /** A reload between reading the list and saving it would read as a removal: [AccountVault.atomic] holds it off. */
    @Test
    fun aListBuiltInsideAtomicCannotMissAReload() {
        val vault = yandex()
        vault.save(listOf(anna))
        var reloaded = false
        vault.atomic {
            val other = Thread { vault.save(vault.list() + boris); reloaded = true }.apply { start() }
            other.join(200)
            assertFalse("another writer waits", reloaded)
        }
    }

    @Test
    fun removingDropsTheToken() {
        val vault = yandex()
        vault.save(listOf(anna, boris))

        vault.save(listOf(boris))

        assertEquals(setOf("yandex:2"), raw("account_tokens").keys)
        assertEquals(listOf(boris), yandex().list())
    }

    @Test
    fun theDatabaseQueryForPlaceholdersRuns() {
        assertEquals(emptyList<String>(), DatabaseAccountIds.read(context))
    }
}

/** A Keystore that can be broken: values are stored reversed, so none of them reads as the token in the raw file. */
private class FakeKeystore : SecureStorage {
    private val context: Application = ApplicationProvider.getApplicationContext()
    var works = true
    var failReads = false
    var failOldReads = false
    val failKeys = mutableSetOf<String>()
    var androidx: SharedPreferences? = null
    var disk: ((String) -> SharedPreferences)? = null

    override fun works() = works

    override fun open(file: String, alias: String): SharedPreferences {
        val raw = disk?.invoke(file) ?: context.getSharedPreferences(file, Context.MODE_PRIVATE)
        return object : SharedPreferences by raw {
            override fun getString(key: String, defValue: String?): String? {
                val unreadable = !works || failReads || (failOldReads && file != "account_tokens") || key in failKeys
                return if (unreadable) defValue else raw.getString(key, null)?.reversed() ?: defValue
            }

            override fun edit(): SharedPreferences.Editor {
                val editor = raw.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun putString(key: String, value: String?) = apply {
                        check(works) { "broken Keystore" }
                        editor.putString(key, value?.reversed())
                    }

                    override fun remove(key: String) = apply { editor.remove(key) }
                    override fun commit() = editor.commit()
                }
            }
        }
    }

    override fun openAndroidx(file: String) = androidx
}

/** The app's preference files, with commits that fail: nothing of a failed one is written. */
private class FakeDisk {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val failing = mutableMapOf<String, (Int) -> Boolean>()
    private val commits = mutableMapOf<String, Int>()

    fun fail(file: String, commit: (Int) -> Boolean) {
        failing[file] = commit
        commits[file] = 0
    }

    fun heal() = failing.clear()

    fun open(file: String): SharedPreferences {
        val raw = context.getSharedPreferences(file, Context.MODE_PRIVATE)
        return object : SharedPreferences by raw {
            override fun edit(): SharedPreferences.Editor {
                val editor = raw.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun putString(key: String, value: String?) = apply { editor.putString(key, value) }
                    override fun putStringSet(key: String, values: MutableSet<String>?) = apply { editor.putStringSet(key, values) }
                    override fun putBoolean(key: String, value: Boolean) = apply { editor.putBoolean(key, value) }
                    override fun remove(key: String) = apply { editor.remove(key) }
                    override fun commit(): Boolean {
                        val number = commits.merge(file, 1, Int::plus)!!
                        return if (failing[file]?.invoke(number) == true) false else editor.commit()
                    }
                }
            }
        }
    }
}
