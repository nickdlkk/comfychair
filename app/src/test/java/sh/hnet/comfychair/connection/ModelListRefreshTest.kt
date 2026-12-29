package sh.hnet.comfychair.connection

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelListRefreshTest {

    private fun node(classType: String, required: String): JSONObject =
        JSONObject("""{"$classType": {"input": {"required": $required}}}""")

    private fun allNodes(): MutableMap<String, JSONObject?> = mutableMapOf(
        "CheckpointLoaderSimple" to node("CheckpointLoaderSimple", """{"ckpt_name": [["b.safetensors", "a.safetensors"], {}]}"""),
        "UNETLoader" to node("UNETLoader", """{"unet_name": [["u2.safetensors", "u1.safetensors"], {}], "weight_dtype": [["default"], {}]}"""),
        "VAELoader" to node("VAELoader", """{"vae_name": [["vae.safetensors"], {}]}"""),
        "CLIPLoader" to node("CLIPLoader", """{"clip_name": [["clip-b.safetensors", "clip-a.safetensors"], {}]}"""),
        "DualCLIPLoader" to node(
            "DualCLIPLoader",
            """{"clip_name1": [["clip-a.safetensors"], {}], "clip_name2": [["clip-c.safetensors"], {}]}"""
        ),
        "CLIPVisionLoader" to node("CLIPVisionLoader", """{"clip_name": [["vision.safetensors"], {}]}"""),
        "LoraLoader" to node("LoraLoader", """{"lora_name": [["lora.safetensors"], {}]}"""),
        "LatentUpscale" to node("LatentUpscale", """{"upscale_method": [["nearest-exact", "bilinear"], {}]}"""),
        "LTXAVTextEncoderLoader" to JSONObject("{}"),
        "LatentUpscaleModelLoader" to node(
            "LatentUpscaleModelLoader",
            """{"model_name": ["COMBO", {"options": ["up2.safetensors", "up1.safetensors"]}]}"""
        ),
        "KSampler" to node(
            "KSampler",
            """{"sampler_name": [["euler", "dpmpp_2m"], {}], "scheduler": [["normal", "karras"], {}]}"""
        )
    )

    @Test
    fun buildsAllFieldsFromLoaderNodes() {
        val previous = ModelCache(textEncoders = listOf("old-encoder.safetensors"), isLoaded = true)
        val built = ModelListRefresh.build(allNodes(), previous)!!
        assertEquals(listOf("a.safetensors", "b.safetensors"), built.checkpoints)
        assertEquals(listOf("u1.safetensors", "u2.safetensors"), built.unets)
        assertEquals(listOf("vae.safetensors"), built.vaes)
        // clip_name* merged across the three clip loaders, deduplicated and sorted
        assertEquals(
            listOf("clip-a.safetensors", "clip-b.safetensors", "clip-c.safetensors", "vision.safetensors"),
            built.clips
        )
        assertEquals(listOf("lora.safetensors"), built.loras)
        assertEquals(listOf("bilinear", "nearest-exact"), built.upscaleMethods)
        // Node absent on this server: the previous list stays
        assertEquals(listOf("old-encoder.safetensors"), built.textEncoders)
        // COMBO form, server order kept
        assertEquals(listOf("up2.safetensors", "up1.safetensors"), built.latentUpscaleModels)
        assertEquals(listOf("dpmpp_2m", "euler"), built.samplers)
        assertEquals(listOf("karras", "normal"), built.schedulers)
        assertTrue(built.isLoaded)
        assertTrue(!built.isLoading)
        assertNull(built.lastError)
    }

    @Test
    fun failedFetchFailsTheAttempt() {
        val nodes = allNodes()
        nodes["LoraLoader"] = null
        assertNull(ModelListRefresh.build(nodes, ModelCache()))
    }

    @Test
    fun emptyOptionsAreARealEmptyList() {
        val nodes = allNodes()
        nodes["UNETLoader"] = node("UNETLoader", """{"unet_name": [[], {}]}""")
        val built = ModelListRefresh.build(nodes, ModelCache(unets = listOf("old.safetensors")))!!
        assertEquals(emptyList<String>(), built.unets)
    }

    @Test
    fun retriesUntilSuccess() = runBlocking {
        var attempts = 0
        val pauses = mutableListOf<Long>()
        val result = ModelListRefresh.withRetries(sleep = { pauses.add(it) }) {
            attempts++
            if (attempts < 3) null else "ok"
        }
        assertEquals("ok", result)
        assertEquals(3, attempts)
        assertEquals(listOf(1_000L, 3_000L), pauses)
    }

    @Test
    fun retriesGiveUpAfterThreeAttempts() = runBlocking {
        var attempts = 0
        val result = ModelListRefresh.withRetries(sleep = {}) {
            attempts++
            null
        }
        assertNull(result)
        assertEquals(3, attempts)
    }
}
