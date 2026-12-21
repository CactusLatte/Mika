package com.wangzan101.mika.photosearch

import android.content.Context
import java.io.File

/**
 * 端侧照片搜索的 embedding 模型定义。下载页和引擎共用这一份(文件名/大小/地址/落盘路径),
 * 保证两端判定一致。
 */
object EmbeddingModel {
    const val FILE = "embeddinggemma-2-740m.litertlm"
    /** 界面里展示的模型名。 */
    const val DISPLAY_NAME = "EmbeddingGemma-2 (740M)"
    const val SIZE = 484_622_336L
    const val URL =
        "https://huggingface.co/litert-community/embeddinggemma-2-740m-litert-lm/resolve/main/${FILE}"
    /** 下载前要求的最低可用空间(模型本体 + 约 30% 余量)。 */
    val MIN_FREE: Long = (600L shl 20)

    /** 模型放 App 私有外部目录:不占内部系统空间、用户可见、读写无需权限;外部取不到时退化为内部。 */
    fun targetDir(context: Context): File =
        context.getExternalFilesDir(null)?.let { File(it, "models") } ?: File(context.filesDir, "models")
    fun targetFile(context: Context): File = File(targetDir(context), FILE)
    fun installed(context: Context): Boolean {
        val f = targetFile(context)
        return f.isFile && f.length() == SIZE
    }

    fun freeSpace(context: Context): Long =
        runCatching {
            val base = context.getExternalFilesDir(null) ?: context.filesDir
            File(base.absolutePath).usableSpace
        }.getOrDefault(0L)

    fun stagingFile(context: Context): File = File(File(context.cacheDir, "downloads"), FILE)
}
