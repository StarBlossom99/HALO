package com.safeshift.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 워치 청크의 저장과 ACK 판단([ChunkIntake])을 검사한다(2026-11-09, 4단계 점검).
 * 같은 청크가 두 번 저장되면 CSV의 IBI 목록이 두 배가 되고, 저장에 실패한 청크를 ACK하면 데이터가 사라진다.
 */
class ChunkIntakeTest {
    /** DB 대신 쓰는 메모리 저장소. 앱이 다시 켜져도 남는 DB처럼 [ChunkIntake]와 따로 산다. */
    private class MemoryChunkStore : ChunkStore {
        val keys = mutableSetOf<String>()
        val rows = mutableListOf<VitalsStore.Row>()
        var failNextInserts = 0
        var inserts = 0

        override fun has(key: String) = key in keys
        override fun insert(key: String, rows: List<VitalsStore.Row>): Boolean {
            inserts++
            if (failNextInserts > 0) {
                failNextInserts--
                return false
            }
            if (keys.add(key)) this.rows += rows
            return true
        }
    }

    private val store = MemoryChunkStore()

    // HR 표본 하나에 IBI 두 박동이 든 청크.
    private val ibiChunk: (MutableList<VitalsStore.Row>) -> Unit = { rows ->
        rows += VitalsStore.Row(1_000, "hr_device", v1 = 72.0, status = 1)
        rows += VitalsStore.Row(1_000, "ibi", v1 = 800.0, v2 = 0.0, status = 0)
        rows += VitalsStore.Row(1_000, "ibi", v1 = 810.0, v2 = 1.0, status = 0)
    }

    @Test
    fun newChunkIsStoredAndAcked() {
        val acked = ChunkIntake(store).receive("e1:1", ibiChunk)

        assertTrue(acked)
        assertEquals(3, store.rows.size)
    }

    @Test
    fun resendInTheSameProcessIsAckedWithoutParsingAgain() {
        val intake = ChunkIntake(store)
        intake.receive("e1:1", ibiChunk)
        var parsed = 0

        val acked = intake.receive("e1:1", { parsed++ })

        assertTrue(acked)
        assertEquals(0, parsed)
        assertEquals(1, store.inserts)
    }

    // 앱을 다시 설치하거나 프로세스가 죽은 뒤 워치가 ACK받지 못한 청크를 다시 보낸 경우. 예전에는 메모리 기록이
    // 사라져 두 번 저장했고, CSV의 IBI 목록이 800;810;800;810이 됐다.
    @Test
    fun resendAfterTheAppRestartsIsNotStoredTwice() {
        ChunkIntake(store).receive("e1:1", ibiChunk)
        var parsed = 0

        val acked = ChunkIntake(store).receive("e1:1", { rows -> parsed++; ibiChunk(rows) })

        assertTrue(acked)
        assertEquals(0, parsed)
        assertEquals(listOf(800.0, 810.0), store.rows.filter { it.type == "ibi" }.map { it.v1 })
    }

    @Test
    fun failedStoreIsNotAckedAndTheResendIsStoredOnce() {
        val intake = ChunkIntake(store)
        store.failNextInserts = 1

        val firstTry = intake.receive("e1:1", ibiChunk)
        val resend = intake.receive("e1:1", ibiChunk)

        // 첫 번째는 ACK하지 않아 워치가 다시 보내고, 다시 온 것은 저장되어 ACK한다.
        assertFalse(firstTry)
        assertTrue(resend)
        assertEquals(3, store.rows.size)
    }

    @Test
    fun brokenChunkIsAckedWithoutValuesSoTheWatchStopsResending() {
        var reported: Exception? = null

        val acked = ChunkIntake(store).receive(
            "e1:9",
            parse = { rows ->
                rows += VitalsStore.Row(1_000, "hr_device", v1 = 72.0, status = 1)
                throw IllegalStateException("bad json")
            },
            onParseError = { reported = it },
        )

        assertTrue(acked)
        assertTrue(reported is IllegalStateException)
        // 깨지기 전에 모은 행도 남기지 않는다.
        assertEquals(0, store.rows.size)
        assertTrue("e1:9" in store.keys)
    }

    @Test
    fun differentEpochsWithTheSameIdAreDifferentChunks() {
        // 워치 앱을 다시 설치하면 번호가 1부터 다시 시작하지만 epoch가 달라 다른 청크다.
        val intake = ChunkIntake(store)
        intake.receive("e1:1", ibiChunk)
        intake.receive("e2:1", ibiChunk)

        assertEquals(6, store.rows.size)
    }
}
