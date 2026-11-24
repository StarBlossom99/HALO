package com.safeshift.app

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 수신 기록을 앱 내부 파일에 남긴다. logcat은 오래된 줄이 밀려나므로, 화면을 꺼 둔 동안 서비스가
 * 받은 기록을 나중에 확인하려면 파일이 필요하다. 생체 값은 적지 않고 개수와 측정 시각만 적는다.
 *
 * 꺼내는 방법: `adb exec-out run-as com.safeshift.app cat files/vitals_log.txt`
 */
object VitalsLog {
    private const val TAG = "VitalsLog"
    private const val FILE_NAME = "vitals_log.txt"
    private const val OLD_FILE_NAME = "vitals_log.old.txt"

    // 파일이 이 크기를 넘으면 이전 파일로 넘기고 새로 쓴다.
    private const val MAX_BYTES = 1_000_000L

    /** [line]을 시각과 함께 파일에 덧붙인다. 기록 실패가 수신을 멈추면 안 되므로 예외를 삼킨다. */
    @Synchronized
    fun write(context: Context, line: String) {
        try {
            val file = File(context.filesDir, FILE_NAME)
            if (file.length() > MAX_BYTES) file.renameTo(File(context.filesDir, OLD_FILE_NAME))
            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            file.appendText("$time $line\n")
        } catch (e: Exception) {
            Log.w(TAG, "write failed", e)
        }
    }

    /**
     * 동의 철회(14단계): 기록 파일 둘을 지운다. 생체 값은 없지만 휴식 판정 결과·상시 감시 사건·알림 시각·착용 여부가 남기 때문이다.
     * 지운 뒤 [write]가 새 파일을 만든다.
     */
    @Synchronized
    fun clear(context: Context) {
        listOf(FILE_NAME, OLD_FILE_NAME).forEach { name ->
            val file = File(context.filesDir, name)
            if (file.exists() && !file.delete()) Log.w(TAG, "could not delete $name")
        }
    }
}
