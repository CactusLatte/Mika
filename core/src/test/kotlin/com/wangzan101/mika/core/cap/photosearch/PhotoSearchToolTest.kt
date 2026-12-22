package com.wangzan101.mika.core.cap.photosearch

import com.wangzan101.mika.core.assembly.SearchLocalMedia
import com.wangzan101.mika.core.assembly.gapInfo
import com.wangzan101.mika.core.capability.PromptEnv
import com.wangzan101.mika.core.screen.visual.Shots
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.Verb
import com.wangzan101.mika.core.tool.AgentTool
import com.wangzan101.mika.core.tool.EvidenceLog
import com.wangzan101.mika.core.tool.Risk
import com.wangzan101.mika.core.tool.ToolConfig
import com.wangzan101.mika.core.tool.ToolContext
import com.wangzan101.mika.core.tool.ToolIndex
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoSearchToolTest {
    private fun capability(port: PhotoSearchPort?) = PhotoSearchCapability(port, tools = listOf(SearchLocalMedia))

    private class FakePort(var installed: Boolean, var matches: List<PhotoSearchMatch> = emptyList()) : PhotoSearchPort {
        val searches = mutableListOf<String>()
        val imageSearches = mutableListOf<ByteArray>()
        override val status = PhotoSearchStatus(installed, matches.size)
        override suspend fun search(query: String, limit: Int): List<PhotoSearchMatch> {
            searches += query
            return matches.take(limit)
        }
        override suspend fun searchByImage(image: ByteArray, limit: Int): List<PhotoSearchMatch> {
            imageSearches += image
            return matches.take(limit)
        }
    }

    private fun ctx(capability: PhotoSearchCapability): ToolContext {
        val ctx = ToolContext(
            ToolConfig(false, null, false, null, false, false, null, null, null, null, null),
            EvidenceLog(), ToolIndex(capability.tools()), null, Shots(),
        )
        capability.onTaskStart(ctx)
        return ctx
    }

    private fun args(tool: AgentTool, query: String? = null, image: String? = null, limit: Int? = null) =
        Args(tool.def, buildJsonObject {
            query?.let { put("query", it) }
            image?.let { put("image", it) }
            limit?.let { put("limit", it) }
        })

    @Test fun noPortOffersNoTool() {
        val capability = PhotoSearchCapability(null)
        assertTrue(capability.tools().isEmpty())
        assertTrue(capability.sections(PromptEnv(offered = setOf("smart_photo"), inlineScreen = false)).isEmpty())
    }

    @Test fun toolIsReadOnlyAndOffScreen() {
        val capability = capability(FakePort(installed = true))
        val tool = capability.tools().single()
        assertEquals("smart_photo", tool.name)
        assertEquals(Risk.Read, tool.risk)
        assertTrue(tool.offScreen)
    }

    @Test fun missingModelFailsDirectlyWithoutSearching() = runTest {
        val port = FakePort(installed = false)
        val capability = capability(port)
        val tool = capability.tools().single()
        val result = tool.execute(args(tool, "beach at sunset"), ctx(capability))
        assertEquals(false, result.content["ok"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("model_missing", result.content["error"]!!.jsonPrimitive.content)
        assertTrue(port.searches.isEmpty())
    }

    @Test fun searchReturnsStructuredMatches() = runTest {
        val port = FakePort(
            installed = true,
            matches = listOf(
                PhotoSearchMatch("1", "sunset.jpg", uri = "content://media/1", similarity = 0.92, image = byteArrayOf(1, 2, 3)),
                PhotoSearchMatch("2", "beach.png", similarity = 0.81),
            ),
        )
        val capability = capability(port)
        val tool = capability.tools().single()
        val result = tool.execute(args(tool, "beach at sunset", limit = 5), ctx(capability))
        assertEquals(true, result.content["ok"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("beach at sunset", result.content["query"]!!.jsonPrimitive.content)
        val matches = result.content["matches"]!!.jsonArray
        assertEquals(2, matches.size)
        assertEquals("sunset.jpg", matches[0].jsonObject["name"]!!.jsonPrimitive.content)
        assertTrue(result.followUpTools.isEmpty())
        assertEquals(1, result.images.size)
    }

    @Test fun requiresQueryOrImage() = runTest {
        val port = FakePort(installed = true)
        val capability = capability(port)
        val tool = capability.tools().single()
        val result = tool.execute(args(tool), ctx(capability))
        assertEquals(false, result.content["ok"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("invalid_arguments", result.content["error"]!!.jsonPrimitive.content)
        assertTrue(port.searches.isEmpty())
        assertTrue(port.imageSearches.isEmpty())
    }

    @Test fun imageSearchRequiresSandboxToReadThePhoto() = runTest {
        val port = FakePort(installed = true)
        val capability = capability(port)
        val tool = capability.tools().single()
        // 测试里没有沙箱:image 参数应直接失败,不走到检索
        val result = tool.execute(args(tool, image = "/workspace/upload.jpg", limit = 5), ctx(capability))
        assertEquals(false, result.content["ok"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("invalid_image", result.content["error"]!!.jsonPrimitive.content)
        assertTrue(port.imageSearches.isEmpty())
    }

    @Test fun sectionHiddenWhenToolNotOffered() {
        val capability = capability(FakePort(installed = true))
        assertTrue(capability.sections(PromptEnv(offered = emptySet(), inlineScreen = false)).isEmpty())
    }

    @Test fun sectionShownWhenToolOffered() {
        val capability = capability(FakePort(installed = true))
        assertFalse(capability.sections(PromptEnv(offered = setOf("smart_photo"), inlineScreen = false)).isEmpty())
    }

    @Test fun gapFormulaCutsDistinctQueryAndKeepsFlat() {
        // 猫:0.6995 后断崖到 0.63,应切到第 1 张
        val cat = gapInfo(listOf(0.6995, 0.6358, 0.6335, 0.6318, 0.6298, 0.6297))
        assertTrue(cat.cut)
        assertEquals(0, cat.keep)
        // 全平:没有可判别落差,不切
        val flat = gapInfo(listOf(0.66, 0.66, 0.66, 0.66))
        assertFalse(flat.cut)
        assertEquals(3, flat.keep)
    }
}
