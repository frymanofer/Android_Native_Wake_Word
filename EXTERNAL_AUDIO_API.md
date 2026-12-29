# Wake word on audio your app already captures (no microphone access)

If your app already records the microphone, you can pass the audio you have to `WakeWordDetectionAPI`.
These calls **never open the microphone**. Your app keeps full control of the audio.

**Audio format:** 16 kHz, mono, 16-bit PCM, as `short[]`. Any block size works: 512, 1280, 4096 samples,
or a different size on every call.

There are two ways to use it:

| Mode | Use it when | Calls | Result |
|---|---|---|---|
| **Streaming** | You want continuous wake word detection on your audio stream | `startKeywordDetectionExternal(id, useVadGate)`, then `pushAudio(id, pcm, length)` for every block, then `stopKeywordDetectionExternal(id)` | Your detection listener |
| **One-shot** | You already have a ~2 s clip that may contain the wake word | `detectOnce(id, pcm, length)` | Returned by the call |

## 1. Add the library to your app

1. Copy these from this repo into your project:
   - `android/libs/` (a local Maven repository with the `com.davoice:keyworddetection:1.0.0` AAR) to
     `app/libs/`.
   - `android/src/main/java/com/davoice/keywordspotting/WakeWordDetectionAPI.java` to
     `app/src/main/java/com/davoice/keywordspotting/`.
2. In `app/build.gradle`:
   ```gradle
   repositories {
       maven { url "$projectDir/libs" }
   }
   dependencies {
       implementation 'com.davoice:keyworddetection:1.0.0'
       implementation 'androidx.core:core:1.12.0'
       implementation 'androidx.annotation:annotation:1.7.0'
   }
   ```
3. Put these files in `app/src/main/assets/`:
   - your wake word model from DaVoice, for example `hey_assistant.dm`;
   - `layer1.dm` from `android/src/main/assets/` in this repo. It holds the shared audio front-end and the
     voice-activity (VAD) model. Keep the file name `layer1.dm`. Every DaVoice wake word model uses this same
     file, so you don't need a version that matches your model.
4. If your release build uses R8 / ProGuard, add to `proguard-rules.pro`:
   ```
   -keep class com.davoice.** { *; }
   -keep class ai.onnxruntime.** { *; }
   ```

The library needs Android 6.0 (API 23) or newer on arm64-v8a devices. For 32-bit (armeabi-v7a) devices, use the smaller
library in `android_min_footprint`: see [32-bit Android devices](README.md#32-bit-android-devices).

## 2. Create the instance and set the license

```java
WakeWordDetectionAPI api = new WakeWordDetectionAPI(context);

api.setOnKeywordDetectionListener((instanceId, modelName) -> {
    // Called on the thread that called pushAudio(). Post to the main thread for UI work.
    onWakeWord(modelName);
});

List<WakeWordDetectionAPI.InstanceConfig> models = new ArrayList<>();
models.add(new WakeWordDetectionAPI.InstanceConfig(
        "hey_assistant.dm", // your model (asset name or absolute path)
        0.9f,               // threshold: use the value DaVoice gave you with the model
        2,                  // consecutive 80 ms frames that must pass the threshold
        false,              // not used
        1000L));            // minimum time between two detections of the same model
api.createInstanceMulti("main", models);   // throws Exception if a model can't be loaded

if (!api.setKeywordDetectionLicense("main", DAVOICE_LICENSE_KEY)) {
    // not licensed: the calls below return an error / false
}

api.warmUpExternalAudio("main");   // optional, once, off the UI thread (~0.3 s); otherwise the first call does it
```

## 3a. Streaming

```java
api.startKeywordDetectionExternal("main", /* useVadGate = */ true);   // returns false if it could not start

// Your capture loop, on a background thread:
short[] block = new short[4096];
while (capturing) {
    int n = audioRecord.read(block, 0, block.length);   // or however you receive your audio
    if (n > 0) api.pushAudio("main", block, n);          // detections -> your listener
}

api.stopKeywordDetectionExternal("main");
```

- **Block size.** Any size works. The detector works on 80 ms frames (1280 samples) and keeps the
  remainder for the next call. A 4096-sample block is 3.2 frames.
- **The buffer is copied.** You can reuse or overwrite your buffer as soon as `pushAudio()` returns.
- **Blocking call.** `pushAudio()` runs the models on the calling thread: about 3–5 ms of CPU per 80 ms
  of audio, so 10–20 ms for a 4096-sample block, and up to about 60 ms when the VAD gate opens. Call it
  from your capture thread or a worker thread, never the UI thread. If your capture callback must return
  at once, hand the blocks to a worker thread with a queue.
- **Audio as bytes.** If your audio arrives as little-endian `byte[]`, convert it first:
  ```java
  short[] pcm = new short[bytes.length / 2];
  ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm);
  ```
- **Pushing faster than real time.** It is fine to push buffered audio faster than real time. The minimum
  time between two detections is measured in audio, not on the wall clock.

**VAD gate (`useVadGate = true`).** A small voice-activity model checks every 80 ms frame, and the wake
word models run only while someone is speaking. This saves most of the CPU in silence.
- While no one speaks, the last second of audio is kept. When speech starts, that second is processed first,
  so the start of the wake word is not lost (with `GATE_KEEP_HISTORY`: the whole quiet gap up to the model's
  window, see "Detection settings").
- Settings: `api.setExternalVadGate("main", speechThreshold, hangoverMs, preRollMs)`. Defaults are
  0.4 / 1250 ms / 960 ms (since library 1.0.22). If your input level is low (very quiet speech may not open the gate), lower
  `speechThreshold`, for example to 0.3.
- `api.isExternalVadGateActive("main")` returns true while the gate is working. It needs `layer1.dm`; without
  it, every frame is scored.

## 3b. One-shot: check one clip

```java
import com.davoice.keywordsdetection.keywordslibrary.KeyWordsDetection;

// pcm: short[] of ~2 s, 16 kHz mono. Call it off the UI thread.
KeyWordsDetection.ExternalDetectionResult r = api.detectOnce("main", pcm, pcm.length);
if (r.error == null && r.detected) {
    // r.modelName, r.maxScore (0..1), r.detectedAtMs, r.processingMs
}
```

- **Listener not called.** Read the result instead.
- **Independent calls.** Each call starts from the same clean state.
- **Same rule as streaming.** Every position in the clip is checked: score ≥ threshold for the required
  number of consecutive frames.
- **Silence after the clip.** 1 s of silence is appended, so a wake word that ends right at the end of the
  clip still counts. Change it with `api.setExternalOneShotTailPadMs("main", ms)` (0–3000).
- **Speed.** About 110–180 ms per 2 s clip on a Galaxy S20 FE.

| Result field | Meaning |
|---|---|
| `detected` | `true` when a model passed its threshold for the required number of consecutive frames |
| `modelName` | The model that fired; if none fired, the model with the highest score |
| `maxScore` | That model's highest score in the clip |
| `detectedAtMs` | Position in the clip (ms) where the detection fired; `-1` if none |
| `processingMs` | Time the call took |
| `error` | `null` when the clip was processed; otherwise the reason it wasn't (not licensed, streaming running, …) |

## 4. Clean up

```java
api.destroyInstance("main");   // stops detection and releases the models
```

## Detection settings (microphone and own audio, library 1.0.23)

Change these while the detector is not listening (the mode setters return false while it runs). The defaults are the behaviour of earlier versions, except NS recovery, which is now on.

| Setting | Call | Default | What it does |
|---|---|---|---|
| NS recovery | `setNSRecover(id, bool)` / `getNSRecover(id)` | **on** | Recovers wake words next to exact digital silence (after noise suppression, a gated or muted microphone, zero padding). Off gives exactly the earlier scores. |
| Detection mode | `setDetectionMode(id, mode)` / `getDetectionMode(id)` | `LOW_CPU_DETECTION` | `BALANCED_CPU_DETECTION`, `DEEPER_DETECTION` and `DEEPEST_DETECTION` look closer for the wake word at about 2x / 4x / 8x the CPU (and fire falsely somewhat more often at the same threshold). |
| VAD gate mode | `setVadGateMode(id, mode)` / `getVadGateMode(id)` | `GATE_RESET` | What the voice gate does when speech starts after a quiet period: `GATE_RESET` (reset at gate open), `GATE_HANGOVER_WINDOW` (long hangover: the gate stays open for the model's window after speech) or `GATE_KEEP_HISTORY` (keep recent audio: the quiet period up to the model's window is added before scoring starts). With speaker verification on, the replayed audio is scored like today. |
| Model window | `getModelWindowMs(id)` | - | How much audio the loaded model looks at, in ms (read-only). |
| Buffer-count window | `setBufferCountWindowMs(id, ms)` / `getBufferCountWindowMs(id)` | 0 | 0 = the required number of predictions in a row. A value in ms (up to 5000) = the required number of predictions above the threshold within that time. Use it with `LOW_CPU_DETECTION` or `BALANCED_CPU_DETECTION` only. |

### Recommended for streaming with the VAD gate

If a wake word is sometimes missed when it comes right after a pause, or it passes the threshold on single
frames but not on two in a row, use these two settings (detection mode stays `LOW_CPU_DETECTION`):

```java
api.createInstanceMulti("main", models);
api.setKeywordDetectionLicense("main", DAVOICE_LICENSE_KEY);

api.setVadGateMode("main", "GATE_KEEP_HISTORY");   // keep the recent audio when speech starts again
api.setBufferCountWindowMs("main", 500);           // 2 passing predictions within 500 ms (instead of 2 in a row)
// NS recovery is on by default.

api.startKeywordDetectionExternal("main", /* useVadGate = */ true);
```

- Set them after creating the instance and before `startKeywordDetectionExternal()`; they return false while
  streaming runs (stop, change, start again).
- In our tests (threshold 0.99, 2 predictions, 4096-sample blocks; 24 takes of a two-word wake word plus 39
  clips that must not fire, and 83 minutes of noise and background speech): 23/24 with the defaults, 24/24
  with these settings, no false detections.
- CPU: the same per frame as the defaults. When the gate opens, the quiet audio before the speech (up to the
  model's window, 3 s for a 28-frame model) is processed in one batch: one `pushAudio()` call then takes about
  0.1–0.2 s longer.
- Keep the buffer-count window off (0) with `DEEPER_DETECTION` / `DEEPEST_DETECTION`.

## Rules

- On one instance, the own-audio calls and `startKeywordDetection()` (microphone mode) can't run at the
  same time. `startKeywordDetectionExternal()` returns false while the microphone mode runs.
- Don't call `detectOnce()` or `startKeywordDetectionExternal()` from inside the detection listener.
- `replaceKeywordDetectionModel()` stops own-audio streaming. Call `startKeywordDetectionExternal()` again
  after it.
- Not available with own audio: the speaker-verification gate, echo-cancellation routing and
  pause/unpause. They belong to the microphone mode.

## All own-audio calls (`WakeWordDetectionAPI`)

| Call | What it does |
|---|---|
| `warmUpExternalAudio(id)` | Optional one-time warm-up |
| `startKeywordDetectionExternal(id, useVadGate)` | Starts streaming detection; `false` if it could not start |
| `pushAudio(id, pcm, length)` | Passes one block of audio |
| `stopKeywordDetectionExternal(id)` | Stops streaming; later `pushAudio()` calls are ignored |
| `isKeywordDetectionExternalRunning(id)` | `true` while streaming |
| `setExternalVadGate(id, speechThreshold, hangoverMs, preRollMs)` | VAD gate settings |
| `isExternalVadGateActive(id)` | `true` while the VAD gate is working |
| `detectOnce(id, pcm, length)` | One-shot check of a clip |
| `setExternalOneShotTailPadMs(id, ms)` | Silence appended after a one-shot clip |
