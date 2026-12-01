package ru.pilotguru.recorder;

import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.location.Location;
import android.location.LocationManager;
import android.os.SystemClock;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

public final class RecordingReadiness {

    private static final float MAX_GPS_ACCURACY = 10.0f;
    private static final long GPS_MAX_AGE_NS = 3000000000L;
    private static final long SENSOR_MAX_AGE_NS = 2000000000L;
    private static final int REQUIRED_GPS_FIXES = 3;
    private static final long MIN_STORAGE_BYTES =
            256L * 1024L * 1024L;

    private Location lastLocation;
    private long lastGpsTimestamp = 0;
    private int validGpsFixes = 0;

    private boolean cameraReady = false;
    private boolean startRequested = false;
    private long freeStorageBytes = 0;

    private final Set<Integer> requiredSensors =
            new HashSet<>();

    private final Map<Integer, Long> sensorTimestamps =
            new HashMap<>();

    public synchronized void requireSensor(int type) {
        requiredSensors.add(type);
    }

    public synchronized void onSensorEvent(SensorEvent event) {
        sensorTimestamps.put(
                event.sensor.getType(),
                event.timestamp);
    }

    public synchronized void onLocation(Location location) {
        if (location == null ||
                !LocationManager.GPS_PROVIDER.equals(
                        location.getProvider()) ||
                !location.hasAccuracy() ||
                location.getAccuracy() <= 0 ||
                location.getAccuracy() > MAX_GPS_ACCURACY) {

            resetGps();
            return;
        }

        long timestamp = location.getElapsedRealtimeNanos();
        long age = SystemClock.elapsedRealtimeNanos() - timestamp;

        if (age < 0 || age > GPS_MAX_AGE_NS) {
            resetGps();
            return;
        }

        if (timestamp <= lastGpsTimestamp) {
            return;
        }

        if (timestamp - lastGpsTimestamp > GPS_MAX_AGE_NS) {
            validGpsFixes = 0;
        }

        lastLocation = new Location(location);
        lastGpsTimestamp = timestamp;

        validGpsFixes = Math.min(
                REQUIRED_GPS_FIXES,
                validGpsFixes + 1);
    }

    public synchronized void resetGps() {
        lastLocation = null;
        lastGpsTimestamp = 0;
        validGpsFixes = 0;
    }

    public synchronized boolean isGpsReady() {
        if (lastLocation == null) {
            return false;
        }

        long age = SystemClock.elapsedRealtimeNanos()
                - lastGpsTimestamp;

        return validGpsFixes >= REQUIRED_GPS_FIXES
                && age >= 0
                && age <= GPS_MAX_AGE_NS;
    }

    public synchronized boolean isSensorReady(int type) {
        Long timestamp = sensorTimestamps.get(type);

        if (timestamp == null) {
            return false;
        }

        long age = SystemClock.elapsedRealtimeNanos()
                - timestamp;

        return age >= 0 && age <= SENSOR_MAX_AGE_NS;
    }

    public synchronized boolean areSensorsReady() {
        for (int type : requiredSensors) {
            if (!isSensorReady(type)) {
                return false;
            }
        }
        return true;
    }

    public synchronized void setCameraReady(boolean ready) {
        cameraReady = ready;
    }

    public synchronized void setFreeStorageBytes(long bytes) {
        freeStorageBytes = bytes;
    }

    public synchronized boolean isStorageReady() {
        return freeStorageBytes >= MIN_STORAGE_BYTES;
    }

    public synchronized void requestStart() {
        startRequested = true;
    }

    public synchronized void cancelStart() {
        startRequested = false;
    }

    public synchronized boolean isStartRequested() {
        return startRequested;
    }

    public synchronized boolean isReady() {
        return isGpsReady()
                && areSensorsReady()
                && cameraReady
                && isStorageReady();
    }

    public synchronized boolean shouldStart() {
        return startRequested && isReady();
    }

    public synchronized String getStatus() {

        if (!cameraReady) {
            return "WAITING FOR CAMERA";
        }

        if (!isStorageReady()) {
            return "LOW STORAGE";
        }

        if (!isGpsReady()) {
            return "WAITING FOR GPS";
        }

        for (int type : requiredSensors) {
            if (!isSensorReady(type)) {

                if (type == Sensor.TYPE_ACCELEROMETER) {
                    return "WAITING FOR ACCELEROMETER";
                }

                if (type == Sensor.TYPE_GYROSCOPE) {
                    return "WAITING FOR GYROSCOPE";
                }

                return "WAITING FOR SENSOR " + type;
            }
        }

        return "READY";
    }

    public synchronized float getGpsAccuracy() {
        return lastLocation == null
                ? Float.NaN
                : lastLocation.getAccuracy();
    }

    public synchronized void reset() {
        resetGps();
        sensorTimestamps.clear();
        cameraReady = false;
        startRequested = false;
        freeStorageBytes = 0;
    }
}
