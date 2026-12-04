package com.jarvis.assistant.voice.asr

import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File

/** Configuration for shaojieli/sherpa-onnx-streaming-zipformer-fr-2023-04-14. */
object SherpaFrenchModelConfig {
    fun fromDirectory(directory: File): OnlineRecognizerConfig {
        val encoder = File(directory, "encoder-epoch-29-avg-9-with-averaged-model.int8.onnx")
        val decoder = File(directory, "decoder-epoch-29-avg-9-with-averaged-model.onnx")
        val joiner = File(directory, "joiner-epoch-29-avg-9-with-averaged-model.onnx")
        val tokens = File(directory, "tokens.txt")
        listOf(encoder, decoder, joiner, tokens).forEach {
            require(it.isFile && it.length() > 0L) { "Fichier Sherpa manquant : ${it.name}" }
        }
        return OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = encoder.absolutePath,
                    decoder = decoder.absolutePath,
                    joiner = joiner.absolutePath,
                ),
                tokens = tokens.absolutePath,
                numThreads = 2,
                provider = "cpu",
                modelType = "zipformer",
            ),
            endpointConfig = EndpointConfig(
                rule1 = EndpointRule(false, 2.4f, 0.0f),
                rule2 = EndpointRule(true, 1.4f, 0.0f),
                rule3 = EndpointRule(false, 0.0f, 20.0f),
            ),
            enableEndpoint = true,
            decodingMethod = "greedy_search",
        )
    }
}
