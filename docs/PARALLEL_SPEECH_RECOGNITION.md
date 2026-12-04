# JARVIS parallel speech recognition

## Goal
Feed one microphone capture stream to two offline recognizers in parallel, then reconcile their final French transcripts before sending one user turn to Qwen.

## Current implementation audit
- `VoiceSessionService` currently uses Vosk `SpeechService`, which owns microphone capture.
- The local conversation path currently sends Vosk's final text directly to Qwen.
- This means adding Whisper beside the current callback is not true parallel recognition: Whisper would not receive the same PCM samples.
- The current service therefore needs a shared PCM capture layer (Android `AudioRecord`) before either recognizer can run in parallel.

## Target pipeline
1. A single `AudioRecord` source captures mono PCM at 16 kHz.
2. Each PCM frame is copied to both recognizers:
   - sherpa-onnx streaming Zipformer French (primary low-latency partial transcript).
   - whisper.cpp (independent full-utterance verifier; Android upstream recommends tiny/base models).
3. Voice activity / endpoint detection closes the utterance once, not once per engine.
4. A transcript reconciler normalizes accents/punctuation and compares both hypotheses. It must not blindly pick the longer string. If they disagree on important words or neither is confident, ask the user to repeat rather than silently inventing a phrase.
5. Only one reconciled transcript is sent to Qwen.
6. TTS speaks the answer; the same capture pipeline restarts after speech ends.

## Wake phrase
Keep the existing lightweight wake-word path separate initially. Do not run two large ASR models continuously during standby.

## Device constraints
Target device is Android 8.1 / arm64-v8a / Kirin 710. Start with int8 sherpa Zipformer French and Whisper tiny; benchmark latency, RAM, temperature, battery and recognition accuracy on-device before enabling both engines by default. Keep a safe single-engine fallback if memory or latency limits are exceeded.

## Integration requirements
- Do not let Vosk `SpeechService` and a second recorder compete for the microphone.
- Add and test the sherpa-onnx Android Java/Kotlin runtime and download/install its French model assets.
- Integrate whisper.cpp through its Android JNI/CMake library and install/download its tiny French-capable model separately.
- Add deterministic utterance IDs and discard late results from previous turns.
- Stop/release both engines, AudioRecord and executors on sleep, service stop and destroy.
- Preserve Bluetooth SCO routing and validate AirPods input/output on the physical phone.

## Acceptance tests
- Both recognizers receive identical PCM frame counts for one utterance.
- French speech, soft speech, long phrases, noise and AirPods are tested.
- The app never sends two copies of one utterance to Qwen.
- The app never speaks a partial transcript as a final answer.
- Airplane-mode conversation works after both models are installed.
- If one engine fails, the other can still complete the turn and the UI reports degraded mode.
