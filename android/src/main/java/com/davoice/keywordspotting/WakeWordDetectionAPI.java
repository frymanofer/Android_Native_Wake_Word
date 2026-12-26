package com.davoice.keywordspotting;

import android.content.Context;
import android.util.Log;
import org.json.JSONObject;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.util.Iterator;

import com.davoice.keywordsdetection.keywordslibrary.KeyWordsDetection;
import com.davoice.keywordsdetection.keywordslibrary.LicenseInfo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import ai.onnxruntime.OrtException;

/**
 * WakeWordDetectionAPI
 *
 * A lightweight, native (non-React) manager for multiple KeyWordsDetection instances,
 * addressed by string IDs. Each instance can be single-model or multi-model.
 *
 * Thread-safety: public mutating methods synchronize on the per-instance object
 * and the manager keeps instances in a ConcurrentHashMap.
 */
public class WakeWordDetectionAPI {

    private static final String TAG = "WakeWordDetectionAPI";

    /** Listener for keyword detections (fired when detected==true). */
    public interface OnKeywordDetectionListener {
        /**
         * Called when a keyword is detected.
         * NOTE: This may run on a non-UI thread. If updating UI, post to the main thread.
         *
         * @param instanceId The instance that detected the phrase.
         * @param phrase     The detected phrase/model identifier (same as modelName from the callback).
         */
        void onKeywordDetected(@NonNull String instanceId, @NonNull String phrase);
    }

    /** Convenient configuration for building multi-model instances. */
    public static final class InstanceConfig {
        public final String modelName;          // path/identifier of the model (e.g., "hey_lookdeep.dm")
        public final float  threshold;          // 0..1
        public final int    bufferCnt;          // frames to aggregate pre/post
        public final boolean sticky;            // not used by KeyWordsDetection constructor; kept for parity
        public final long   msBetweenCallbacks; // debounce between callbacks per model

        public InstanceConfig(@NonNull String modelName,
                              float threshold,
                              int bufferCnt,
                              boolean sticky,
                              long msBetweenCallbacks) {
            this.modelName = modelName;
            this.threshold = threshold;
            this.bufferCnt = bufferCnt;
            this.sticky = sticky;
            this.msBetweenCallbacks = msBetweenCallbacks;
        }
    }
    
    public @NonNull String setKeywordDetectionLicensesJsonWithReport(@NonNull String instanceId,
                                                                    @NonNull String licensesJson) {
        KeyWordsDetection detector = requireInstance(instanceId);
        synchronized (detector) {
            JSONObject out = new JSONObject();
            try {
                JSONObject root = new JSONObject(licensesJson);
                int v = root.optInt("v", 0);

                out.put("v", v);
                out.put("instanceId", instanceId);

                if (v != 1) {
                    out.put("okAll", false);
                    out.put("error", "unsupported_version");
                    return out.toString();
                }

                JSONObject licenses = root.getJSONObject("licenses");
                JSONObject modelsOut = new JSONObject();

                boolean okAll = true;
                Iterator<String> it = licenses.keys();
                while (it.hasNext()) {
                    String modelName = it.next();
                    String licenseKey = licenses.getString(modelName);

                    // IMPORTANT: change low-level to return LicenseInfo
                    LicenseInfo info = detector.setLicenseKeyPerModelInfo(modelName, licenseKey);

                    JSONObject mi = new JSONObject();
                    boolean valid = (info != null && info.valid);

                    mi.put("valid", valid);
                    mi.put("perpetual", info != null && info.perpetual);
                    mi.put("expMillis", info != null ? info.expMillis : 0L);
                    mi.put("fileBound", info != null && info.fileBound);
                    mi.put("reason", (info != null && info.reason != null) ? info.reason : "error");

                    okAll &= valid;
                }

                out.put("okAll", okAll);
                out.put("models", modelsOut);
                return out.toString();

            } catch (Exception e) {
                try {
                    out.put("okAll", false);
                    out.put("error", "parse_error");
                } catch (Exception ignored) {}
                return out.toString();
            }
        }
    }

    private final Context appContext;
    private final Map<String, KeyWordsDetection> instances = new ConcurrentHashMap<>();
    private volatile @Nullable OnKeywordDetectionListener globalListener;

    /**
     * @param context Any context; the ApplicationContext is retained internally.
     */
    public WakeWordDetectionAPI(@NonNull Context context) {
        this.appContext = context.getApplicationContext();
    }

    /** Optional: Set one global listener to receive detection events from ALL instances. */
    public void setOnKeywordDetectionListener(@Nullable OnKeywordDetectionListener listener) {
        this.globalListener = listener;
    }

    /** Returns true if an instance with the given ID exists. */
    public boolean hasInstance(@NonNull String instanceId) {
        return instances.containsKey(instanceId);
    }

    /** Returns an immutable snapshot of current instance IDs. */
    @NonNull
    public List<String> listInstanceIds() {
        return Collections.unmodifiableList(new ArrayList<>(instances.keySet()));
    }

    /**
     * Create a SINGLE-model instance.
     *
     * @throws IllegalStateException if instanceId already exists
     * @throws Exception             if underlying creation/initialize fails
     */
    public void createInstance(@NonNull String instanceId,
                               @NonNull String modelName,
                               float threshold,
                               int bufferCnt) throws Exception {
        if (instances.containsKey(instanceId)) {
            throw new IllegalStateException("Instance already exists: " + instanceId);
        }

        

        /****
         * This is the signature for the constructor.
         * Single Model
        public KeyWordsDetection(Context context, String modelPath, float threshold, int buffer_cnt)
        throws OrtException, SecurityException {
            this(
                context,
                new String[]{modelPath},
                new float[]{threshold},
                new int[]{buffer_cnt},
                new long[]{2000L}
            );
        }
    
         * Multi Model
        // Constructor with multiple model paths
        public KeyWordsDetection(Context context, String[] modelPaths, float[] thresholds, int[] bufferCnts, long[] msBetweenCallback)
            throws OrtException, SecurityException {

        ****/

        KeyWordsDetection detector = new KeyWordsDetection(appContext, modelName, threshold, bufferCnt);
        // Bridge library callback -> API listener
        detector.initialize((detected, modelFromCallback) -> {
            if (detected) {
                OnKeywordDetectionListener l = globalListener;
                if (l != null) l.onKeywordDetected(instanceId, modelFromCallback);
            }
        });

        instances.put(instanceId, detector);
        Log.d(TAG, "Created single-model instance: " + instanceId + " (" + modelName + ")");
    }

    /**
     * Create a MULTI-model instance using parallel arrays.
     * All arrays must be the same length (>0).
     *
     * @throws IllegalArgumentException if array sizes mismatch or empty
     * @throws IllegalStateException    if instanceId already exists
     * @throws Exception                if underlying creation/initialize fails
     */
    public void createInstanceMulti(@NonNull String instanceId,
                                    @NonNull String[] modelPaths,
                                    @NonNull float[] thresholds,
                                    @NonNull int[] bufferCnts,
                                    @NonNull long[] msBetweenCallback) throws Exception {
        if (instances.containsKey(instanceId)) {
            throw new IllegalStateException("Instance already exists: " + instanceId);
        }
        int size = modelPaths.length;
        if (size == 0 ||
            thresholds.length != size ||
            bufferCnts.length != size ||
            msBetweenCallback.length != size) {
            throw new IllegalArgumentException("All input arrays must have the same non-zero length.");
        }
        KeyWordsDetection detector = new KeyWordsDetection(appContext, modelPaths, thresholds, bufferCnts, msBetweenCallback);
        detector.initialize((detected, modelFromCallback) -> {
            if (detected) {
                OnKeywordDetectionListener l = globalListener;
                if (l != null) l.onKeywordDetected(instanceId, modelFromCallback);
            }
        });

        instances.put(instanceId, detector);
        Log.d(TAG, "Created multi-model instance: " + instanceId + " (models=" + size + ")");
    }

    /**
     * Convenience: Create a MULTI-model instance from a list of {@link InstanceConfig}.
     */
    public void createInstanceMulti(@NonNull String instanceId,
                                    @NonNull List<InstanceConfig> configs) throws Exception {
        if (configs.isEmpty()) {
            throw new IllegalArgumentException("configs must not be empty");
        }
        String[] paths = new String[configs.size()];
        float[] thresholds = new float[configs.size()];
        int[] bufferCnts = new int[configs.size()];
        long[] msBetween = new long[configs.size()];
        for (int i = 0; i < configs.size(); i++) {
            InstanceConfig c = configs.get(i);
            paths[i] = c.modelName;
            thresholds[i] = c.threshold;
            bufferCnts[i] = c.bufferCnt;
            msBetween[i] = c.msBetweenCallbacks;
        }
        createInstanceMulti(instanceId, paths, thresholds, bufferCnts, msBetween);
    }

    /**
     * Replace (hot-swap) the model for an existing instance (single-model semantics).
     *
     * @throws IllegalStateException if the instance does not exist
     * @throws Exception             if underlying replace fails
     */
    public void replaceKeywordDetectionModel(@NonNull String instanceId,
                                             @NonNull String modelName,
                                             float threshold,
                                             int bufferCnt) throws Exception {
        KeyWordsDetection detector = requireInstance(instanceId);
        synchronized (detector) {
            detector.replaceKeywordDetectionModel(appContext, modelName, threshold, bufferCnt);
            Log.d(TAG, "Replaced model for instance " + instanceId + " -> " + modelName);
        }
    }

    /**
     * Set license key for an instance.
     *
     * @return true if licensed, false otherwise
     * @throws IllegalStateException if instance does not exist
     */
    public boolean setKeywordDetectionLicense(@NonNull String instanceId,
                                              @NonNull String licenseKey) {
        KeyWordsDetection detector = requireInstance(instanceId);
        synchronized (detector) {
            boolean ok = detector.setLicenseKey(licenseKey);
            Log.d(TAG, "License for " + instanceId + ": " + (ok ? "Licensed" : "Not Licensed"));
            return ok;
        }
    }

    /**
     * Start foreground service for an instance (if your library exposes this).
     *
     * @throws IllegalStateException if instance does not exist
     */
    public void startForegroundService(@NonNull String instanceId) {
        KeyWordsDetection detector = requireInstance(instanceId);
        synchronized (detector) {
            detector.startForegroundService();
            Log.d(TAG, "startForegroundService: " + instanceId);
        }
    }

    /**
     * Stop foreground service for an instance.
     *
     * @throws IllegalStateException if instance does not exist
     */
    public void stopForegroundService(@NonNull String instanceId) {
        KeyWordsDetection detector = requireInstance(instanceId);
        synchronized (detector) {
            detector.stopForegroundService();
            Log.d(TAG, "stopForegroundService: " + instanceId);
        }
    }

    /**
     * Start keyword detection with a threshold override.
     *
     * @throws IllegalStateException if instance does not exist
     * @throws OrtException          if thrown by underlying ORT calls
     */
    public void startKeywordDetection(@NonNull String instanceId, float threshold) throws OrtException {
        KeyWordsDetection detector = requireInstance(instanceId);
        synchronized (detector) {
            detector.startListening(threshold);
            Log.d(TAG, "Started detection: " + instanceId + " (threshold=" + threshold + ")");
        }
    }

    /**
     * Stop keyword detection.
     *
     * @throws IllegalStateException if instance does not exist
     */
    public void stopKeywordDetection(@NonNull String instanceId) {
        KeyWordsDetection detector = requireInstance(instanceId);
        synchronized (detector) {
            detector.stopListening();
            Log.d(TAG, "Stopped detection: " + instanceId);
        }
    }

    // ===================== Your own audio (your app owns the microphone) =====================
    // Audio: 16 kHz, mono, 16-bit PCM (short[]), any chunk size. These calls never open the
    // microphone and cannot run while startKeywordDetection() is running on the same instance.
    // See EXTERNAL_AUDIO_API.md.

    /**
     * Optional one-time warm-up of the own-audio calls (loads and warms up the models, ~0.3 s).
     * Without it, the first own-audio call does it.
     */
    public boolean warmUpExternalAudio(@NonNull String instanceId) {
        KeyWordsDetection detector = requireInstance(instanceId);
        synchronized (detector) {
            return detector.warmUpExternalAudio();
        }
    }

    /**
     * Checks one clip, typically ~2 s that may contain the wake word. Synchronous (call it off the
     * UI thread); the detection listener is NOT called -- read the result. Calls are independent.
     *
     * @throws IllegalStateException if instance does not exist
     */
    @NonNull
    public KeyWordsDetection.ExternalDetectionResult detectOnce(@NonNull String instanceId,
                                                                @NonNull short[] pcm, int length) {
        KeyWordsDetection detector = requireInstance(instanceId);
        synchronized (detector) {
            return detector.detectOnce(pcm, length);
        }
    }

    /**
     * Starts detection on audio you push with {@link #pushAudio}. Detections arrive on the
     * listener, on the thread that called pushAudio(). With useVadGate the wake word models run
     * only while voice activity is detected (much less CPU in silence).
     *
     * @return false if it could not start (not licensed, microphone detection running, ...)
     * @throws IllegalStateException if instance does not exist
     */
    public boolean startKeywordDetectionExternal(@NonNull String instanceId, boolean useVadGate) {
        KeyWordsDetection detector = requireInstance(instanceId);
        synchronized (detector) {
            boolean ok = detector.startExternalStreaming(useVadGate);
            Log.d(TAG, "Started own-audio detection: " + instanceId + " (VAD gate " + useVadGate
                    + (useVadGate ? ", active " + detector.isExternalVadGateActive() : "") + ", ok " + ok + ")");
            return ok;
        }
    }

    /**
     * Pushes 16 kHz mono PCM16 audio (any length; partial 80 ms frames are kept for the next call).
     * Runs the models on the calling thread: use a worker thread.
     *
     * @throws IllegalStateException if instance does not exist
     */
    public void pushAudio(@NonNull String instanceId, @NonNull short[] pcm, int length) {
        KeyWordsDetection detector = requireInstance(instanceId);
        synchronized (detector) {
            detector.pushAudio(pcm, length);
        }
    }

    /**
     * Stops own-audio detection (later pushAudio() calls are ignored).
     *
     * @throws IllegalStateException if instance does not exist
     */
    public void stopKeywordDetectionExternal(@NonNull String instanceId) {
        KeyWordsDetection detector = requireInstance(instanceId);
        synchronized (detector) {
            detector.stopExternalStreaming();
            Log.d(TAG, "Stopped own-audio detection: " + instanceId);
        }
    }

    /**
     * VAD gate of own-audio detection (defaults 0.4 / 1250 ms / 960 ms, as the microphone mode).
     *
     * @param speechThreshold voice probability that counts as speech (lower it for quiet input)
     * @param hangoverMs      how long the wake word models keep running after the last speech
     * @param preRollMs       audio from before the speech onset processed when the gate opens
     */
    public void setExternalVadGate(@NonNull String instanceId, float speechThreshold, int hangoverMs, int preRollMs) {
        KeyWordsDetection detector = requireInstance(instanceId);
        synchronized (detector) {
            detector.setExternalVadGate(speechThreshold, hangoverMs, preRollMs);
        }
    }

    /**
     * True while the VAD gate of own-audio streaming is working. False when streaming is not running,
     * was started without the gate, or the VAD model (from layer1.dm) is missing; then every frame is scored.
     *
     * @throws IllegalStateException if instance does not exist
     */
    public boolean isExternalVadGateActive(@NonNull String instanceId) {
        return requireInstance(instanceId).isExternalVadGateActive();
    }

    /**
     * True between startKeywordDetectionExternal() and stopKeywordDetectionExternal().
     *
     * @throws IllegalStateException if instance does not exist
     */
    public boolean isKeywordDetectionExternalRunning(@NonNull String instanceId) {
        return requireInstance(instanceId).isExternalStreaming();
    }

    /**
     * Silence appended after the clip in detectOnce(), so a wake word that ends right at the end of
     * the clip still gets its frames. 0..3000 ms, default 1000.
     *
     * @throws IllegalStateException if instance does not exist
     */
    public void setExternalOneShotTailPadMs(@NonNull String instanceId, int ms) {
        KeyWordsDetection detector = requireInstance(instanceId);
        synchronized (detector) {
            detector.setExternalOneShotTailPadMs(ms);
        }
    }

    // ---- Detection settings (2026-12-26). Change them while the instance is not listening or streaming. ----

    /** Recovery next to exact digital silence (noise suppression, a gated or muted microphone). Default true;
     *  false gives exactly the earlier scores. */
    public void setNSRecover(@NonNull String instanceId, boolean enabled) {
        requireInstance(instanceId).setNSRecover(enabled);
    }

    public boolean getNSRecover(@NonNull String instanceId) {
        return requireInstance(instanceId).getNSRecover();
    }

    /** "LOW_CPU_DETECTION" (default), "BALANCED_CPU_DETECTION", "DEEPER_DETECTION" or "DEEPEST_DETECTION":
     *  deeper modes find more wake words at about 2x / 4x / 8x the CPU. Returns false while running. */
    public boolean setDetectionMode(@NonNull String instanceId, @NonNull String mode) {
        KeyWordsDetection detector = requireInstance(instanceId);
        synchronized (detector) {
            return detector.setDetectionMode(mode);
        }
    }

    public @NonNull String getDetectionMode(@NonNull String instanceId) {
        return requireInstance(instanceId).getDetectionMode().name();
    }

    /** VAD gate when speech starts after a quiet period: "GATE_RESET" (default), "GATE_HANGOVER_WINDOW" or
     *  "GATE_KEEP_HISTORY". Returns false while running. */
    public boolean setVadGateMode(@NonNull String instanceId, @NonNull String mode) {
        KeyWordsDetection detector = requireInstance(instanceId);
        synchronized (detector) {
            return detector.setVadGateMode(mode);
        }
    }

    public @NonNull String getVadGateMode(@NonNull String instanceId) {
        return requireInstance(instanceId).getVadGateMode().name();
    }

    /** How much audio the loaded model looks at, in ms. */
    public int getModelWindowMs(@NonNull String instanceId) {
        return requireInstance(instanceId).getModelWindowMs();
    }

    /** 0 (default) = the required predictions in a row; ms > 0 = within ms of each other (0..5000). Use with
     *  LOW_CPU / BALANCED detection modes only. Returns false while running. */
    public boolean setBufferCountWindowMs(@NonNull String instanceId, int ms) {
        KeyWordsDetection detector = requireInstance(instanceId);
        synchronized (detector) {
            return detector.setBufferCountWindowMs(ms);
        }
    }

    public int getBufferCountWindowMs(@NonNull String instanceId) {
        return requireInstance(instanceId).getBufferCountWindowMs();
    }

    /**
     * Fetch the internal recording WAV path/string for an instance.
     *
     * @return recording WAV string (implementation-defined by your library)
     * @throws IllegalStateException if instance does not exist
     */
    @NonNull
    public String getRecordingWav(@NonNull String instanceId) throws Exception {
        KeyWordsDetection detector = requireInstance(instanceId);
        synchronized (detector) {
            return detector.getRecordingWav();
        }
    }

    /**
     * Turns saving the audio that triggered each detection (a WAV file per detection,
     * returned by getRecordingWav()) on or off. On by default. Can be called at any time,
     * before or after startKeywordDetection; takes effect immediately. Files already saved are kept.
     */
    public void setDetectionAudioRecording(@NonNull String instanceId, boolean enabled) {
        KeyWordsDetection detector = requireInstance(instanceId);
        detector.setDetectionAudioRecording(enabled);
    }

    /** Returns true if the detection audio is being saved (see setDetectionAudioRecording). */
    public boolean isDetectionAudioRecordingEnabled(@NonNull String instanceId) {
        KeyWordsDetection detector = requireInstance(instanceId);
        return detector.isDetectionAudioRecordingEnabled();
    }

    /**
     * Destroy an instance: stops microphone and own-audio detection and releases its models.
     *
     * @throws IllegalStateException if instance does not exist
     */
    public void destroyInstance(@NonNull String instanceId) {
        KeyWordsDetection detector = instances.remove(instanceId);
        if (detector == null) {
            throw new IllegalStateException("No instance found with ID: " + instanceId);
        }
        synchronized (detector) {
            try {
                detector.close();   // also stops listening and own-audio streaming
            } catch (Throwable t) {
                Log.w(TAG, "destroyInstance(" + instanceId + "): " + t.getMessage());
            }
        }
        Log.d(TAG, "Destroyed instance: " + instanceId);
    }

    /** Destroy all instances (best-effort). */
    public void destroyAll() {
        for (String id : new ArrayList<>(instances.keySet())) {
            try {
                destroyInstance(id);
            } catch (Throwable t) {
                Log.w(TAG, "destroyAll() failed for " + id + ": " + t.getMessage());
            }
        }
    }

    // --------------------------
    // Internal helpers
    // --------------------------
    private KeyWordsDetection requireInstance(@NonNull String instanceId) {
        KeyWordsDetection d = instances.get(instanceId);
        if (d == null) {
            throw new IllegalStateException("Instance not found: " + instanceId);
        }
        return d;
    }
}

/*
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
        "hey_lookdeep.dm", // change to the dm file you got from davoice
        0.99f, // Threshold
        4,     // Buffer_cnt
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
*/
