package com.battlesbudz.llamabrospike

import android.content.Context
import com.k2fsa.sherpa.onnx.*
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Ears: VoxNexus-ASR-en-24M-v1 int8 ONNX via sherpa-onnx + Silero VAD.
 * Weights are gated (Community License 1.0): Battles accepts once in the
 * browser, the app grabs his token from the clipboard on return, downloads
 * with it, and never asks again. Token stays on this phone, sent only to
 * huggingface.co.
 */
object Ears {
    const val LABEL = "VoxNexus-ASR-en-24M-v1 int8 (24M streaming Zipformer2)"
    const val REPO = "voxnexusai/VoxNexus-ASR-en-24M-v1"
    const val LICENSE_URL = "https://huggingface.co/voxnexusai/VoxNexus-ASR-en-24M-v1"
    const val TOKEN_URL = "https://huggingface.co/settings/tokens/new?tokenType=read&tokenName=llama-bro-spike"
    val FILES = listOf("encoder.onnx", "decoder.onnx", "joiner.onnx", "tokens.txt")
    private fun marker(ctx: Context) = File(Store.earsDir(ctx), "ears-model.txt")
    fun installed(ctx: Context): Boolean =
        marker(ctx).let { it.exists() && it.readText().contains("voxnexus") } &&
            (FILES + "silero_vad.onnx").all { File(Store.earsDir(ctx), it).let { f -> f.exists() && f.length() > 100 } }
    fun markInstalled(ctx: Context) { marker(ctx).writeText("voxnexus-en-24M\n$LABEL\n") }

    /** Ask HF (with token) where the int8 transducer files live; no guessed paths. */
    fun discoverRemote(token: String): List<Pair<String, String>> {
        val conn = URL("https://huggingface.co/api/models/$REPO/tree/main?recursive=true")
            .openConnection() as HttpURLConnection
        conn.setRequestProperty("Authorization", "Bearer $token")
        conn.connectTimeout = 30_000; conn.readTimeout = 30_000
        if (conn.responseCode !in 200..299) {
            val c = conn.responseCode; conn.disconnect()
            throw IllegalStateException("Hugging Face said HTTP $c listing VoxNexus files" +
                if (c == 401 || c == 403) " — license not accepted yet, or token wrong" else "")
        }
        val paths = JSONArray(conn.inputStream.bufferedReader().readText())
        conn.disconnect()
        val all = (0 until paths.length()).map { paths.getJSONObject(it).optString("path") }
        fun pick(name: String): String {
            val cands = all.filter { it.substringAfterLast('/') == name }
            return cands.firstOrNull { it.contains("int8") } ?: cands.firstOrNull()
                ?: throw IllegalStateException("VoxNexus repo has no $name (saw: ${all.take(20)})")
        }
        return FILES.map { name ->
            "https://huggingface.co/$REPO/resolve/main/" + pick(name) to name
        } + ("https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx" to "silero_vad.onnx")
    }

    fun recognizer(ctx: Context): OnlineRecognizer {
        val dir = Store.earsDir(ctx)
        val config = OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = File(dir, "encoder.onnx").absolutePath,
                    decoder = File(dir, "decoder.onnx").absolutePath,
                    joiner = File(dir, "joiner.onnx").absolutePath,
                ),
                tokens = File(dir, "tokens.txt").absolutePath,
                numThreads = 2,
                provider = "cpu",
                modelType = "zipformer2",
            ),
            endpointConfig = EndpointConfig(
                rule1 = EndpointRule(false, 2.4f, 0f),
                rule2 = EndpointRule(true, 1.2f, 0f),
                rule3 = EndpointRule(false, 0f, 20f),
            ),
            enableEndpoint = true,
            decodingMethod = "greedy_search",
        )
        return OnlineRecognizer(null, config)
    }

    fun vad(ctx: Context): Vad {
        val config = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = File(Store.earsDir(ctx), "silero_vad.onnx").absolutePath,
                threshold = 0.5f,
                minSilenceDuration = 0.5f,
                minSpeechDuration = 0.25f,
                windowSize = 512,
                maxSpeechDuration = 20f,
            ),
            sampleRate = 16000,
            numThreads = 1,
            provider = "cpu",
        )
        return Vad(null, config)
    }

    fun decodeSegment(rec: OnlineRecognizer, samples: FloatArray): String {
        val stream = rec.createStream()
        try {
            stream.acceptWaveform(samples, 16000)
            stream.acceptWaveform(FloatArray(16000 / 2), 16000)
            stream.inputFinished()
            while (rec.isReady(stream)) rec.decode(stream)
            return rec.getResult(stream).text.trim()
        } finally { stream.release() }
    }
}
