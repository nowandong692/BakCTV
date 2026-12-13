package com.bakctv.app

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.webkit.JavascriptInterface
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

/**
 * 앱 안 보기 화면(웹뷰)의 "⏺ 녹화"를 파일로 저장하는 통로.
 * 웹 화면이 1초마다 녹화 조각(base64)을 넘기면 바로 파일에 이어 쓴다 → 갤러리 "박CTV" 앨범.
 * (웹뷰는 브라우저처럼 '다운로드'를 할 수 없어서 필요)
 */
class ViewerSaveBridge(private val ctx: Context, private val allowed: () -> Boolean) {

    private var out: OutputStream? = null
    private var finish: ((Boolean) -> String)? = null

    /** 녹화 시작: 저장할 파일을 연다. 성공하면 true */
    @JavascriptInterface
    fun begin(name: String, mime: String): Boolean {
        if (!allowed()) return false
        abort()
        return try {
            if (Build.VERSION.SDK_INT >= 29) openMediaStore(name, mime) else openLegacy(name, mime)
            true
        } catch (_: Exception) { abort(); false }
    }

    /** 녹화 조각 이어 쓰기 */
    @JavascriptInterface
    fun chunk(b64: String): Boolean = try {
        out?.write(Base64.decode(b64, Base64.DEFAULT)); out != null
    } catch (_: Exception) { false }

    /** 녹화 끝: 저장 위치 종류("gallery" / "app")를, 실패하면 "" */
    @JavascriptInterface
    fun end(): String = try {
        out?.flush(); out?.close(); out = null
        finish?.invoke(true) ?: ""
    } catch (_: Exception) { abort(); "" } finally { finish = null }

    /** 실패·취소: 만들던 파일 지우기 */
    @JavascriptInterface
    fun abort() {
        try { out?.close() } catch (_: Exception) { }
        out = null
        try { finish?.invoke(false) } catch (_: Exception) { }
        finish = null
    }

    private fun openMediaStore(name: String, mime: String) {
        val cr = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, mime)
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/박CTV")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri: Uri = cr.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("저장 위치를 만들 수 없음")
        out = cr.openOutputStream(uri) ?: throw IllegalStateException("파일을 열 수 없음")
        finish = { ok ->
            if (ok) {
                cr.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
                "gallery"
            } else { cr.delete(uri, null, null); "" }
        }
    }

    private fun openLegacy(name: String, mime: String) {
        val canWrite = ctx.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        val base = if (canWrite) Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
                   else ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: ctx.filesDir
        val file = File(File(base, "박CTV").apply { mkdirs() }, name)
        out = FileOutputStream(file)
        finish = { ok ->
            if (ok) {
                MediaScannerConnection.scanFile(ctx, arrayOf(file.absolutePath), arrayOf(mime), null)
                if (canWrite) "gallery" else "app"
            } else { file.delete(); "" }
        }
    }
}
