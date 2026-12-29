package sh.hnet.comfychair.connection

import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lightweight model-list refresh: instead of the full /object_info (tens of MB on servers with many
 * custom nodes, uncompressed, and easily cut off on a weak link), fetch only the loader nodes the
 * model lists come from via /object_info/<NodeClass> (a few KB each) and rebuild the lists.
 *
 * The full fetch still runs on connect, where the node registry needs every node definition; this
 * path only replaces the [ModelCache] lists. A node the server does not have answers {} and keeps
 * the previous list for its fields; a failed fetch (null) fails the whole attempt so it can retry.
 */
object ModelListRefresh {

    /** The nodes the model lists are read from, smallest set covering every [ModelCache] field. */
    val nodeClasses: List<String> = listOf(
        "CheckpointLoaderSimple",   // ckpt_name
        "UNETLoader",               // unet_name
        "VAELoader",                // vae_name
        "CLIPLoader",               // clip_name
        "DualCLIPLoader",           // clip_name1/2
        "CLIPVisionLoader",         // clip_name (vision encoders share the clip list)
        "LoraLoader",               // lora_name
        "LatentUpscale",            // upscale_method
        "LTXAVTextEncoderLoader",   // text_encoder (absent on servers without LTX nodes)
        "LatentUpscaleModelLoader", // model_name
        "KSampler"                  // sampler_name, scheduler
    )

    /**
     * Rebuild the model lists from per-node /object_info answers.
     *
     * @param nodes class type to its /object_info answer; an empty object means the server does not
     *   have that node (its fields keep [previous]), null means the fetch failed
     * @return the refreshed cache, or null when any fetch failed and the attempt should retry
     */
    fun build(nodes: Map<String, JSONObject?>, previous: ModelCache): ModelCache? {
        if (nodes.values.any { it == null }) return null

        fun field(nodeClass: String, fieldName: String, fallback: List<String>): List<String> =
            options(nodes[nodeClass], nodeClass, fieldName) ?: fallback

        // clip_name, clip_name1, clip_name2... merged across the clip loaders, as the registry's
        // prefix lookup does for the full fetch
        val clips = listOf("CLIPLoader", "DualCLIPLoader", "CLIPVisionLoader")
            .flatMap { nodeClass -> optionsWithPrefix(nodes[nodeClass], nodeClass, "clip_name").orEmpty() }
            .toSet().sorted()

        return ModelCache(
            checkpoints = field("CheckpointLoaderSimple", "ckpt_name", previous.checkpoints).sorted(),
            unets = field("UNETLoader", "unet_name", previous.unets).sorted(),
            vaes = field("VAELoader", "vae_name", previous.vaes).sorted(),
            clips = if (clips.isEmpty() && previous.clips.isNotEmpty() &&
                listOf("CLIPLoader", "DualCLIPLoader", "CLIPVisionLoader").all { nodes[it]?.length() == 0 }
            ) previous.clips else clips,
            loras = field("LoraLoader", "lora_name", previous.loras).sorted(),
            upscaleMethods = field("LatentUpscale", "upscale_method", previous.upscaleMethods).sorted(),
            textEncoders = field("LTXAVTextEncoderLoader", "text_encoder", previous.textEncoders).sorted(),
            // Node-specific in the full fetch too, and kept in server order there
            latentUpscaleModels = field("LatentUpscaleModelLoader", "model_name", previous.latentUpscaleModels),
            samplers = field("KSampler", "sampler_name", previous.samplers).sorted(),
            schedulers = field("KSampler", "scheduler", previous.schedulers).sorted(),
            isLoaded = true,
            isLoading = false,
            lastError = null
        )
    }

    /** Options of one input of one node, or null when the node or the field is absent. */
    internal fun options(nodeAnswer: JSONObject?, nodeClass: String, fieldName: String): List<String>? {
        val inputs = inputsOf(nodeAnswer, nodeClass) ?: return null
        for (section in listOf("required", "optional")) {
            val spec = inputs.optJSONObject(section)?.optJSONArray(fieldName) ?: continue
            return optionsOfSpec(spec)
        }
        return null
    }

    /** Options of every input whose name starts with [prefix], or null when the node is absent. */
    internal fun optionsWithPrefix(nodeAnswer: JSONObject?, nodeClass: String, prefix: String): List<String>? {
        val inputs = inputsOf(nodeAnswer, nodeClass) ?: return null
        val all = mutableListOf<String>()
        for (section in listOf("required", "optional")) {
            val fields = inputs.optJSONObject(section) ?: continue
            for (name in fields.keys()) {
                if (!name.startsWith(prefix)) continue
                fields.optJSONArray(name)?.let { spec -> optionsOfSpec(spec)?.let(all::addAll) }
            }
        }
        return all
    }

    private fun inputsOf(nodeAnswer: JSONObject?, nodeClass: String): JSONObject? =
        nodeAnswer?.optJSONObject(nodeClass)?.optJSONObject("input")

    /**
     * The options of an input spec, mirroring NodeTypeRegistry: either the options themselves as
     * the type ([[options...], {config}]) or the newer COMBO form (["COMBO", {options: [...]}]).
     * Null when the spec declares no options.
     */
    private fun optionsOfSpec(spec: JSONArray): List<String>? {
        val first = spec.opt(0)
        val optionsArray = when {
            first is JSONArray -> first
            first == "COMBO" -> spec.optJSONObject(1)?.optJSONArray("options")
            else -> null
        } ?: return null
        return (0 until optionsArray.length()).map { optionsArray.opt(it).toString() }
    }

    /**
     * Run [attempt] until it succeeds, up to [attempts] times with growing pauses between tries.
     * Returns the first success, or null when every attempt failed.
     */
    suspend fun <T> withRetries(
        attempts: Int = 3,
        pausesMs: List<Long> = listOf(1_000L, 3_000L),
        sleep: suspend (Long) -> Unit = { delay(it) },
        attempt: suspend (Int) -> T?
    ): T? {
        for (index in 0 until attempts) {
            attempt(index)?.let { return it }
            if (index < attempts - 1) sleep(pausesMs.getOrElse(index) { pausesMs.lastOrNull() ?: 0L })
        }
        return null
    }
}
