package com.battlesbudz.llamabrospike

import android.content.Context
import com.k2fsa.sherpa.onnx.*
import java.io.File

/**
 * Ears STAND-IN: sherpa-onnx streaming Zipformer English 20M (int8), Apache-2.0,
 * public download, no account/token. VoxNexus-24M weights are gated behind a
 * Hugging Face click-through + token, so VoxNexus itself is NOT tested by this
 * spike; this same-class streaming Zipformer keeps the ears test meaningful.
 */
object Ears {
    const val LABEL = "sherpa-onnx streaming Zipformer EN 20M int8 (Apache-2.0 stand-in; VoxNexus gated/untested)"
    val FILES = listOf("encoder.onnx", "decoder.onnx", "joiner.onnx", "tokens.txt")
    private const val BASE = "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-en-20M-2023-02-17/resolve/main/"
    val REMOTE = listOf(
        BASE + "encoder-epoch-99-avg-1.int8.onnx" to "encoder.onnx",
        BASE + "decoder-epoch-99-avg-1.int8.onnx" to "decoder.onnx",
        BASE + "joiner-epoch-99-avg-1.int8.onnx" to "joiner.onnx",
        BASE + "tokens.txt" to "tokens.txt",
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx" to "silero_vad.onnx",
    )
    private fun marker(ctx: Context) = File(Store.earsDir(ctx), "ears-model.txt")
    fun installed(ctx: Context): Boolean =
        marker(ctx).let { it.exists() && it.readText().contains("zipformer-en-20M") } &&
            (FILES + "silero_vad.onnx").all { File(Store.earsDir(ctx), it).let { f -> f.exists() && f.length() > 100 } }
    fun markInstalled(ctx: Context) { marker(ctx).writeText("zipformer-en-20M\n$LABEL\n") }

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
                modelType = "zipformer",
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
