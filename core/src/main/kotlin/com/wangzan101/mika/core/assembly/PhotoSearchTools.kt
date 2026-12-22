package com.wangzan101.mika.core.assembly

import com.wangzan101.mika.core.cap.photosearch.PHOTO_SEARCH
import com.wangzan101.mika.core.cap.photosearch.PhotoSearchCapability
import com.wangzan101.mika.core.cap.sandbox.sandboxRunner
import com.wangzan101.mika.core.prompt.Prompts
import com.wangzan101.mika.core.tool.AgentTool
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.Risk
import com.wangzan101.mika.core.tool.ToolContext
import com.wangzan101.mika.core.tool.ToolDef
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.tool.Verb
import com.wangzan101.mika.core.tool.fail
import com.wangzan101.mika.core.tool.int
import com.wangzan101.mika.core.tool.Outcome
import com.wangzan101.mika.core.tool.okObj
import com.wangzan101.mika.core.tool.ok
import com.wangzan101.mika.core.tool.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Search the user's photos with a natural-language query, or find similar ones from an image,
 * using the local on-device embedding model.
 *
 * Delivers the top matches into the conversation as image cards (via the sandbox inbox, same as
 * copy/share), so the model does not have to copy or share them again.
 *
 * The tool is offered whenever the photo search capability is present, but it fails directly with
 * `model_missing` when the local embedding model is not installed, so the model can tell the user
 * how to enable it instead of pretending the search ran.
 */
internal object SearchLocalMedia : AgentTool {
    override val verb = Verb.SearchLocalMedia
    override val capability = PHOTO_SEARCH
    override val offScreen = true
    override val risk = Risk.Read
    override val def =
        ToolDef(
            NAME,
            Prompts.tool("smart_photo"),
            mapOf(
                "query" to str(
                    "Natural-language description of the photos you are looking for, e.g. \"photos of the " +
                        "beach at sunset\" or \"screenshots with a red button\". Optional when image is given.",
                ),
                "image" to str(
                    "Sandbox path (absolute or relative to /workspace) of a photo to find similar ones, " +
                        "e.g. a photo the user sent. Optional when query is given.",
                ),
                "limit" to int("Maximum matches to return, up to 20 (default 20).", 1, 20),
            ),
            listOf(),
        )

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val cap = ctx[PhotoSearchCapability.KEY]
            ?: return fail("photo_search_unavailable", "On-device photo search is not available for this task.")
        val status = cap.port!!.status
        if (!status.modelInstalled) {
            val message = status.message ?: "The local embedding model is not installed."
            // 硬拦截:以 Outcome.Failure 结束任务,AgentLoop 的 StopRules 不会再让模型下一步去开相册,
            // 引导文案必然成为最终结果,不依赖模型转述。
            return ToolExecution(
                buildJsonObject {
                    put("ok", false); put("error", "model_missing"); put("message", message); put("recoverable", true)
                },
                outcome = Outcome.Failure(message, subtype = "model_missing", recoverable = true),
            )
        }
        if (status.message != null) {
            return ToolExecution(
                buildJsonObject {
                    put("ok", false); put("error", "model_load_failed"); put("message", status.message); put("recoverable", true)
                },
                outcome = Outcome.Failure(status.message, subtype = "model_load_failed", recoverable = true),
            )
        }
        val query = a.str("query", min = 1, max = 512)
        val image = a.str("image", min = 1, max = 4096)
        if (query == null && image == null) {
            return fail("invalid_arguments", "query or image is required", recoverable = false)
        }
        // 召回清单:上限 20(模型传更大的值也压回)
        val limit = (a.int("limit", 1, 20) ?: 20).coerceIn(1, 20)
        val matches = if (image != null) {
            val port = cap.port
            val bytes = readImageBytes(ctx, image)
            if (bytes == null) return fail("invalid_image", "Could not read the image at '$image'.", recoverable = true)
            port.searchByImage(bytes, limit)
        } else {
            cap.port.search(query!!, limit)
        }
        val after = cap.port.status
        // 命中照片一次调用直接放进对话卡片:模型不用再 copy/share,也就不会逐张循环。
        // 交付用已经生成的 480px 缩略图(写进工作区再 share),不再复制 4MB 原图,避免每次搜索都大拷贝。
        val sandboxRunner = ctx.sandboxRunner
        val shown = mutableListOf<String>()
        // 展示由断层决定:分数曲线有明显落差(>= GAP_ABS_MIN)就只展示断层以上;否则展示全部(<= limit)
        val gaps = gapInfo(matches.map { it.similarity })
        val shownMatches = matches.take(gaps.keep + 1)
        val toDeliver = shownMatches.filter { it.image != null }
        if (sandboxRunner != null && toDeliver.isNotEmpty()) {
            sandboxRunner.run { ws, _ ->
                for (m in toDeliver) {
                    runCatching {
                        val rel = "inbox/thumb_${m.id}.jpg"
                        val path = writeBytes(ws, rel, m.image!!)
                        handIntoConversation(path, m.name, ws)?.let { shown += it }
                    }
                }
                ToolExecution(buildJsonObject { put("ok", true) })
            }
        }
        return ToolExecution(
            okObj {
                put("query", query ?: "")
                image?.let { put("image", it) }
                put("count", matches.size)
                put("displayed", shownMatches.size)
                if (matches.size > 1) {
                    put("gapMax", JsonPrimitive(gaps.maxGap))
                    put("gapMedian", JsonPrimitive(gaps.medianGap))
                    put("gapRatio", JsonPrimitive(gaps.ratio))
                }
                if (gaps.cut) {
                    put("gapCut", true)
                    put("notice", "只展示相似度断层以上的前 ${shownMatches.size} 张;其余 ${matches.size - shownMatches.size} 张相似度较低未展示")
                }
                put("indexedCount", after.indexedCount)
                if (matches.isEmpty()) put("notice", "no matches")
                if (shown.isNotEmpty()) put("shown", JsonArray(shown.map { JsonPrimitive(it) }))
                after.diagnostics?.let { put("diagnostics", it) }
                put(
                    "matches",
                    JsonArray(matches.map { m ->
                        buildJsonObject {
                            put("id", m.id)
                            put("name", m.name)
                            m.uri?.let { put("uri", it) }
                            put("similarity", JsonPrimitive(m.similarity))
                        }
                    }),
                )
            },
            images = matches.mapNotNull { it.image },
        )
    }

    private const val NAME = "smart_photo"

    /** 读工作区里的一张图:不限 view_image 的 5MB 档(embedding 会自动缩图)。读不到返回 null。 */
    private suspend fun readImageBytes(ctx: ToolContext, path: String): ByteArray? {
        val sandboxRunner = ctx.sandboxRunner ?: return null
        val exec = sandboxRunner.run { ws, _ ->
            val bytes = readBytes(ws, path)
            ToolExecution(okObj { put("read", bytes != null) }, image = bytes)
        }
        return exec.image?.takeIf { it.isNotEmpty() }
    }
}

/**
 * 断层阈值公式:T = max(GAP_ABS_MIN, GAP_MEDIAN_MULT × 本批相邻落差的中位数)。
 * 最大落差 >= T 才认为这是"相关/不相关的分界",在缺口处截断;否则保全部。
 * 两个常数按真机样本校准中;先照公式落地,跑几类查询对账后再定死。
 */
private const val GAP_ABS_MIN = 0.01
private const val GAP_MEDIAN_MULT = 3.0

/** 找出分数曲线上最大落差;落差 >= T 时在缺口处截断,否则保全部。 */
internal fun gapInfo(scores: List<Double>): GapInfo {
    if (scores.size < 2) {
        return GapInfo(keep = scores.lastIndex.coerceAtLeast(0), cut = false, maxGap = 0.0, medianGap = 0.0)
    }
    val gaps = (0 until scores.size - 1).map { scores[it] - scores[it + 1] }
    val sorted = gaps.sortedDescending()
    val medianGap = sorted[sorted.size / 2]
    val threshold = maxOf(GAP_ABS_MIN, GAP_MEDIAN_MULT * medianGap)
    var best = -1
    var bestGap = 0.0
    gaps.forEachIndexed { i, g ->
        if (g > bestGap) {
            bestGap = g
            best = i
        }
    }
    return if (bestGap >= threshold) {
        GapInfo(keep = best, cut = true, maxGap = bestGap, medianGap = medianGap)
    } else {
        GapInfo(keep = scores.lastIndex, cut = false, maxGap = bestGap, medianGap = medianGap)
    }
}

internal data class GapInfo(val keep: Int, val cut: Boolean, val maxGap: Double, val medianGap: Double) {
    val ratio: Double get() = if (medianGap > 0) maxGap / medianGap else 0.0
}
