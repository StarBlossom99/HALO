package com.safeshift.app

/**
 * 폰 DB 암호화([PhoneDb])에서 Android 없이 시험할 수 있는 규칙(14단계 "폰 DB 보호").
 * SQLCipher·Keystore는 JVM 단위 테스트에서 돌지 않으므로, 파일 판별과 키 문자열 만들기만 여기에 둔다.
 */
object PhoneDbRules {
    /** 암호화하지 않은 SQLite 파일의 첫 16바이트. SQLCipher 파일은 첫 16바이트가 난수(salt)라 이 값과 같지 않다. */
    private val PLAIN_HEADER = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

    /** 키 바이트 수. SQLCipher raw key는 256비트다. */
    const val KEY_BYTES = 32

    /** 파일 첫 부분([head])이 평문 SQLite 머리글인지. 16바이트보다 짧으면 평문이 아니다. */
    fun isPlainSqlite(head: ByteArray): Boolean =
        head.size >= PLAIN_HEADER.size && PLAIN_HEADER.indices.all { head[it] == PLAIN_HEADER[it] }

    /**
     * SQLCipher raw key 형식 `x'<64자리 16진수>'`. 이 형식으로 주면 SQLCipher가 키 유도(PBKDF2)를 건너뛰어
     * 열 때마다 드는 시간이 짧다. 키가 이미 난수 256비트라 유도가 필요 없다.
     */
    fun rawKeyLiteral(key: ByteArray): String {
        require(key.size == KEY_BYTES) { "key must be $KEY_BYTES bytes" }
        return key.joinToString(separator = "", prefix = "x'", postfix = "'") { "%02x".format(it.toInt() and 0xff) }
    }

    /** DB 파일과 함께 지우거나 옮겨야 하는 SQLite 부속 파일의 접미사. */
    val SIDE_FILE_SUFFIXES = listOf("-wal", "-shm", "-journal")
}
