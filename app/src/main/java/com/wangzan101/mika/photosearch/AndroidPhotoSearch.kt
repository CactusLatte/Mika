package com.wangzan101.mika.photosearch

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.provider.MediaStore
import android.util.Log
import com.wangzan101.mika.diag.MikaLog
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.retrieval.universalembedder.UniversalEmbedder
import com.google.mediapipe.tasks.retrieval.universalembedder.UniversalEmbedderOptions
import com.wangzan101.mika.core.cap.photosearch.PhotoSearchMatch
import com.wangzan101.mika.core.cap.photosearch.PhotoSearchPort
import com.wangzan101.mika.core.cap.photosearch.PhotoSearchStatus
import com.wangzan101.mika.settings.FeatureFlags
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Android implementation of on-device photo search, backed by MediaPipe [UniversalEmbedder] running
 * the EmbeddingGemma model on the phone.
 *
 * One `smart_photo` call: finds photos by embedding the query and ranking the on-device index by
 * cosine similarity, then attaches small thumbnails of the top matches straight to the result so
 * they can be shown to the user without any further tool calls.
 *
 * The model file is loaded on demand the first time a search runs. To use it, place
 * `embeddinggemma-2-740m.litertlm` under `<app files>/models` or `<external files>/models`.
 * Until then [PhotoSearchStatus.modelInstalled] is false and the tool fails directly with
 * `model_missing`.
 */
class AndroidPhotoSearch(context: Context) : PhotoSearchPort {
    private val engine = AndroidEngine.get(context.applicationContext)
    override val status: PhotoSearchStatus get() = engine.status
    override suspend fun search(query: String, limit: Int): List<PhotoSearchMatch> = engine.search(query, limit)
    override suspend fun searchByImage(image: ByteArray, limit: Int): List<PhotoSearchMatch> = engine.searchByImage(image, limit)
}

/** Process-wide engine so the loaded model and the built index survive across tasks. */
internal class AndroidEngine(private val app: Context) {
    private val resolver = app.contentResolver
    private val lock = Mutex()
    @Volatile private var embedder: UniversalEmbedder? = null
    @Volatile private var loadFailed: String? = null
    @Volatile private var index: List<IndexedPhoto> = emptyList()
    @Volatile private var indexBuilt = false
    @Volatile private var lastMediaCount = -1
    @Volatile private var lastQueryError: String? = null
    @Volatile private var indexFailures = 0

    private data class IndexedPhoto(val id: String, val name: String, val uri: String, val embedding: FloatArray)

    companion object {
        private const val TAG = "MikaPhotoSearch"
        private const val MODEL_FILE = "embeddinggemma-2-740m.litertlm"
        private const val LITERTLM_SUFFIX = ".litertlm"
        /** v1 caps the in-memory index; raise once persisted indexing lands. */
        private const val MAX_INDEXED = 600
        private const val MAX_EDGE = 1024
        /** 缩略图边长与数量:直接附在工具结果里展示,多了会撑爆上下文。 */
        private const val THUMB_EDGE = 480
        private const val THUMB_MAX = 20
        /** 以图找相似图时,相似度 >= 这个值的当"同一张原图"排除掉(用户要找的是其他相似照片)。 */
        private const val SAME_IMAGE_SIMILARITY = 0.999

        @Volatile private var instance: AndroidEngine? = null

        fun get(context: Context): AndroidEngine {
            val active = context.applicationContext
            val current = instance
            if (current != null && current.app === active) return current
            return synchronized(this) {
                val again = instance
                if (again != null && again.app === active) again
                else {
                    val created = AndroidEngine(active)
                    instance = created
                    created
                }
            }
        }
    }

    private fun modelFile(): File? {
        // 只认一条路径:App 私有外部目录 models 里精确同名的模型文件(下载功能落的就是这里)
        val dir = app.getExternalFilesDir(null)?.let { File(it, "models") } ?: File(app.filesDir, "models")
        val exact = File(dir, MODEL_FILE)
        if (exact.isFile) return exact
        return null
    }

    private fun modelHint(): String =
        "本地照片搜索需要端侧模型（约 462MB），尚未下载。请去 设置 → 高级 → 端侧模型 一键下载后再试；不要改用打开相册等其他方式寻找照片。"

    val status: PhotoSearchStatus
        get() {
            val file = modelFile()
            if (file == null) {
                MikaLog.w(TAG, "status: model file missing")
                return PhotoSearchStatus(false, index.size, modelHint(), diagnostics = "model_missing")
            }
            Log.d(TAG, "status: model=" + file.absolutePath + " size=" + file.length() + " loadFailed=" + loadFailed + " indexed=" + index.size + " media=" + lastMediaCount)
            val diag = buildList {
                add("model=" + file.absolutePath)
                loadFailed?.let { add("load=" + it) }
                if (indexBuilt) add("media=$lastMediaCount indexed=${index.size} indexFailures=$indexFailures")
                else add("index_not_built")
                lastQueryError?.let { add("query_error=" + it) }
            }.joinToString(" | ")
            return PhotoSearchStatus(true, index.size, loadFailed, diagnostics = diag)
        }

    /** 推理加速设置变了(或已加载的模型作废时):下次推理按新设置重建。字段是 @Volatile,直接换引用即可。 */
    internal fun resetForAccelerator() {
        embedder = null
        loadFailed = null
    }

    private fun buildEmbedder(): UniversalEmbedder {
        val file = modelFile() ?: throw FileNotFoundException(MODEL_FILE)
        if (FeatureFlags.get(app).embeddingCpuOnly()) {
            Log.d(TAG, "init: CPU-only per settings")
            val cpu = BaseOptions.builder().setModelAssetPath(file.absolutePath).setDelegate(Delegate.CPU).build()
            return UniversalEmbedder.createFromOptions(
                app,
                UniversalEmbedderOptions.builder().setBaseOptions(cpu).setL2Normalize(true).build(),
            )
        }
        try {
            val gpu = BaseOptions.builder().setModelAssetPath(file.absolutePath).setDelegate(Delegate.GPU).build()
            Log.d(TAG, "init: trying GPU with model " + file.absolutePath)
            return UniversalEmbedder.createFromOptions(
                app,
                UniversalEmbedderOptions.builder().setBaseOptions(gpu).setL2Normalize(true).build(),
            )
        } catch (t: Throwable) {
            MikaLog.w(TAG, "init: GPU failed (" + t.message + "); falling back to CPU")
            val cpu = BaseOptions.builder().setModelAssetPath(file.absolutePath).setDelegate(Delegate.CPU).build()
            return UniversalEmbedder.createFromOptions(
                app,
                UniversalEmbedderOptions.builder().setBaseOptions(cpu).setL2Normalize(true).build(),
            )
        }
    }

    private suspend fun ensureEmbedder(): UniversalEmbedder? = withContext(Dispatchers.IO) {
        lock.withLock {
            val loaded = embedder
            if (loaded != null) {
                loaded
            } else if (loadFailed != null) {
                null
            } else {
                embedder = try {
                    buildEmbedder().also { Log.d(TAG, "init: embedder ready") }
                } catch (t: Throwable) {
                    loadFailed = t.message ?: "embedding model failed to load"
                    MikaLog.e(TAG, "init: load failed: " + loadFailed)
                    null
                }
                embedder
            }
        }
    }

    suspend fun search(query: String, limit: Int): List<PhotoSearchMatch> = withContext(Dispatchers.IO) {
        val e = ensureEmbedder()
        if (e == null) {
            MikaLog.w(TAG, "search: no embedder (loadFailed=" + loadFailed + ")")
            lastQueryError = loadFailed
            emptyList()
        } else {
            val queryEmbedding = runCatching {
                e.embedText(query).embeddings().firstOrNull()?.floatEmbedding()
            }.getOrNull()
            if (queryEmbedding == null) {
                lastQueryError = "embedText returned null"
                MikaLog.w(TAG, "search: embedText null for query")
                emptyList()
            } else {
                lastQueryError = null
                rankAgainstIndex(e, queryEmbedding, limit, "query")
            }
        }
    }

    /** 以图找相似图:输入图片走同一模型出向量,与索引余弦排序,交付与文本搜索一致。 */
    suspend fun searchByImage(image: ByteArray, limit: Int): List<PhotoSearchMatch> = withContext(Dispatchers.IO) {
        val e = ensureEmbedder()
        if (e == null) {
            MikaLog.w(TAG, "searchByImage: no embedder (loadFailed=" + loadFailed + ")")
            lastQueryError = loadFailed
            emptyList()
        } else {
            val queryEmbedding = runCatching { embedImage(e, image) }.getOrNull()
            if (queryEmbedding == null) {
                lastQueryError = "embed image returned null"
                MikaLog.w(TAG, "searchByImage: embed image null")
                emptyList()
            } else {
                lastQueryError = null
                rankImageAgainstIndex(e, queryEmbedding, limit)
            }
        }
    }

    /**
     * 以图找相似图:输入的那张原图本身和索引里同一张会 100% 余弦命中,
     * 用户要找的是"其他相似的照片",所以把相似度 100% 的那条排除掉再排序交付。
     */
    private suspend fun rankImageAgainstIndex(e: UniversalEmbedder, queryEmbedding: FloatArray, limit: Int): List<PhotoSearchMatch> {
        lock.withLock {
            if (!indexBuilt) {
                index = buildIndex(e)
                indexBuilt = true
                Log.d(TAG, "search: index built media=" + lastMediaCount + " indexed=" + index.size)
            }
        }
        val ranked = index
            .map { it to cosine(queryEmbedding, it.embedding) }
            .filter { it.second < SAME_IMAGE_SIMILARITY }
            .sortedByDescending { it.second }
        val picked = ranked.take(limit.coerceIn(1, 50))
        val withThumbs = picked.take(THUMB_MAX).map { (p, s) ->
            PhotoSearchMatch(p.id, p.name, p.uri, s, thumbnailOf(p.uri))
        }
        val rest = picked.drop(THUMB_MAX).map { (p, s) -> PhotoSearchMatch(p.id, p.name, p.uri, s, null) }
        val out = withThumbs + rest
        Log.d(TAG, "search(image): indexed=" + index.size + " hits=" + out.size + " thumbs=" + withThumbs.size + " (已排除原图同图)")
        return out
    }

    /** 建索引(进程内一次)后按查询向量余弦排序,附缩略图交付。 */
    private suspend fun rankAgainstIndex(e: UniversalEmbedder, queryEmbedding: FloatArray, limit: Int, kind: String): List<PhotoSearchMatch> {
        lock.withLock {
            if (!indexBuilt) {
                index = buildIndex(e)
                indexBuilt = true
                Log.d(TAG, "search: index built media=" + lastMediaCount + " indexed=" + index.size)
            }
        }
        val ranked = index
            .map { it to cosine(queryEmbedding, it.embedding) }
            .sortedByDescending { it.second }
        val picked = ranked.take(limit.coerceIn(1, 50))
        val withThumbs = picked.take(THUMB_MAX).map { (p, s) ->
            PhotoSearchMatch(p.id, p.name, p.uri, s, thumbnailOf(p.uri))
        }
        val rest = picked.drop(THUMB_MAX).map { (p, s) -> PhotoSearchMatch(p.id, p.name, p.uri, s, null) }
        val out = withThumbs + rest
        Log.d(TAG, "search($kind): indexed=" + index.size + " hits=" + out.size + " thumbs=" + withThumbs.size)
        return out
    }

    /** 拿一张命中照片的缩略图字节(JPEG),失败返回 null。 */
    private fun thumbnailOf(uri: String): ByteArray? {
        val bytes = runCatching {
            resolver.openInputStream(android.net.Uri.parse(uri))?.use { it.readBytes() }
        }.getOrNull()
        if (bytes == null || bytes.isEmpty()) return null
        return runCatching { toThumbnail(bytes) }.getOrNull()
    }

    private fun toThumbnail(bytes: ByteArray): ByteArray {
        val sampled = sample(bytes, THUMB_EDGE)
        val src = BitmapFactory.decodeByteArray(sampled, 0, sampled.size)
            ?: throw FileNotFoundException("decode failed")
        val scaled = scaleToMaxEdge(src, THUMB_EDGE)
        if (scaled !== src) runCatching { src.recycle() }
        val out = ByteArrayOutputStream()
        if (!scaled.compress(Bitmap.CompressFormat.JPEG, 82, out)) throw FileNotFoundException("compress failed")
        return out.toByteArray()
    }

    /** Build the on-device index from the same MediaStore image view phone_data reads. */
    private fun buildIndex(e: UniversalEmbedder): List<IndexedPhoto> {
        val uri = MediaStore.Files.getContentUri("external")
        val selection =
            "${MediaStore.Files.FileColumns.MEDIA_TYPE} = ${MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE}"
        val cols = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME)
        val rows = mutableListOf<Pair<Long, String>>()
        runCatching {
            resolver.query(uri, cols, selection, null, "${MediaStore.MediaColumns.DATE_MODIFIED} DESC")?.use { c ->
                while (c.moveToNext() && rows.size < MAX_INDEXED) {
                    rows += c.getLong(0) to c.getString(1)
                }
            }
        }.onFailure {
            MikaLog.e(TAG, "index: MediaStore query failed: " + it.message)
        }
        lastMediaCount = rows.size
        Log.d(TAG, "index: MediaStore images visible=" + rows.size)
        val out = mutableListOf<IndexedPhoto>()
        var failures = 0
        for ((id, name) in rows) {
            val itemUri = ContentUris.withAppendedId(uri, id)
            val bytes = runCatching { resolver.openInputStream(itemUri)?.use { it.readBytes() } }.getOrNull()
            if (bytes == null || bytes.isEmpty()) {
                failures++
                continue
            }
            val embedding = runCatching { embedImage(e, bytes) }.getOrNull()
            if (embedding == null) {
                failures++
                continue
            }
            out += IndexedPhoto(id.toString(), name, itemUri.toString(), embedding)
        }
        indexFailures = failures
        if (failures > 0) MikaLog.w(TAG, "index: " + failures + " images failed to embed")
        return out
    }

    private fun embedImage(e: UniversalEmbedder, bytes: ByteArray): FloatArray? {
        val sampled = sample(bytes, MAX_EDGE)
        val src = BitmapFactory.decodeByteArray(sampled, 0, sampled.size) ?: return null
        val scaled = scaleToMaxEdge(src, MAX_EDGE)
        if (scaled !== src) {
            runCatching { src.recycle() }
        }
        val jpeg = ByteArrayOutputStream()
        if (!scaled.compress(Bitmap.CompressFormat.JPEG, 88, jpeg)) return null
        return runCatching {
            e.embedContent(listOf<Any>(jpeg.toByteArray())).embeddings().firstOrNull()?.floatEmbedding()
        }.getOrNull()
    }

    private fun sample(bytes: ByteArray, maxEdge: Int): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return bytes
        var sample = 1
        while (w / (sample * 2) >= maxEdge && h / (sample * 2) >= maxEdge) sample *= 2
        if (sample == 1) return bytes
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return bytes
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
        bmp.recycle()
        return out.toByteArray()
    }

    private fun scaleToMaxEdge(src: Bitmap, maxEdge: Int): Bitmap {
        val longest = maxOf(src.width, src.height)
        if (longest <= maxEdge) return src
        val scale = maxEdge.toFloat() / longest
        return Bitmap.createScaledBitmap(
            src,
            (src.width * scale).toInt().coerceAtLeast(1),
            (src.height * scale).toInt().coerceAtLeast(1),
            true,
        )
    }

    private fun cosine(a: FloatArray, b: FloatArray): Double {
        val n = minOf(a.size, b.size)
        if (n == 0) return 0.0
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in 0 until n) {
            val x = a[i].toDouble()
            val y = b[i].toDouble()
            dot += x * y
            na += x * x
            nb += y * y
        }
        val denom = Math.sqrt(na) * Math.sqrt(nb)
        return if (denom > 0) dot / denom else 0.0
    }
}
