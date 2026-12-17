package com.example.teleprompter.camera

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream

/**
 * 视频存储：先可靠地写入 App 私有目录，录制完成后自动复制进公共相册。
 *
 * 设计原则：
 * 1. 录制阶段只用 FileOutputOptions 写私有目录 —— 这是所有 Android 版本都 100% 可靠的方式，
 *    不依赖 MediaStore.insert（部分国产 ROM 会抛 UnsupportedOperationException）。
 * 2. 录制成功后，在后台线程把文件复制到公共相册（默认存储位置就是相册），
 *    复制成功后删除私有副本，避免占用双份空间。
 * 3. 相册路径优先用 MediaStore（Android 10+ 的 Movies/TelePrompter），
 *    失败则回退到直接写公共 Movies 目录 + 媒体扫描；仍失败时保留私有文件并回传真实路径。
 */
class VideoStore(private val context: Context) {

    /** App 私有视频目录（始终可写，作为录制的第一落点） */
    val privateDir: File
        get() = File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "随行提词").apply {
            if (!exists()) mkdirs()
        }

    /** 生成带时间戳的视频文件（私有临时文件用纯 ascii 文件名） */
    fun createPrivateFile(): File = File(privateDir, "teleprompter_${System.currentTimeMillis()}.mp4")

    data class SaveResult(
        /** 相册中的文件名 */
        val galleryName: String,
        /** 成功保存到相册时的可读位置；失败为 null */
        val galleryLocation: String?,
        /** 相册条目的 content uri（成功时） */
        val galleryUri: String?,
        /** 私有文件真实路径（用于失败兜底提示） */
        val privatePath: String,
        val inGallery: Boolean
    )

    /**
     * 录制完成后调用：把私有文件复制到公共相册。
     * 任何异常都被吞掉并降级，绝不抛出，保证"录制成功"这件事本身不受存储影响。
     * 注意：文件可能很大，请在后台线程调用。
     */
    fun copyToGallery(file: File, displayName: String): SaveResult {
        // 1) MediaStore（Android 10+ 标准方式，写入 Movies/TelePrompter；9 及以下也尝试）
        val mediaStoreUri = tryCopyViaMediaStore(file, displayName)
        if (mediaStoreUri != null) {
            safeDelete(file)
            return SaveResult(
                galleryName = displayName,
                galleryLocation = "$GALLERY_LOCATION_LABEL（$GALLERY_RELATIVE_DIR）",
                galleryUri = mediaStoreUri,
                privatePath = file.absolutePath,
                inGallery = true
            )
        }

        // 2) 回退：直接写公共 Movies 目录（Android 9 及以下可写），再触发媒体扫描
        val legacyPath = tryCopyViaLegacyPath(file, displayName)
        if (legacyPath != null) {
            safeDelete(file)
            return SaveResult(
                galleryName = displayName,
                galleryLocation = "$GALLERY_LOCATION_LABEL（$GALLERY_RELATIVE_DIR）",
                galleryUri = null,
                privatePath = file.absolutePath,
                inGallery = true
            )
        }

        // 3) 都失败：文件仍在私有目录，明确告知真实位置
        return SaveResult(
            galleryName = displayName,
            galleryLocation = null,
            galleryUri = null,
            privatePath = file.absolutePath,
            inGallery = false
        )
    }

    /** 通过 MediaStore 复制，成功返回 content uri 字符串，失败返回 null */
    private fun tryCopyViaMediaStore(file: File, displayName: String): String? {
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    // RELATIVE_PATH 用纯 ascii 的 Movies 子目录，避免部分 ROM 对中文路径 insert 失败
                    put(MediaStore.Video.Media.RELATIVE_PATH, GALLERY_RELATIVE_DIR)
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
            }
            val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            val uri: Uri = context.contentResolver.insert(collection, values)
                ?: throw IllegalStateException("MediaStore insert returned null")
            var copied = false
            try {
                val out: OutputStream? = context.contentResolver.openOutputStream(uri)
                if (out != null) {
                    out.use { output ->
                        FileInputStream(file).use { input -> input.copyTo(output) }
                    }
                    copied = true
                }
            } finally {
                if (copied && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val done = ContentValues().apply {
                        put(MediaStore.Video.Media.IS_PENDING, 0)
                    }
                    val updated = context.contentResolver.update(uri, done, null, null)
                    if (updated <= 0) {
                        // 未清除 pending 的话相册里看不到该条目，视为失败
                        copied = false
                    }
                }
                if (!copied) {
                    // 复制失败，删除刚创建的空条目，避免相册里留下坏文件
                    try {
                        context.contentResolver.delete(uri, null, null)
                    } catch (ignored: Exception) {
                    }
                }
            }
            if (copied) uri.toString() else null
        } catch (e: Exception) {
            Log.w(TAG, "MediaStore copy failed", e)
            null
        }
    }

    /** 回退方案：直接写公共 Movies 目录（仅 Android 9 及以下可行），成功返回绝对路径 */
    private fun tryCopyViaLegacyPath(file: File, displayName: String): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return null // Android 10+ 分区存储不允许直接写
        return try {
            val moviesDir = File(Environment.getExternalStorageDirectory(), Environment.DIRECTORY_MOVIES)
            val dir = File(moviesDir, GALLERY_ALBUM).apply { if (!exists()) mkdirs() }
            if (!dir.exists()) return null
            val dest = File(dir, displayName)
            FileInputStream(file).use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
            // 触发媒体扫描，让相册立刻能看到
            MediaScannerConnection.scanFile(
                context,
                arrayOf(dest.absolutePath),
                arrayOf("video/mp4"),
                null
            )
            dest.absolutePath
        } catch (e: Exception) {
            Log.w(TAG, "Legacy gallery copy failed", e)
            null
        }
    }

    private fun safeDelete(file: File) {
        try {
            if (file.exists() && !file.delete()) {
                Log.w(TAG, "Failed to delete private copy: ${file.absolutePath}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to delete private copy", e)
        }
    }

    companion object {
        private const val TAG = "VideoStore"
        const val GALLERY_ALBUM = "TelePrompter"
        val GALLERY_RELATIVE_DIR = "${Environment.DIRECTORY_MOVIES}/$GALLERY_ALBUM"
        /** 相册/文件管理里展示的位置：视频（Movies/TelePrompter） */
        const val GALLERY_LOCATION_LABEL = "视频 / $GALLERY_ALBUM"
    }
}
