# Offline ASR model setup

JARVIS uses one microphone capture at 16 kHz mono PCM16 and feeds the same frames to both local engines.

## Sherpa-ONNX French streaming model

Model: `shaojieli/sherpa-onnx-streaming-zipformer-fr-2023-04-14`

Place these files in the app-private directory `files/sherpa-fr/`:

- `encoder-epoch-29-avg-9-with-averaged-model.int8.onnx`
- `decoder-epoch-29-avg-9-with-averaged-model.onnx`
- `joiner-epoch-29-avg-9-with-averaged-model.onnx`
- `tokens.txt`

## Whisper.cpp

Place the multilingual tiny model `ggml-tiny.bin` in app-private storage as `files/whisper-tiny.bin`.

Do not bundle these model files in the APK. They are large and must be installed separately. Both models are required for parallel verification; if either is missing, the dual-engine mode must report that it is not ready rather than silently claiming to use both.
