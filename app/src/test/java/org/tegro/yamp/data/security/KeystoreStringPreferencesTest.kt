package org.tegro.yamp.data.security

import android.app.Application
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStore
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.SecureRandom
import java.security.Security
import java.security.cert.Certificate
import java.security.spec.AlgorithmParameterSpec
import java.util.Collections
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.KeyGeneratorSpi
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/** The key of an alias that several stores share. Robolectric has no AndroidKeyStore: a slow one stands in. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class KeystoreStringPreferencesTest {
    private val context: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun install() {
        FakeAndroidKeyStore.keys.clear()
        Security.addProvider(FakeAndroidKeyStore())
    }

    @After
    fun remove() = Security.removeProvider("AndroidKeyStore")

    @Test
    fun twoStoresWritingForTheFirstTimeAtOnceShareOneKey() {
        val stores = listOf("first", "second").map { it to KeystoreStringPreferences(context, it, "shared") }

        stores.map { (name, store) -> Thread { store.edit().putString("k", name).commit() }.apply { start() } }
            .forEach { it.join() }

        // New instances, as after a restart: nothing cached
        for ((name, _) in stores) assertEquals(name, KeystoreStringPreferences(context, name, "shared").getString("k", null))
    }
}

class FakeAndroidKeyStore : Provider("AndroidKeyStore", 1.0, "test") {
    init {
        put("KeyStore.AndroidKeyStore", Store::class.java.name)
        put("KeyGenerator.AES", Generator::class.java.name)
    }

    class Store : KeyStoreSpi() {
        override fun engineGetEntry(alias: String, protParam: KeyStore.ProtectionParameter?): KeyStore.Entry? =
            keys[alias]?.let { KeyStore.SecretKeyEntry(it) }
        override fun engineGetKey(alias: String, password: CharArray?): Key? = keys[alias]
        override fun engineDeleteEntry(alias: String) { keys.remove(alias) }
        override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit
        override fun engineStore(stream: OutputStream?, password: CharArray?) = Unit
        override fun engineContainsAlias(alias: String) = keys.containsKey(alias)
        override fun engineIsKeyEntry(alias: String) = keys.containsKey(alias)
        override fun engineIsCertificateEntry(alias: String) = false
        override fun engineAliases() = Collections.enumeration(keys.keys)
        override fun engineSize() = keys.size
        override fun engineGetCertificate(alias: String): Certificate? = null
        override fun engineGetCertificateChain(alias: String): Array<Certificate>? = null
        override fun engineGetCertificateAlias(cert: Certificate?): String? = null
        override fun engineGetCreationDate(alias: String): Date? = null
        override fun engineSetKeyEntry(alias: String, key: Key?, password: CharArray?, chain: Array<out Certificate>?) = Unit
        override fun engineSetKeyEntry(alias: String, key: ByteArray?, chain: Array<out Certificate>?) = Unit
        override fun engineSetCertificateEntry(alias: String, cert: Certificate?) = Unit
    }

    class Generator : KeyGeneratorSpi() {
        private var alias = ""
        override fun engineInit(random: SecureRandom?) = Unit
        override fun engineInit(params: AlgorithmParameterSpec, random: SecureRandom?) {
            alias = (params as KeyGenParameterSpec).keystoreAlias
        }
        override fun engineInit(keysize: Int, random: SecureRandom?) = Unit
        override fun engineGenerateKey(): SecretKey {
            // Long enough for a second caller to look for the key meanwhile
            Thread.sleep(200)
            return SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "AES").also { keys[alias] = it }
        }
    }

    companion object {
        val keys = ConcurrentHashMap<String, SecretKey>()
    }
}
