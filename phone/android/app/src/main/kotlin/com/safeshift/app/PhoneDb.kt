package com.safeshift.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import net.zetetic.database.DatabaseUtils
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.SQLiteNotADatabaseException
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 폰 내부 DB(`vitals.db`, `analysis.db`, `status.db`, `collect_label.db`)를 SQLCipher로 암호화해 연다(14단계 "폰 DB 보호",
 * 2026-11-10 SQLCipher 확정, docs/guide.md "결정이 필요한 점").
 *
 * - 키: 난수 256비트 DB 키를 Android Keystore의 AES-GCM 키로 감싸 SharedPreferences([PREFS])에 둔다. Keystore 키는 꺼낼
 *   수 없어 SQLCipher 키로 바로 쓰지 못하기 때문이다. 백업·기기 이전·`run-as`로 DB 파일과 감싼 키가 밖으로 나가도 Keystore
 *   키가 없으면 풀 수 없다. 화면이 잠겨 있어도 백그라운드 서비스가 저장해야 하므로 사용자 인증을 요구하지 않는다.
 *   네 DB가 같은 키를 쓴다. 로그인 세션 키([AuthStore])와 별칭·저장소를 나눠, 로그아웃해도 DB 키는 남는다.
 * - 평문 DB: 암호화 전 빌드가 남긴 평문 파일은 처음 열 때 `sqlcipher_export`로 암호화 파일로 옮긴다([migrate]).
 *   분석 기준선·학습 진행(`analysis.db`)과 열린 사유·보내지 못한 보고(`status.db`)를 잃지 않기 위해서다.
 *   옮기는 중에 프로세스가 죽어도 다음에 열 때 이어서 정리한다([finishInterruptedMigration]).
 * - 키 분실: 감싼 키를 다시 풀 수 없으면(백업 복원, Keystore 키 사라짐) 새 키를 만든다. 그러면 기존 암호화 파일은 열리지
 *   않으므로 지우고 새로 만든다. 측정값은 어차피 3일만 두지만 기준선이 사라져 학습 기간이 다시 시작된다.
 *   Keystore가 잠깐 오류를 내는 경우는 지우지 않고 예외를 그대로 올린다([AuthStore]와 같은 기준).
 */
object PhoneDb {
    private const val TAG = "PhoneDb"

    private const val PREFS = "db_key_store"
    private const val KEY_WRAPPED = "wrapped_db_key"
    private const val KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "safeshift_db_key"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128

    /** 평문 → 암호화 옮기기 중의 임시 파일 접미사. */
    private const val MIGRATING_SUFFIX = ".encrypting"

    private val LOCK = Any()
    private var libraryLoaded = false
    private var cachedKey: String? = null

    /**
     * [name] DB를 암호화해 연다. 각 Store가 자기 `@Synchronized database()` 안에서 한 번만 부른다.
     * 연 뒤 테이블 만들기는 지금처럼 각 Store가 한다.
     */
    fun open(context: Context, name: String, wal: Boolean): SQLiteDatabase {
        val app = context.applicationContext
        loadLibrary()
        val key = key(app)
        val file = app.getDatabasePath(name)
        file.parentFile?.mkdirs()

        finishInterruptedMigration(file)
        if (isPlain(file)) migrate(file, key)

        val db = try {
            openEncrypted(file, key)
        } catch (e: SQLiteNotADatabaseException) {
            // 키가 바뀌었다(키 분실 뒤 새 키). 이 파일은 다시 열 수 없으므로 지우고 새로 만든다.
            Log.w(TAG, "$name not readable with current key, recreating")
            deleteWithSideFiles(file)
            openEncrypted(file, key)
        }
        if (wal) db.enableWriteAheadLogging()
        return db
    }

    /** DB 파일 [name]이 이미 있는지. 옮기다 멈춘 임시 파일만 남은 경우도 있는 것으로 본다. 파일을 만들지 않는다. */
    fun exists(context: Context, name: String): Boolean {
        val file = context.applicationContext.getDatabasePath(name)
        return file.exists() || File(file.path + MIGRATING_SUFFIX).exists()
    }

    private fun loadLibrary() = synchronized(LOCK) {
        if (!libraryLoaded) {
            System.loadLibrary("sqlcipher")
            libraryLoaded = true
        }
    }

    /** 열고 바로 한 번 읽는다. 키가 틀리면 여기서 [SQLiteNotADatabaseException]이 난다. */
    private fun openEncrypted(file: File, key: String): SQLiteDatabase {
        val db = SQLiteDatabase.openOrCreateDatabase(file, key.toByteArray(Charsets.US_ASCII), null, null, null)
        try {
            DatabaseUtils.longForQuery(db, "SELECT count(*) FROM sqlite_master", null)
        } catch (e: Exception) {
            db.close()
            throw e
        }
        return db
    }

    private fun isPlain(file: File): Boolean {
        if (!file.isFile || file.length() < 16) return false
        val head = ByteArray(16)
        file.inputStream().use { input -> if (input.read(head) < head.size) return false }
        return PhoneDbRules.isPlainSqlite(head)
    }

    /**
     * 평문 [file]을 같은 폴더의 임시 파일로 암호화해 내보낸 뒤 바꿔 끼운다. 평문 연결을 닫을 때 WAL 내용이 본 파일에 합쳐지고
     * WAL 파일이 지워지므로, 그 뒤에 원본을 지우고 임시 파일 이름을 바꾼다.
     */
    private fun migrate(file: File, key: String) {
        val tmp = File(file.path + MIGRATING_SUFFIX)
        deleteWithSideFiles(tmp)
        val started = System.currentTimeMillis()
        // ATTACH는 이 연결의 열기 플래그로 임시 파일을 만들므로 CREATE_IF_NECESSARY가 있어야 한다(없으면 code 14).
        val plain = SQLiteDatabase.openDatabase(
            file.path, "", null, SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY, null, null,
        )
        try {
            val userVersion = DatabaseUtils.longForQuery(plain, "PRAGMA user_version", null)
            // 경로는 앱 databases 폴더라 따옴표가 없고, 키는 16진수뿐이다.
            plain.execSQL("ATTACH DATABASE '${tmp.path}' AS encrypted KEY \"$key\"")
            plain.rawExecSQL("SELECT sqlcipher_export('encrypted')")
            plain.execSQL("PRAGMA encrypted.user_version = $userVersion")
            plain.execSQL("DETACH DATABASE encrypted")
        } catch (e: Exception) {
            plain.close()
            deleteWithSideFiles(tmp)
            throw e
        }
        plain.close()
        deleteWithSideFiles(file)
        if (!tmp.renameTo(file)) throw IllegalStateException("rename failed: ${tmp.name}")
        Log.i(TAG, "${file.name} encrypted in ${System.currentTimeMillis() - started} ms")
    }

    /**
     * 지난번 [migrate]가 중간에 멈췄으면 정리한다. 원본이 남아 있으면 내보내기가 덜 끝난 것이라 임시 파일을 버리고 다시 옮기고,
     * 원본이 없으면 원본을 지운 뒤 이름 바꾸기 전에 멈춘 것이라 임시 파일을 원본 이름으로 바꾼다.
     */
    private fun finishInterruptedMigration(file: File) {
        val tmp = File(file.path + MIGRATING_SUFFIX)
        if (!tmp.exists()) return
        if (file.exists()) {
            deleteWithSideFiles(tmp)
        } else if (!tmp.renameTo(file)) {
            throw IllegalStateException("rename failed: ${tmp.name}")
        }
        Log.w(TAG, "finished interrupted migration of ${file.name}")
    }

    /** 부속 파일(WAL 등)을 먼저 지우고 본 파일을 지운다. 평문 WAL이 암호화 파일 옆에 남지 않게 하기 위해서다. */
    private fun deleteWithSideFiles(file: File) {
        PhoneDbRules.SIDE_FILE_SUFFIXES.forEach { File(file.path + it).delete() }
        file.delete()
    }

    /** 계측 테스트 전용: 기억해 둔 키를 잊어 다음 [open]이 저장소에서 다시 읽게 한다(키 분실 시험). */
    internal fun forgetKeyForTest() = synchronized(LOCK) { cachedKey = null }

    // --- DB 키 ---

    /** SQLCipher raw key 문자열(`x'…'`). 처음 부를 때 만들거나 풀고, 프로세스 안에서는 기억해 둔다. */
    private fun key(context: Context): String = synchronized(LOCK) {
        cachedKey?.let { return@synchronized it }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val stored = prefs.getString(KEY_WRAPPED, null)
        val raw = stored?.let { wrapped ->
            try {
                unwrap(wrapped)
            } catch (e: Exception) {
                if (!isPermanent(e)) {
                    Log.w(TAG, "db key temporarily unreadable: ${e.javaClass.simpleName}")
                    throw e
                }
                Log.w(TAG, "db key lost (${e.javaClass.simpleName}), creating a new one; existing databases will be recreated")
                // 감싸기 키 자체가 깨졌거나 무효화됐으면 같은 별칭으로 새 키를 감쌀 수도 없으므로 지우고 다시 만든다(PR #146 리뷰).
                deleteKeystoreKey()
                null
            }
        } ?: ByteArray(PhoneDbRules.KEY_BYTES).also { fresh ->
            SecureRandom().nextBytes(fresh)
            // 저장에 실패한 키로 옮기기·열기를 하면 다음 실행 때 그 DB를 열 수 없어 지우게 된다(PR #146 리뷰).
            if (!prefs.edit().putString(KEY_WRAPPED, wrap(fresh)).commit()) {
                throw IllegalStateException("db key not saved")
            }
        }
        PhoneDbRules.rawKeyLiteral(raw).also { cachedKey = it }
    }

    /** 다시 시도해도 풀 수 없는 오류인지. [AuthStore.isPermanent]와 같은 기준이다. */
    private fun isPermanent(e: Exception): Boolean = when (e) {
        is AEADBadTagException,
        is UnrecoverableKeyException,
        is android.security.keystore.KeyPermanentlyInvalidatedException,
        is IllegalArgumentException,
        is IndexOutOfBoundsException,
        -> true
        else -> false
    }

    /** "<IV>:<암호문>"(각각 Base64). */
    private fun wrap(raw: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keystoreKey())
        val encrypted = cipher.doFinal(raw)
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(encrypted, Base64.NO_WRAP)
    }

    private fun unwrap(stored: String): ByteArray {
        val (iv, encrypted) = stored.split(':', limit = 2).map { Base64.decode(it, Base64.NO_WRAP) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, keystoreKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        val raw = cipher.doFinal(encrypted)
        require(raw.size == PhoneDbRules.KEY_BYTES) { "unexpected db key size" }
        return raw
    }

    /** Keystore의 감싸기 키. 없으면 만든다. [LOCK] 안에서만 부른다. */
    private fun keystoreKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        val existing = try {
            keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        } catch (e: UnrecoverableKeyException) {
            // 별칭이 깨져 읽을 수 없다. 감싼 DB 키도 풀 수 없으므로 지우고 새로 만든다(PR #146 리뷰).
            Log.w(TAG, "keystore key unreadable, recreating")
            keyStore.deleteEntry(KEY_ALIAS)
            null
        }
        existing?.let { return it }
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

    /** 감싸기 키를 지운다. 없으면 아무 일도 하지 않는다. [LOCK] 안에서만 부른다. */
    private fun deleteKeystoreKey() {
        KeyStore.getInstance(KEYSTORE).apply { load(null) }.deleteEntry(KEY_ALIAS)
    }
}
