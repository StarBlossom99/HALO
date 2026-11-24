package com.safeshift.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import org.json.JSONException
import org.json.JSONObject
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 세션을 SharedPreferences에 저장한다. 토큰이 든 세션은 Android Keystore의 AES 키로 암호화한다.
 *
 * 키는 기기 밖으로 나가지 않으므로, 백업으로 다른 기기에 복원된 값이나 키가 사라진 뒤의 값은 풀 수 없다.
 * 그때는 저장값을 지우고 다시 로그인하게 한다. Keystore가 잠깐 오류를 내는 것처럼 다시 시도하면 풀릴 수 있는
 * 경우에는 지우지 않는다(PR #23 리뷰). 여러 스레드에서 동시에 불러도 된다. 저장은 [commit]으로 바로 디스크에 쓴다. 서버가
 * 토큰을 바꾼 뒤 저장 전에 프로세스가 죽으면 옛 토큰만 남아 다시 로그인해야 하기 때문이다.
 */
class AuthStore(context: Context) : SessionStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun load(): Session? {
        val stored = prefs.getString(KEY_SESSION, null) ?: return null
        return try {
            Session.fromJson(JSONObject(decrypt(stored)))
        } catch (e: Exception) {
            // 로그에 토큰 값은 남기지 않는다.
            if (!isPermanent(e)) {
                Log.w(TAG, "stored session temporarily unreadable, keeping it: ${e.javaClass.simpleName}")
                throw SessionUnavailableException(e)
            }
            Log.w(TAG, "stored session unreadable, clearing: ${e.javaClass.simpleName}")
            prefs.edit().remove(KEY_SESSION).commit()
            // 세션 키 자체가 무효화됐으면 같은 별칭으로는 새 세션도 암호화할 수 없으므로 지운다. 다음 저장 때 [key]가 새로 만든다.
            // 세션은 이미 지웠으니 키 삭제가 실패해도 잃는 것이 없다. load()가 null·SessionUnavailableException 밖의 예외를
            // 내지 않도록 삼키고 로그만 남긴다(PR #147 리뷰).
            try {
                deleteKey()
            } catch (e: Exception) {
                Log.w(TAG, "session key not deleted: ${e.javaClass.simpleName}")
            }
            null
        }
    }

    /**
     * 다시 시도해도 풀 수 없는 오류인지. 키가 바뀌었거나(백업 복원·키 분실이면 [key]가 새 키를 만들어 태그 검사가
     * 실패한다) 저장값 형식이 깨진 경우다. 그 밖의 Keystore 오류는 일시적인 것으로 본다.
     */
    private fun isPermanent(e: Exception): Boolean = when (e) {
        is AEADBadTagException,
        is UnrecoverableKeyException,
        is android.security.keystore.KeyPermanentlyInvalidatedException,
        is JSONException,
        is IllegalArgumentException,
        is IndexOutOfBoundsException,
        -> true
        else -> false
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

    /**
     * Keystore의 세션 키. 없으면 만든다. 두 스레드가 처음에 동시에 만들면 늦게 만든 키가 앞의 키를 덮어써
     * 먼저 저장한 세션을 풀 수 없게 되므로 한 번에 하나만 들어온다.
     */
    private fun key(): SecretKey = synchronized(KEY_LOCK) {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        val existing = try {
            keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        } catch (e: UnrecoverableKeyException) {
            // 별칭이 깨져 읽을 수 없다. 그대로 두면 로그인해도 세션을 저장하지 못하므로 지우고 새로 만든다.
            Log.w(TAG, "session key unreadable, recreating")
            keyStore.deleteEntry(KEY_ALIAS)
            null
        }
        existing?.let { return@synchronized it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        generator.generateKey()
    }

    /** 세션 키를 지운다. 없으면 아무 일도 하지 않는다. */
    private fun deleteKey() = synchronized(KEY_LOCK) {
        KeyStore.getInstance(KEYSTORE).apply { load(null) }.deleteEntry(KEY_ALIAS)
    }

    private companion object {
        val KEY_LOCK = Any()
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
