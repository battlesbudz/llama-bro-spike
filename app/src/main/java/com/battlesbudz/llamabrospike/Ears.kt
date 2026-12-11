
package com.battlesbudz.llamabrospike

import android.content.Context
import com.k2fsa.sherpa.onnx.*
import java.io.File

/** VoxNexus-ASR-en-24M (int8 ONNX) via sherpa-onnx + Silero VAD. */
object Ears {
    val FILES = listOf("encoder.onnx", "decoder.onnx", "joiner.onnx", "tokens.txt")
    fun installed(ctx: Context): Boolean =
        FILES.all { File(Store.earsDir(ctx), it).let { f -> f.exists() && f.length() > 100 } } &&
            File(Store.earsDir(ctx), "silero_vad.onnx").exists()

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

    /** Decode one VAD segment (16 kHz float samples) to text. */
    fun decodeSegment(rec: OnlineRecognizer, samples: FloatArray): String {
        val stream = rec.createStream()
        try {
            stream.acceptWaveform(samples, 16000)
            stream.acceptWaveform(FloatArray(16000 / 2), 16000) // tail padding so endpoint flushes
            stream.inputFinished()
            while (rec.isReady(stream)) rec.decode(stream)
            return rec.getResult(stream).text.trim()
        } finally { stream.release() }
    }
}
