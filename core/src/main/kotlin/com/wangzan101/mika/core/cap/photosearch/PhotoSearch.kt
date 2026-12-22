package com.wangzan101.mika.core.cap.photosearch

import com.wangzan101.mika.core.capability.Capability
import com.wangzan101.mika.core.capability.CapabilityKey
import com.wangzan101.mika.core.capability.CapabilityStatus
import com.wangzan101.mika.core.capability.PromptEnv
import com.wangzan101.mika.core.tool.Risk
import com.wangzan101.mika.core.prompt.Prompts
import com.wangzan101.mika.core.tool.AgentTool
import com.wangzan101.mika.core.tool.ToolContext

const val PHOTO_SEARCH = "photo_search"

/** One photo matched by a smart photo query. */
data class PhotoSearchMatch(
    val id: String,
    val name: String,
    val uri: String? = null,
    val similarity: Double,
    /** 命中照片的缩略图;由 App 端引擎生成,core 直接把图附到结果。 */
    val image: ByteArray? = null,
)

/** Where on-device smart photo search stands right now. */
data class PhotoSearchStatus(
    val modelInstalled: Boolean,
    val indexedCount: Int,
    val message: String? = null,
    /** App 端诊断摘要(模型路径、加载错误、建索引日志);只给调试看。 */
    val diagnostics: String? = null,
)

/**
 * On-device embedding model backed photo search. The app provides the Android implementation that
 * runs the local model; [status] reports false until the embedding model is installed so the tool
 * can fail directly with a clear message instead of guessing.
 */
interface PhotoSearchPort {
    val status: PhotoSearchStatus
    /** 一句话语义找图:文本描述 → 召回相册里内容相符的照片。 */
    suspend fun search(query: String, limit: Int): List<PhotoSearchMatch>
    /** 以图找相似图:一张图片字节 → 召回相册里内容最接近的照片。 */
    suspend fun searchByImage(image: ByteArray, limit: Int): List<PhotoSearchMatch>
}

internal class PhotoSearchCapability(val port: PhotoSearchPort?, private val tools: List<AgentTool> = emptyList()) : Capability {
    override val id = PHOTO_SEARCH
    override fun status() = CapabilityStatus.Available
    override fun tools(): List<AgentTool> = if (port != null) tools else emptyList()
    override fun onTaskStart(ctx: ToolContext) { ctx[KEY] = this }
    override fun sections(env: PromptEnv): List<String> =
        if (tools().any { it.name in env.offered }) listOf(env.gate(Prompts.capability(PHOTO_SEARCH))) else emptyList()

    companion object {
        val KEY = CapabilityKey<PhotoSearchCapability>(PHOTO_SEARCH)
    }
}
