# Android wake-word plan

## Target behavior

JARVIS should be callable with a phrase such as **"Hey JARVIS"** while the phone is locked, the screen is off, or Bluetooth earphones are connected.

This is a target behavior, not a feature that is active yet.

## Device to validate

- Huawei Y9 2019 (JKM-LX1)
- Android 9.1 / EMUI 9.1
- HiSilicon Kirin 710
- 8 GB RAM

The device's supported CPU ABI, microphone routing, Bluetooth behavior, and background-process policy must be checked on the actual phone before choosing final binaries or claiming compatibility.

## Proposed wake-word engine

Evaluate **sherpa-onnx Keyword Spotting (KWS)** first. Its upstream project documents local keyword spotting, Android support, and a dedicated Android KWS sample. It offers Kotlin/Java APIs, so it is a plausible fit for this native Kotlin application.

References:
- https://github.com/k2-fsa/sherpa-onnx
- https://github.com/k2-fsa/sherpa-onnx/tree/master/android
- https://k2-fsa.github.io/sherpa/onnx/android/index.html

The exact model and phrase configuration are not selected yet. "Hey JARVIS" must be tested with French pronunciation, background noise, and the phone's built-in and Bluetooth microphones.

## Planned runtime

1. The user explicitly enables voice wake-up in JARVIS.
2. Android requests microphone permission.
3. JARVIS starts a visible foreground service with a persistent notification.
4. A lightweight on-device KWS model listens for the wake phrase.
5. When detected, the service opens the conversation flow and plays: "Oui, je suis là. Que puis-je faire pour toi ?"
6. The full AI engine starts only after wake-up; it can then use the user's selected local or connected mode.
7. The user can stop listening at any time from the app or notification.

## Privacy and safety requirements

- Wake-word detection must run on-device.
- No audio is uploaded for wake-word detection.
- No continuous audio recording is saved by default.
- The microphone must have a clear user-controlled on/off state.
- A persistent notification must indicate when wake-up listening is active.
- If the detector or microphone fails, JARVIS must show an honest error instead of claiming to be listening.
- No phone action may be executed solely because a wake phrase was detected.

## Android and Huawei constraints

- Use a foreground service for the long-running microphone task; do not rely on a hidden background service.
- Request microphone permission at runtime and start listening only after the user enables it.
- Test lock-screen operation, screen-off operation, reboot behavior, battery optimization, and Huawei EMUI background restrictions.
- Test Bluetooth earphones separately: Android audio input routing depends on the headset and its microphone support. Do not assume that every earphone routes the microphone to the phone app.
- Newer Android versions have additional foreground-service and notification requirements; keep those requirements separate from the Android 9.1 device test.

## Validation checklist

- [ ] Confirm CPU ABI on the Huawei.
- [ ] Build and run the upstream Android KWS sample on the phone.
- [ ] Test "Hey JARVIS" in quiet and noisy environments.
- [ ] Measure false activations and missed detections.
- [ ] Measure RAM, CPU, temperature, and battery drain over 1 hour and overnight.
- [ ] Test with wired and Bluetooth earphones, including microphone routing.
- [ ] Test with screen off and phone locked.
- [ ] Test after Android reclaims the process and after reboot.
- [ ] Only then integrate the selected model into the JARVIS app.

## Current implementation status

- Added the Kotlin detector interface as an integration boundary.
- The actual KWS engine, microphone capture, foreground service, notification, and spoken reply are **not implemented yet**.
- No always-listening behavior is active in the current app.
