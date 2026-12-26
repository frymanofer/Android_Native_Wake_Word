# WakeWordDetectionAPI Documentation

## Overview

USAGE GUIDE (mirrors your JS flow, but for a native Android app)

---------------------------------------
1) Initialize the API (keep one per process)
---------------------------------------
final WakeWordDetectionAPI api = new WakeWordDetectionAPI(appContext);

// Optional: register one global listener for ALL instances
api.setOnKeywordDetectionListener((instanceId, phrase) -> {
    // NOTE: This may be invoked on a background thread.
    // If you need to touch UI, post to the main thread.
    Log.d("KWDemo", "Detected on " + instanceId + ": " + phrase);
});

---------------------------------------
2) Build your instance configuration(s)
---------------------------------------
// Example: two models in ONE "multi_model_instance"
List<WakeWordDetectionAPI.InstanceConfig> configs = new ArrayList<>();
configs.add(new WakeWordDetectionAPI.InstanceConfig(
        "hey_lookdeep.dm",
        0.99f,
        4,
        false,     // sticky (kept for parity; the library constructor doesn't use it)
        1000L      // msBetweenCallbacks (debounce between repeated detections)
));
configs.add(new WakeWordDetectionAPI.InstanceConfig("need_help_now.dm", 0.99f, 4, false, 1000L));

---------------------------------------
3) Create the instance (multi-model or single-model)
---------------------------------------
// MULTI-model:
api.createInstanceMulti("multi_model_instance", configs);

// Or SINGLE-model:
api.createInstance("single_model_instance", "hey_lookdeep.dm", 0.99f, 4);

---------------------------------------
4) (Optional) Start a foreground service for the instance
---------------------------------------
api.startForegroundService("multi_model_instance");
// ... later you can stop it with:
api.stopForegroundService("multi_model_instance");

---------------------------------------
5) Set license before starting detection
---------------------------------------
boolean licensed = api.setKeywordDetectionLicense("multi_model_instance",
        "MTc1Nzg4MzYwMDAwMA==-lULiXsf2XwqYXN5iJ8XddZTWT/r0T14dWX6zhyWGGO4=");
if (!licensed) {
    // handle unlicensed state (disable start, show UI, etc.)
}

---------------------------------------
6) Start detection
---------------------------------------
api.startKeywordDetection("multi_model_instance", 0.99f);

---------------------------------------
7) Receive detections
---------------------------------------
Your global OnKeywordDetectionListener above will be called with:
    instanceId = "multi_model_instance"
    phrase     = model name that fired (e.g., "hey_lookdeep.dm")

---------------------------------------
8) (Optional) Access the recording WAV
---------------------------------------
String wavInfoOrPath = api.getRecordingWav("multi_model_instance");
Log.d("KWDemo", "recordingWav=" + wavInfoOrPath);

// The library saves the audio that triggered each detection (on by default).
// To stop saving it (any time after createInstance; files already saved are kept):
api.setDetectionAudioRecording("multi_model_instance", false);
boolean saving = api.isDetectionAudioRecordingEnabled("multi_model_instance"); // false

---------------------------------------
9) Stop detection
---------------------------------------
api.stopKeywordDetection("multi_model_instance");

---------------------------------------
10) Swap models at runtime (single-model semantics)
---------------------------------------
api.replaceKeywordDetectionModel("multi_model_instance",
        "another_model.dm",
        0.98f,
        4);

---------------------------------------
11) Destroy when done (or app shutdown)
---------------------------------------
api.destroyInstance("multi_model_instance");
// Or nuke everything:
api.destroyAll();

NOTES:
- The listener is GLOBAL for simplicity. You get the instanceId for routing.
  If you need per-instance listeners, you can easily extend this class to store
  a Map<instanceId, OnKeywordDetectionListener> in parallel.
- Callbacks may arrive on a background thread. Post to main if touching UI.
- The “sticky” flag in InstanceConfig is carried over from your TS interface for parity,
  but your current library constructor doesn’t consume it. If you need it, wire it into
  your library and add a corresponding parameter or setter.
- Threshold in startKeywordDetection(...) lets you override at runtime.
- Foreground service calls are pass-throughs to your library methods.

---

## Your own audio (no microphone)

If your app already captures the microphone, you can pass in the audio you already have. These calls never
open the microphone. Full guide, with setup and all calls: [EXTERNAL_AUDIO_API.md](EXTERNAL_AUDIO_API.md).

- **Audio format:** 16 kHz, mono, 16-bit PCM (`short[]`), in chunks of any size.
- **Where:** `WakeWordDetectionAPI` in the `android` module, with the AAR in `android/libs`.

Create the instance and set the license as usual. Then you have two options.

**One-shot: check one ~2 s clip** that may contain the wake word.

```java
api.warmUpExternalAudio("main");   // optional one-time warm-up (~0.3 s); otherwise the first call does it

// off the UI thread:
KeyWordsDetection.ExternalDetectionResult r = api.detectOnce("main", pcm, pcm.length);
if (r.error == null && r.detected) {
    // r.modelName, r.maxScore (0..1), r.detectedAtMs, r.processingMs
}
```

- The listener is **not** called; read the result instead.
- Every call is independent.
- About 110–180 ms per 2 s clip on a Galaxy S20 FE.

**Streaming:** continuous detection on your audio.

```java
api.startKeywordDetectionExternal("main", /* useVadGate = */ true);

// in your audio loop, on a worker thread:
api.pushAudio("main", buffer, samplesRead);   // detections -> the listener, on this thread

api.stopKeywordDetectionExternal("main");
```

- **VAD gate on:** the wake word models run only while someone is speaking, which saves a lot of CPU in
  silence. When speech starts, the second of audio before it is processed first, so the start of the wake
  word is not lost.
- **Gate settings:** `setExternalVadGate(id, speechThreshold, hangoverMs, preRollMs)`. Defaults are 0.4 /
  1250 / 960 (since library 1.0.22). Lower the threshold if your input is quiet.

Rules:
- The own-audio calls and `startKeywordDetection` (microphone) can't run at the same time on one instance.
- Don't call `detectOnce` or `startKeywordDetectionExternal` from inside the listener.
- Don't call `pushAudio` / `detectOnce` on the UI thread: they run the models on the calling thread.

---

## Detection settings (library 1.0.23)

Change these while the detector is not listening (the mode setters return false while it runs). The defaults are the behaviour of earlier versions, except NS recovery, which is now on.

| Setting | Call | Default | What it does |
|---|---|---|---|
| NS recovery | `setNSRecover(id, bool)` / `getNSRecover(id)` | **on** | Recovers wake words next to exact digital silence (after noise suppression, a gated or muted microphone, zero padding). Off gives exactly the earlier scores. |
| Detection mode | `setDetectionMode(id, mode)` / `getDetectionMode(id)` | `LOW_CPU_DETECTION` | `BALANCED_CPU_DETECTION`, `DEEPER_DETECTION` and `DEEPEST_DETECTION` look closer for the wake word at about 2x / 4x / 8x the CPU (and fire falsely somewhat more often at the same threshold). |
| VAD gate mode | `setVadGateMode(id, mode)` / `getVadGateMode(id)` | `GATE_RESET` | What the voice gate does when speech starts after a quiet period: `GATE_RESET` (reset at gate open), `GATE_HANGOVER_WINDOW` (long hangover: the gate stays open for the model's window after speech) or `GATE_KEEP_HISTORY` (keep recent audio: the quiet period up to the model's window is added before scoring starts). With speaker verification on, the replayed audio is scored like today. |
| Model window | `getModelWindowMs(id)` | - | How much audio the loaded model looks at, in ms (read-only). |
| Buffer-count window | `setBufferCountWindowMs(id, ms)` / `getBufferCountWindowMs(id)` | 0 | 0 = the required number of predictions in a row. A value in ms (up to 5000) = the required number of predictions above the threshold within that time. Use it with `LOW_CPU_DETECTION` or `BALANCED_CPU_DETECTION` only. |

Recommended settings for streaming your own audio with the VAD gate: see
[EXTERNAL_AUDIO_API.md](EXTERNAL_AUDIO_API.md#recommended-for-streaming-with-the-vad-gate).

## Dependencies
- `com.davoice.keywordsdetection.keywordslibrary.KeyWordsDetection`

---

## Notes
- Ensure that the required models and licenses are correctly configured for wake word, hotword, or phrase detection.
- Use proper error handling when interacting with the API methods.

