package ru.pilotguru.recorder;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.SystemClock;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

public final class RecordingHealthMonitor {

    private static final long STARTUP_GRACE_MS = 10000L;
    private static final long FRAME_TIMEOUT_MS = 3000L;
    private static final long VIDEO_TIMEOUT_MS = 15000L;
    private static final long SENSOR_TIMEOUT_MS = 3000L;

    private static final long MIN_STORAGE_BYTES =
            256L * 1024L * 1024L;

    private static final int LOW_BATTERY_PERCENT = 10;
    private static final float HIGH_BATTERY_TEMP_C = 45.0f;

    public enum State {
        IDLE,
        WAITING,
        READY,
        STARTING,
        RECORDING,
        WARNING,
        ERROR,
        STOPPING,
        SAVED
    }

    private final Context context;

    private State state = State.IDLE;

    private boolean monitoring = false;

    private File videoFile;
    private File storageDirectory;

    private long startTimeMs;
    private long lastCheckMs;

    private long lastFrameCount;
    private long lastSensorCount;
    private long lastVideoBytes;

    private long lastFrameProgressMs;
    private long lastSensorProgressMs;
    private long lastVideoProgressMs;

    private double actualFps;
    private double sensorSamplesPerSecond;

    private long freeStorageBytes;

    private int batteryPercent = -1;
    private float batteryTemperatureC = Float.NaN;

    private boolean charging;

    private boolean gpsValid;
    private boolean requiredSensorsReady;
    private boolean dataWriteError;

    private float gpsAccuracyM = Float.NaN;

    private boolean videoGrowthObserved;

    private final List<String> warnings =
            new ArrayList<>();

    public RecordingHealthMonitor(Context context) {

        this.context =
                context.getApplicationContext();
    }

    public synchronized void begin(
            File videoFile,
            File storageDirectory) {

        this.videoFile = videoFile;
        this.storageDirectory = storageDirectory;

        long now = SystemClock.elapsedRealtime();

        startTimeMs = now;
        lastCheckMs = now;

        lastFrameProgressMs = now;
        lastSensorProgressMs = now;
        lastVideoProgressMs = now;

        lastFrameCount = 0;
        lastSensorCount = 0;

        lastVideoBytes = videoFile != null
                ? videoFile.length() : 0;

        actualFps = 0;
        sensorSamplesPerSecond = 0;

        videoGrowthObserved = false;

        warnings.clear();

        monitoring = true;
        state = State.STARTING;

        readBatteryStatus();
    }

    public synchronized void update(
            long frameCount,
            long sensorCount,
            boolean gpsValid,
            float gpsAccuracyM,
            boolean requiredSensorsReady,
            boolean dataWriteError) {

        if (!monitoring) {
            return;
        }

        long now = SystemClock.elapsedRealtime();

        long interval = now - lastCheckMs;

        this.gpsValid = gpsValid;
        this.gpsAccuracyM = gpsAccuracyM;

        this.requiredSensorsReady =
                requiredSensorsReady;

        this.dataWriteError = dataWriteError;

        if (frameCount > lastFrameCount) {

            lastFrameProgressMs = now;
        }

        if (sensorCount > lastSensorCount) {

            lastSensorProgressMs = now;
        }

        if (interval >= 500L) {

            actualFps =
                    Math.max(0, frameCount - lastFrameCount)
                    * 1000.0 / interval;

            sensorSamplesPerSecond =
                    Math.max(0, sensorCount - lastSensorCount)
                    * 1000.0 / interval;

            lastFrameCount = frameCount;
            lastSensorCount = sensorCount;

            lastCheckMs = now;
        }

        if (videoFile != null) {

            long currentBytes = videoFile.length();

            if (currentBytes > lastVideoBytes) {

                lastVideoProgressMs = now;
                videoGrowthObserved = true;
            }

            lastVideoBytes = currentBytes;
        }

        if (storageDirectory != null) {

            freeStorageBytes =
                    storageDirectory.getUsableSpace();
        }

        readBatteryStatus();

        evaluateHealth(now);
    }

    private void evaluateHealth(long now) {

        warnings.clear();

        boolean startupGrace =
                now - startTimeMs < STARTUP_GRACE_MS;

        boolean criticalError = false;

        if (dataWriteError) {

            warnings.add("DATA_WRITE_ERROR");

            criticalError = true;
        }

        if (freeStorageBytes < MIN_STORAGE_BYTES) {

            warnings.add("LOW_STORAGE");
        }

        if (!gpsValid) {

            warnings.add("GPS_INVALID_OR_LOST");
        }

        if (!requiredSensorsReady) {

            warnings.add("REQUIRED_SENSOR_NOT_READY");
        }

        if (!startupGrace) {

            if (now - lastFrameProgressMs
                    > FRAME_TIMEOUT_MS) {

                warnings.add("CAMERA_FRAMES_STALLED");

                criticalError = true;
            }

            if (now - lastSensorProgressMs
                    > SENSOR_TIMEOUT_MS) {

                warnings.add("SENSOR_DATA_STALLED");
            }

            if (now - lastVideoProgressMs
                    > VIDEO_TIMEOUT_MS) {

                warnings.add("VIDEO_FILE_NOT_GROWING");
            }
        }

        if (batteryPercent >= 0
                && batteryPercent <= LOW_BATTERY_PERCENT
                && !charging) {

            warnings.add("LOW_BATTERY");
        }

        if (!Float.isNaN(batteryTemperatureC)
                && batteryTemperatureC
                >= HIGH_BATTERY_TEMP_C) {

            warnings.add("HIGH_BATTERY_TEMPERATURE");
        }

        if (criticalError) {

            state = State.ERROR;

        } else if (!warnings.isEmpty()) {

            state = State.WARNING;

        } else if (lastFrameCount > 0
                && lastSensorCount > 0
                && videoGrowthObserved) {

            state = State.RECORDING;

        } else {

            state = State.STARTING;
        }
    }

    private void readBatteryStatus() {

        try {

            IntentFilter filter =
                    new IntentFilter(
                            Intent.ACTION_BATTERY_CHANGED);

            Intent battery =
                    context.registerReceiver(null, filter);

            if (battery == null) {
                return;
            }

            int level = battery.getIntExtra(
                    BatteryManager.EXTRA_LEVEL,
                    -1);

            int scale = battery.getIntExtra(
                    BatteryManager.EXTRA_SCALE,
                    -1);

            if (level >= 0 && scale > 0) {

                batteryPercent =
                        Math.round(level * 100.0f / scale);
            }

            int temperature = battery.getIntExtra(
                    BatteryManager.EXTRA_TEMPERATURE,
                    Integer.MIN_VALUE);

            if (temperature != Integer.MIN_VALUE) {

                batteryTemperatureC =
                        temperature / 10.0f;
            }

            int status = battery.getIntExtra(
                    BatteryManager.EXTRA_STATUS,
                    -1);

            charging =
                    status == BatteryManager
                            .BATTERY_STATUS_CHARGING
                    || status == BatteryManager
                            .BATTERY_STATUS_FULL;

        } catch (RuntimeException ignored) {
        }
    }

    public synchronized void setWaiting() {

        if (!monitoring) {
            state = State.WAITING;
        }
    }

    public synchronized void setReady() {

        if (!monitoring) {
            state = State.READY;
        }
    }

    public synchronized void setStopping() {

        state = State.STOPPING;
    }

    public synchronized void finish(boolean saved) {

        monitoring = false;

        state = saved
                ? State.SAVED
                : State.ERROR;
    }

    public synchronized void reset() {

        monitoring = false;

        warnings.clear();

        state = State.IDLE;
    }

    public synchronized State getState() {

        return state;
    }

    public synchronized boolean isHealthy() {

        return state == State.RECORDING
                && warnings.isEmpty();
    }

    public synchronized boolean isMonitoring() {

        return monitoring;
    }

    public synchronized long getDurationMs() {

        if (!monitoring) {
            return 0;
        }

        return SystemClock.elapsedRealtime()
                - startTimeMs;
    }

    public synchronized double getActualFps() {

        return actualFps;
    }

    public synchronized double getSensorSamplesPerSecond() {

        return sensorSamplesPerSecond;
    }

    public synchronized long getVideoBytes() {

        return lastVideoBytes;
    }

    public synchronized long getFreeStorageBytes() {

        return freeStorageBytes;
    }

    public synchronized int getBatteryPercent() {

        return batteryPercent;
    }

    public synchronized float getBatteryTemperatureC() {

        return batteryTemperatureC;
    }

    public synchronized boolean isCharging() {

        return charging;
    }

    public synchronized boolean isGpsValid() {

        return gpsValid;
    }

    public synchronized float getGpsAccuracyM() {

        return gpsAccuracyM;
    }

    public synchronized boolean areRequiredSensorsReady() {

        return requiredSensorsReady;
    }

    public synchronized boolean hasDataWriteError() {

        return dataWriteError;
    }

    public synchronized boolean hasVideoGrowth() {

        return videoGrowthObserved;
    }

    public synchronized List<String> getWarnings() {

        return new ArrayList<>(warnings);
    }

    public synchronized String getStatusMessage() {

        switch (state) {

            case IDLE:
                return "IDLE";

            case WAITING:
                return "WAITING FOR SENSORS";

            case READY:
                return "ALL SYSTEMS READY";

            case STARTING:
                return "VERIFYING RECORDING";

            case RECORDING:
                return "REC - ALL SYSTEMS NORMAL";

            case WARNING:
                return "REC WARNING: "
                        + joinWarnings();

            case ERROR:
                return "RECORDING ERROR: "
                        + joinWarnings();

            case STOPPING:
                return "SAVING FILES";

            case SAVED:
                return "RECORDING SAVED";

            default:
                return "UNKNOWN";
        }
    }

    private String joinWarnings() {

        StringBuilder text = new StringBuilder();

        for (String warning : warnings) {

            if (text.length() > 0) {
                text.append(" | ");
            }

            text.append(warning);
        }

        return text.toString();
    }

    public synchronized String toStatusJson() {

        try {

            org.json.JSONObject json =
                    new org.json.JSONObject();

            json.put("state", state.name());
            json.put("healthy", isHealthy());
            json.put("monitoring", monitoring);

            json.put("duration_ms", getDurationMs());

            json.put("camera_fps", actualFps);

            json.put(
                    "sensor_samples_per_second",
                    sensorSamplesPerSecond);

            json.put("video_bytes", lastVideoBytes);

            json.put(
                    "free_storage_bytes",
                    freeStorageBytes);

            json.put(
                    "battery_percent",
                    batteryPercent);

            json.put(
                    "battery_temperature_c",
                    Float.isNaN(batteryTemperatureC)
                    ? org.json.JSONObject.NULL
                    : batteryTemperatureC);

            json.put("charging", charging);

            json.put("gps_valid", gpsValid);

            json.put(
                    "gps_accuracy_m",
                    Float.isNaN(gpsAccuracyM)
                    ? org.json.JSONObject.NULL
                    : gpsAccuracyM);

            json.put(
                    "required_sensors_ready",
                    requiredSensorsReady);

            json.put(
                    "data_write_error",
                    dataWriteError);

            json.put(
                    "video_growth_observed",
                    videoGrowthObserved);

            org.json.JSONArray warningArray =
                    new org.json.JSONArray();

            for (String warning : warnings) {

                warningArray.put(warning);
            }

            json.put("warnings", warningArray);

            return json.toString();

        } catch (org.json.JSONException e) {

            return "{\"state\":\"ERROR\"}";
        }
    }
}
