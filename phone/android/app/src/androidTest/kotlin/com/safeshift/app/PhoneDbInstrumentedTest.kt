package com.safeshift.app

import android.content.Context
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.zetetic.database.DatabaseUtils
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyStore

/**
 * 폰 DB 암호화([PhoneDb])를 기기에서 확인한다(14단계 "폰 DB 보호").
 *
 * 앱 DB와 겹치지 않는 시험용 이름(`phone_db_test_*.db`)만 쓴다. 다만 DB 키는 앱과 같은 키를 쓰므로,
 * 키 분실 시험([keyLossRecreatesDatabase])은 앱의 실제 DB를 못 열게 만든다. 그래서 에뮬레이터에서만 돈다.
 *
 * 실행: `cd phone/android; ./gradlew :app:connectedDebugAndroidTest`
 */
@RunWith(AndroidJUnit4::class)
class PhoneDbInstrumentedTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val names = listOf("plain", "wal", "resume_keep", "resume_rename", "keyloss").map { "phone_db_test_$it.db" }

    @Before
    fun clean() = names.forEach(::deleteAll)

    @After
    fun cleanAfter() = names.forEach(::deleteAll)

    @Test
    fun plainDatabaseIsMigratedWithRows() {
        val name = "phone_db_test_plain.db"
        writePlain(name, rows = 1000, wal = false)

        val db = PhoneDb.open(context, name, wal = true)
        assertEquals(1000L, DatabaseUtils.longForQuery(db, "SELECT count(*) FROM probe", null))
        assertEquals(7L, DatabaseUtils.longForQuery(db, "PRAGMA user_version", null))
        db.close()

        assertEncrypted(name)
        assertFalse(File(dbPath(name).path + ".encrypting").exists())
    }

    @Test
    fun rowsOnlyInWalAreMigrated() {
        val name = "phone_db_test_wal.db"
        // 체크포인트하지 않은 WAL을 그대로 둔 채 복사해, 행이 WAL에만 있는 평문 DB를 만든다.
        val source = "phone_db_test_wal_src.db"
        val plain = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(dbPath(source), null)
        plain.enableWriteAheadLogging()
        plain.rawQuery("PRAGMA wal_autocheckpoint = 0", null).use { it.moveToFirst() }
        plain.execSQL("CREATE TABLE probe(id INTEGER PRIMARY KEY, v TEXT)")
        plain.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
        plain.beginTransaction()
        repeat(300) { plain.execSQL("INSERT INTO probe(v) VALUES ('wal-$it')") }
        plain.setTransactionSuccessful()
        plain.endTransaction()
        dbPath(source).copyTo(dbPath(name), overwrite = true)
        File(dbPath(source).path + "-wal").copyTo(File(dbPath(name).path + "-wal"), overwrite = true)
        plain.close()
        deleteAll(source)
        assertTrue("WAL must hold the rows", File(dbPath(name).path + "-wal").length() > 0)

        val db = PhoneDb.open(context, name, wal = true)
        assertEquals(300L, DatabaseUtils.longForQuery(db, "SELECT count(*) FROM probe", null))
        db.close()
        assertEncrypted(name)
    }

    @Test
    fun interruptedExportIsRedone() {
        // 내보내기 도중 멈춤: 평문 원본과 덜 만든 임시 파일이 함께 있다 → 임시 파일을 버리고 다시 옮긴다.
        val name = "phone_db_test_resume_keep.db"
        writePlain(name, rows = 50, wal = false)
        File(dbPath(name).path + ".encrypting").writeBytes(ByteArray(4096) { 1 })

        val db = PhoneDb.open(context, name, wal = false)
        assertEquals(50L, DatabaseUtils.longForQuery(db, "SELECT count(*) FROM probe", null))
        db.close()
        assertEncrypted(name)
        assertFalse(File(dbPath(name).path + ".encrypting").exists())
    }

    @Test
    fun interruptedRenameIsFinished() {
        // 원본을 지운 뒤 이름 바꾸기 전에 멈춤: 암호화된 임시 파일만 있다 → 원본 이름으로 바꿔 연다.
        val name = "phone_db_test_resume_rename.db"
        writePlain(name, rows = 20, wal = false)
        PhoneDb.open(context, name, wal = false).close()
        assertTrue(dbPath(name).renameTo(File(dbPath(name).path + ".encrypting")))

        val db = PhoneDb.open(context, name, wal = false)
        assertEquals(20L, DatabaseUtils.longForQuery(db, "SELECT count(*) FROM probe", null))
        db.close()
        assertFalse(File(dbPath(name).path + ".encrypting").exists())
    }

    @Test
    fun keyLossRecreatesDatabase() {
        assumeTrue("destroys the app's real db key; emulator only", isEmulator())
        val name = "phone_db_test_keyloss.db"
        writePlain(name, rows = 10, wal = false)
        PhoneDb.open(context, name, wal = false).close()

        // Keystore 키가 사라진 상황(백업 복원·키 손상): 감싼 DB 키를 더는 풀 수 없다.
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry("safeshift_db_key")
        PhoneDb.forgetKeyForTest()

        val db = PhoneDb.open(context, name, wal = false)
        assertEquals(0L, DatabaseUtils.longForQuery(db, "SELECT count(*) FROM sqlite_master WHERE name = 'probe'", null))
        db.close()
        assertEncrypted(name)
    }

    private fun writePlain(name: String, rows: Int, wal: Boolean) {
        val db = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(dbPath(name), null)
        if (wal) db.enableWriteAheadLogging()
        db.execSQL("CREATE TABLE probe(id INTEGER PRIMARY KEY, v TEXT)")
        db.beginTransaction()
        repeat(rows) { db.execSQL("INSERT INTO probe(v) VALUES ('row-$it')") }
        db.setTransactionSuccessful()
        db.endTransaction()
        db.version = 7
        db.close()
        val head = dbPath(name).inputStream().use { input -> ByteArray(16).also { input.read(it) } }
        assertTrue(PhoneDbRules.isPlainSqlite(head))
    }

    private fun assertEncrypted(name: String) {
        val head = dbPath(name).inputStream().use { input -> ByteArray(16).also { input.read(it) } }
        assertFalse("$name must not be plain SQLite", PhoneDbRules.isPlainSqlite(head))
        val bytes = dbPath(name).readBytes().toString(Charsets.ISO_8859_1)
        assertFalse("$name must not contain plain rows", bytes.contains("row-") || bytes.contains("wal-"))
    }

    private fun dbPath(name: String): File = context.getDatabasePath(name).also { it.parentFile?.mkdirs() }

    private fun deleteAll(name: String) {
        val file = dbPath(name)
        (PhoneDbRules.SIDE_FILE_SUFFIXES + ".encrypting").forEach { File(file.path + it).delete() }
        file.delete()
    }

    private fun isEmulator(): Boolean =
        Build.FINGERPRINT.contains("generic") || Build.HARDWARE.contains("ranchu") || Build.PRODUCT.contains("sdk")
}
