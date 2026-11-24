package com.safeshift.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 워치 데이터를 받을지 정하는 규칙([WorkerSession.accepts])을 검사한다(5단계, 2026-11-09).
 * 받으면 안 되는 때 받으면 동의 없이 생체 정보를 저장하게 되고, 받아야 할 때 막으면 근무 중 데이터가 끊긴다.
 */
class WorkerSessionTest {
    private val worker = Session("access", "refresh", 7, "worker07", "작업자", "WORKER")
    private val agreed = WorkerSession.Stored(userId = 7, consent = true, nodeId = "watch-a")

    @Test
    fun registeredWatchOfTheLoggedInWorkerWhoAgreedIsAccepted() {
        assertTrue(WorkerSession.accepts(worker, agreed, "watch-a"))
    }

    @Test
    fun ownWatchIgnoresConsentOnly() {
        // 철회한 뒤 센서 없는 일정을 보낼 때는 동의만 보지 않는다. 남의 워치·다른 계정·로그아웃이면 보내지 않는다.
        assertTrue(WorkerSession.ownWatch(worker, agreed.copy(consent = false), "watch-a"))
        assertFalse(WorkerSession.ownWatch(worker, agreed.copy(consent = false), "watch-b"))
        assertFalse(WorkerSession.ownWatch(worker, agreed.copy(userId = null), "watch-a"))
        assertFalse(WorkerSession.ownWatch(null, agreed, "watch-a"))
    }

    @Test
    fun otherWatchIsRejected() {
        assertFalse(WorkerSession.accepts(worker, agreed, "watch-b"))
    }

    @Test
    fun noConsentOrNoRegisteredWatchIsRejected() {
        assertFalse(WorkerSession.accepts(worker, agreed.copy(consent = false), "watch-a"))
        assertFalse(WorkerSession.accepts(worker, agreed.copy(nodeId = null), "watch-a"))
    }

    // 화면 없이 도는 서비스에서 refresh 토큰이 거절되면 네이티브 세션만 지워지고, 동의 값은 Flutter가 로그인
    // 화면에 올 때까지 남는다. 예전에는 이 사이에 온 데이터도 저장했다.
    @Test
    fun valuesLeftAfterTheSessionEndedAreNotUsed() {
        assertFalse(WorkerSession.accepts(null, agreed, "watch-a"))
    }

    // 다른 계정으로 로그인한 직후, 새 계정의 값을 알려 주기 전에 남아 있던 앞 계정의 동의를 쓰지 않는다.
    @Test
    fun valuesOfAnotherAccountAreNotUsed() {
        val other = worker.copy(userId = 8, loginId = "worker08")
        assertFalse(WorkerSession.accepts(other, agreed, "watch-a"))
        assertFalse(WorkerSession.accepts(worker, agreed.copy(userId = null), "watch-a"))
    }

    @Test
    fun managerSessionIsRejected() {
        assertFalse(WorkerSession.accepts(worker.copy(role = "MANAGER"), agreed, "watch-a"))
    }

    // 받지 않은 청크는 ACK하지 않으므로 워치가 다시 보낸다. 다시 로그인한 뒤 온 재전송은 한 번만 저장된다.
    @Test
    fun chunkRejectedWhileLoggedOutIsStoredOnceAfterLoggingInAgain() {
        val store = object : ChunkStore {
            val keys = mutableSetOf<String>()
            var rows = 0
            override fun has(key: String) = key in keys
            override fun insert(key: String, rows: List<VitalsStore.Row>): Boolean {
                if (keys.add(key)) this.rows += rows.size
                return true
            }
        }
        val intake = ChunkIntake(store)
        val parse: (MutableList<VitalsStore.Row>) -> Unit = { it += VitalsStore.Row(1_000, "hr_device", v1 = 72.0, status = 1) }
        // WatchVitals.onMessage와 같은 순서: 받을지 먼저 보고, 받을 때만 저장·ACK한다.
        fun deliver(session: Session?): Boolean =
            WorkerSession.accepts(session, agreed, "watch-a") && intake.receive("e1:1", parse)

        val whileLoggedOut = deliver(null)
        val afterLogin = deliver(worker)
        val resendAfterAckLost = deliver(worker)

        assertFalse(whileLoggedOut)
        assertTrue(afterLogin)
        assertTrue(resendAfterAckLost)
        assertEquals(1, store.rows)
    }
}
