package com.wangzan101.mika.photosearch

import android.content.Context
import com.wangzan101.mika.core.net.NetProxy
import com.wangzan101.mika.download.DownloadFile
import com.wangzan101.mika.download.DownloadProgress
import com.wangzan101.mika.download.VerifiedDownload
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.StateFlow
import okhttp3.OkHttpClient

/**
 * 下载/管理端侧 embedding 模型;复用仓库现成的 [VerifiedDownload](进度、校验、失败清理、取消)。
 *
 * 进程里只造一份([get] 复用):下载进度留在 [VerifiedDownload] 里,退出设置页再进来仍能看到
 * 正在跑的下载,而不是回到「未下载」。页面每次重建时拿同一份,`start` 也会对已在跑的 download 幂等返回。
 */
class EmbeddingModelDownloader(private val app: Context) {
    private val downloads = VerifiedDownload(
        NetProxy.shared.client(OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS)),
    )
    val key: String = "embeddinggemma"

    fun progress(): StateFlow<DownloadProgress> = downloads.progress(key)

    @Synchronized
    fun start(): Boolean {
        val staging = EmbeddingModel.stagingFile(app)
        val finalFile = EmbeddingModel.targetFile(app)
        val dir = EmbeddingModel.targetDir(app)
        if (EmbeddingModel.installed(app)) return false
        if (EmbeddingModel.freeSpace(app) < EmbeddingModel.MIN_FREE) return false
        return downloads.start(
            key,
            listOf(
                DownloadFile(
                    target = staging,
                    sources = listOf(EmbeddingModel.URL),
                    verify = { f -> check(f.length() == EmbeddingModel.SIZE) { "模型文件大小不符" } },
                    size = EmbeddingModel.SIZE,
                ),
            ),
            prepare = {
                dir.mkdirs()
                staging.parentFile?.mkdirs()
            },
            onComplete = {
                if (staging.length() != EmbeddingModel.SIZE) throw IOException("模型文件大小不符")
                dir.mkdirs()
                if (!staging.renameTo(finalFile)) {
                    // 同盘 rename 一般成功;失败时复制+删除兜底
                    staging.copyTo(finalFile, overwrite = true)
                    staging.delete()
                }
            },
        )
    }

    fun cancel() {
        downloads.cancel(key)
    }

    companion object {
        @Volatile private var shared: EmbeddingModelDownloader? = null

        fun get(context: Context): EmbeddingModelDownloader =
            shared ?: synchronized(this) {
                shared ?: EmbeddingModelDownloader(context.applicationContext).also { shared = it }
            }
    }
}
