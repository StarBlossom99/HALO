package com.safeshift.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 폰 DB 암호화의 기기 없이 시험할 수 있는 규칙([PhoneDbRules]). */
class PhoneDbRulesTest {
    private val plainHeader = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

    @Test
    fun plainHeaderIsDetected() {
        assertTrue(PhoneDbRules.isPlainSqlite(plainHeader))
        // 머리글 뒤에 페이지 내용이 이어져도 평문이다.
        assertTrue(PhoneDbRules.isPlainSqlite(plainHeader + ByteArray(100) { 7 }))
    }

    @Test
    fun encryptedOrShortFilesAreNotPlain() {
        // SQLCipher 파일의 첫 16바이트는 난수 salt다.
        assertFalse(PhoneDbRules.isPlainSqlite(ByteArray(16) { (it * 37 + 11).toByte() }))
        // 마지막 바이트(NUL)만 달라도 평문이 아니다.
        assertFalse(PhoneDbRules.isPlainSqlite(plainHeader.copyOf().also { it[15] = 1 }))
        assertFalse(PhoneDbRules.isPlainSqlite(plainHeader.copyOf(15)))
        assertFalse(PhoneDbRules.isPlainSqlite(ByteArray(0)))
    }

    @Test
    fun rawKeyLiteralIsSqlcipherRawKeyFormat() {
        val key = ByteArray(PhoneDbRules.KEY_BYTES) { it.toByte() }
        key[31] = 0xff.toByte()
        val literal = PhoneDbRules.rawKeyLiteral(key)
        // SQLCipher는 길이가 키 바이트 × 2 + 3이고 x'로 시작해 '로 끝날 때만 raw key로 본다.
        assertEquals(PhoneDbRules.KEY_BYTES * 2 + 3, literal.length)
        assertTrue(literal.startsWith("x'") && literal.endsWith("'"))
        assertEquals("x'000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1eff'", literal)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rawKeyLiteralRejectsWrongSize() {
        PhoneDbRules.rawKeyLiteral(ByteArray(16))
    }
}
