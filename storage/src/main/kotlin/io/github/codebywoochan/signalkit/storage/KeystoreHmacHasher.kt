package io.github.codebywoochan.signalkit.storage

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.github.codebywoochan.signalkit.core.KeyHasher
import io.github.codebywoochan.signalkit.core.toHex
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey

/**
 * [KeyHasher] that computes dedup keys and content hashes with a non-exportable HMAC-SHA256 key
 * held in the Android Keystore.
 *
 * A keyed hash matters because many messages are short and formulaic: with a plain hash, anyone
 * holding a copy of the database file could recover them by brute force. The key is created on
 * first use under [alias]. It is removed together with the database when app data is cleared or
 * the app is reinstalled, so stored keys never outlive the key that produced them.
 *
 * Instances with the same [alias] share one key, also across process restarts, so they produce
 * identical hashes. Changing [alias] on an existing install produces different hashes, and previously stored events
 * will no longer be recognized as duplicates.
 */
public class KeystoreHmacHasher(private val alias: String = StoreConfig.DEFAULT_KEYSTORE_ALIAS) : KeyHasher {
    private val key: SecretKey by lazy { loadOrCreate() }

    override fun hash(input: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(key)
        return mac.doFinal(input.toByteArray(Charsets.UTF_8)).toHex()
    }

    private fun loadOrCreate(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN).build())
        return gen.generateKey()
    }
}
