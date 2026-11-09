package com.safeshift.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 세션을 SharedPreferences에 저장한다. 토큰이 든 세션은 Android Keystore의 AES 키로 암호화한다.
 *
 * 키는 기기 밖으로 나가지 않으므로, 백업으로 다른 기기에 복원된 값이나 키가 사라진 뒤의 값은 풀 수 없다.
 * 그때는 세션이 없는 것으로 보고 다시 로그인하게 한다. 저장은 [commit]으로 바로 디스크에 쓴다. 서버가
 * 토큰을 바꾼 뒤 저장 전에 프로세스가 죽으면 옛 토큰만 남아 다시 로그인해야 하기 때문이다.
 */
class AuthStore(context: Context) : SessionStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun load(): Session? {
        val stored = prefs.getString(KEY_SESSION, null) ?: return null
        return try {
            Session.fromJson(JSONObject(decrypt(stored)))
        } catch (e: Exception) {
            // 토큰 값은 남기지 않는다.
            Log.w(TAG, "stored session unreadable, clearing: ${e.javaClass.simpleName}")
            prefs.edit().remove(KEY_SESSION).commit()
            null
        }
    }

    override fun save(session: Session) {
        prefs.edit().putString(KEY_SESSION, encrypt(session.toJson())).commit()
    }

    override fun clear() {
        prefs.edit().remove(KEY_SESSION).commit()
    }

    override var lastLoginId: String?
        get() = prefs.getString(KEY_LOGIN_ID, null)
        set(value) {
            prefs.edit().putString(KEY_LOGIN_ID, value).commit()
        }

    override var baseUrl: String?
        get() = prefs.getString(KEY_BASE_URL, null)
        set(value) {
            prefs.edit().putString(KEY_BASE_URL, value).commit()
        }

    /** "<IV>:<암호문>"(각각 Base64)으로 암호화한다. */
    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(encrypted, Base64.NO_WRAP)
    }

    private fun decrypt(stored: String): String {
        val (iv, encrypted) = stored.split(':', limit = 2).map { Base64.decode(it, Base64.NO_WRAP) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(encrypted).toString(Charsets.UTF_8)
    }

    /** Keystore의 세션 키. 없으면 만든다. */
    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val TAG = "AuthStore"
        const val PREFS = "auth_session"
        const val KEY_SESSION = "session"
        const val KEY_LOGIN_ID = "last_login_id"
        const val KEY_BASE_URL = "base_url"
        const val KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "safeshift_auth_session"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_BITS = 128
    }
}
