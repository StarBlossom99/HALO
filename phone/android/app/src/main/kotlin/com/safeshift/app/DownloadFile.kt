package com.safeshift.app

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.IOException
import java.io.OutputStreamWriter

/**
 * Flutter가 만든 글(관리자 CSV 등)을 휴대폰 `Download/` 폴더에 파일로 저장한다(7단계 관리자 CSV 저장).
 * Android 10 이상의 MediaStore를 써서 저장 권한 없이 쓴다. 작업자 생체 CSV는 [CsvExport]가 따로 만든다.
 */
object DownloadFile {
    /**
     * [text]를 [fileName]으로 `Download/`에 저장하고 `Download/실제 파일명` 경로를 돌려준다. 같은 이름이 있으면
     * Android가 뒤에 번호를 붙이므로 그 이름을 돌려준다. 실패하면 반쯤 쓴 파일을 지우고 예외를 던진다. 메인 스레드에서 부르지 않는다.
     */
    fun saveText(context: Context, fileName: String, mimeType: String, text: String): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) throw IOException("Android 10 이상에서만 저장할 수 있습니다")
        val resolver = context.contentResolver
        val uri = resolver.insert(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            },
        ) ?: throw IOException("Download 폴더에 파일을 만들지 못했습니다")
        try {
            val stream = resolver.openOutputStream(uri) ?: throw IOException("파일을 열지 못했습니다")
            OutputStreamWriter(stream, Charsets.UTF_8).use { it.write(text) }
            // 같은 이름이 있으면 Android가 "이름 (1).csv"처럼 바꿔 저장하므로 실제 이름을 다시 읽는다(PR #51 리뷰 9).
            val saved = resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
            return "${Environment.DIRECTORY_DOWNLOADS}/${saved ?: fileName}"
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }
}
