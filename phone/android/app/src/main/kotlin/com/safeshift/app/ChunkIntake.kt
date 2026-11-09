package com.safeshift.app

/** 청크를 저장하는 곳. 실제로는 [VitalsStore], 테스트에서는 메모리 구현을 쓴다. */
interface ChunkStore {
    /** [key] 청크를 이미 저장했는지. 확인하지 못하면 false다(저장을 시도해 보면 알게 된다). */
    fun has(key: String): Boolean

    /**
     * [key] 청크의 [rows]를 청크 번호와 함께 한 번에 저장한다. 이미 저장한 청크였거나 저장에 성공하면 true,
     * 저장하지 못했으면 false다. false면 아무것도 남지 않는다.
     */
    fun insert(key: String, rows: List<VitalsStore.Row>): Boolean
}

/**
 * 워치 청크를 받아 저장하고 ACK할지 정한다(2026-11-09, 4단계 점검).
 *
 * - 재전송 걸러 내기: 워치는 ACK를 받지 못한 청크를 20초마다 다시 보낸다. 받은 청크 번호를 메모리뿐 아니라
 *   DB에도 측정값과 같은 트랜잭션으로 남겨, 앱이 다시 켜진 뒤 온 재전송도 두 번 저장하지 않는다. 두 번 저장되면
 *   CSV가 같은 측정 시각의 IBI를 이어 붙여 목록이 두 배가 된다.
 * - ACK 조건: 저장에 성공했을 때만 ACK한다. 워치는 ACK한 청크를 지우므로, 저장에 실패한 청크를 ACK하면
 *   폰에도 워치에도 남지 않는다. ACK하지 않으면 워치가 다시 보내 그때 다시 저장한다.
 * - 내용이 깨진 청크: 다시 보내도 똑같이 깨져 있으므로 값 없이 번호만 남기고 ACK해 버린다.
 *
 * 한 스레드([WatchVitals]의 전용 스레드)에서만 부른다.
 */
class ChunkIntake(private val store: ChunkStore, private val maxRemembered: Int = 20_000) {
    // 이번 프로세스에서 처리한 청크 번호. DB를 매번 묻지 않으려는 것이고, 넣은 순서대로 오래된 것부터 지운다.
    private val seen = LinkedHashSet<String>()

    /**
     * 청크 하나를 처리하고 ACK해야 하면 true를 돌려준다. [parse]는 청크 내용을 행으로 바꾸며, 화면용 최신값도
     * 이때 갱신한다. 이미 처리한 청크면 [parse]를 부르지 않는다.
     */
    fun receive(key: String, parse: (MutableList<VitalsStore.Row>) -> Unit, onParseError: (Exception) -> Unit = {}): Boolean {
        if (key in seen) return true
        if (store.has(key)) {
            remember(key)
            return true
        }
        val rows = ArrayList<VitalsStore.Row>()
        try {
            parse(rows)
        } catch (e: Exception) {
            onParseError(e)
            rows.clear()
        }
        if (!store.insert(key, rows)) return false
        remember(key)
        return true
    }

    private fun remember(key: String) {
        seen.add(key)
        if (seen.size > maxRemembered) seen.remove(seen.first())
    }
}
