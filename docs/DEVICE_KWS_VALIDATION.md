# Device validation before integrating the wake-word engine

## Why this test comes first

The official sherpa-onnx Android KWS sample already includes its native runtime and demonstration models. Testing that sample on the target phone separates device compatibility problems from problems in the JARVIS application.

Official resources:
- KWS documentation: https://k2-fsa.github.io/sherpa/onnx/kws/index.html
- Android KWS APKs: https://k2-fsa.github.io/sherpa/onnx/kws/apk.html
- Android sample source: https://github.com/k2-fsa/sherpa-onnx/tree/master/android/SherpaOnnxKws

## Test on the Huawei Y9 2019

1. Open the official APK page above and choose the Android KWS demo APK.
2. Install it only if Android accepts the package and its source is trusted. Do not grant unrelated permissions.
3. Open the demo and grant microphone permission only when Android asks.
4. Start with one of the sample keywords already provided by the demo. Confirm that the app detects it in a quiet room.
5. Repeat at normal speaking distance, then with moderate background noise.
6. Repeat using the phone microphone, then Bluetooth earphones with a built-in microphone.
7. Record whether detection works with the screen on. Do not yet assume screen-off or background operation works.

Do not use this test app as a permanent always-listening service. It is only a compatibility check.

## Important language limitation

The currently documented sample models include English and Chinese options; that does not prove reliable French recognition. "Hey JARVIS" must be tested with the exact selected model and pronunciation. If the English model misses the phrase, we must choose or prepare a suitable model before integrating it.

## Information to report

- Did the APK install and open?
- Did the microphone permission prompt appear?
- Did a built-in sample keyword get detected?
- Did detection work through the Bluetooth earphone microphone?
- Did Android display any error?

Do not send audio recordings. A short written description of the result is enough.

## Integration gate

Only after the sample works on this phone should we add the sherpa-onnx native libraries, Kotlin API, model assets, microphone capture, and then a foreground service to JARVIS. Native libraries and model binaries must not be committed blindly or copied from an incompatible ABI.
