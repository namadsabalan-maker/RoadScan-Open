package ru.pilotguru.recorder;

import android.app.Activity;
import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.MediaScannerConnection;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.support.annotation.NonNull;
import android.util.JsonWriter;
import android.util.Log;
import android.widget.TextView;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import ru.pilotguru.recorder.elm327.ELM327Receiver;

public class SensorDataSaver
        extends CameraCaptureSession.CaptureCallback
        implements SensorEventListener,
        LocationListener,
        ELM327Receiver.ELM327Listener {

    public static final String ROTATIONS = "rotations";
    public static final String ACCELERATIONS = "accelerations";
    public static final String LOCATIONS = "locations";
    public static final String GPS_STATUS = "gps_status";
    public static final String FRAMES = "frames";
    public static final String CAN_FRAMES = "can_frames";
    public static final String PRESSURES = "pressures";
    public static final String TIME_USEC = "time_usec";

    private static final int SAMPLE_PERIOD_US = 10000;
    private static final long GPS_MAX_AGE_NS = 3000000000L;
    private static final float GPS_MAX_ACCURACY = 10.0f;

    private final Activity parentActivity;
    private final Object ioLock = new Object();

    private volatile boolean isRecording = false;
    private volatile boolean writeFailed = false;

    private File recordingDir;

    private SensorManager universalSensorManager;

    private final Map<Sensor, Long> sensorCounts =
            new HashMap<>();

    private final Map<Sensor, Long> firstSensorTimes =
            new HashMap<>();

    private final Map<Sensor, Long> lastSensorTimes =
            new HashMap<>();

    private final List<Sensor> registeredSensors =
            new ArrayList<>();

    private final List<String> outputFiles =
            new ArrayList<>();

    private final Map<String, JsonWriter> jsonWriters =
            new HashMap<>();

    private final Map<String, BufferedWriter> csvWriters =
            new HashMap<>();

    private long sessionStartNanos;
    private long sessionStartUtcMillis;

    private long cameraTimestampShift;
    private boolean cameraClockExact;

    private long firstFrameNumber = -1;

    private long frameCount;
    private long gpsCount;
    private long validGpsCount;
    private long totalSensorSamples;

    private long lastFlushNanos;

    private CameraInfoIntervalUpdater cameraInfoIntervalUpdater;
    private FpsTextUpdater fpsTextUpdater;

    private final SensorEventListener universalListener =
            new SensorEventListener() {

        @Override
        public void onSensorChanged(SensorEvent event) {

            synchronized (ioLock) {

                if (!isRecording || writeFailed) {
                    return;
                }

                try {

                    writeUniversalSensor(event);

                    int type = event.sensor.getType();

                    if (type != Sensor.TYPE_ACCELEROMETER
                            && type != Sensor.TYPE_GYROSCOPE) {

                        if (type == Sensor.TYPE_PRESSURE) {

                            writeLegacySensor(
                                    PRESSURES,
                                    event,
                                    new String[]{"hpa"});
                        }
                    }

                    flushPeriodically();

                } catch (IOException e) {
                    reportWriteFailure(e);
                }
            }
        }

        @Override
        public void onAccuracyChanged(
                Sensor sensor,
                int accuracy) {
        }
    };

    final GnssStatus.Callback gpsStatusSaver =
            new GnssStatus.Callback() {

        @Override
        public void onSatelliteStatusChanged(
                GnssStatus status) {

            synchronized (ioLock) {

                if (!isRecording || writeFailed) {
                    return;
                }

                try {

                    int used = 0;

                    for (int i = 0;
                         i < status.getSatelliteCount();
                         i++) {

                        if (status.usedInFix(i)) {
                            used++;
                        }
                    }

                    long time =
                            SystemClock.elapsedRealtimeNanos();

                    JsonWriter writer =
                            jsonWriters.get(GPS_STATUS);

                    writer.beginObject();

                    writer.name("sats").value(used);

                    writer.name("satellites_visible")
                            .value(status.getSatelliteCount());

                    writer.name(TIME_USEC)
                            .value(toMicros(time));

                    writer.endObject();

                    writeCsv(
                            GPS_STATUS,
                            time,
                            relativeSeconds(time),
                            used,
                            status.getSatelliteCount());

                } catch (IOException e) {
                    reportWriteFailure(e);
                }
            }
        }
    };

    public SensorDataSaver(
            @NonNull Activity parentActivity) {

        this.parentActivity = parentActivity;
    }

    public void start(
            @NonNull File recordingDir,
            @NonNull TextView textViewFps,
            @NonNull TextView textViewCamera,
            CameraCharacteristics cameraCharacteristics) {

        synchronized (ioLock) {

            if (isRecording) {

                throw new IllegalStateException(
                        "Recording already active");
            }

            this.recordingDir = recordingDir;

            if (!recordingDir.exists()
                    && !recordingDir.mkdirs()) {

                throw new IllegalStateException(
                        "Cannot create output directory");
            }

            outputFiles.clear();
            jsonWriters.clear();
            csvWriters.clear();

            sensorCounts.clear();
            firstSensorTimes.clear();
            lastSensorTimes.clear();
            registeredSensors.clear();

            writeFailed = false;

            frameCount = 0;
            gpsCount = 0;
            validGpsCount = 0;
            totalSensorSamples = 0;

            firstFrameNumber = -1;

            sessionStartNanos =
                    SystemClock.elapsedRealtimeNanos();

            sessionStartUtcMillis =
                    System.currentTimeMillis();

            lastFlushNanos = sessionStartNanos;

            Integer timestampSource =
                    cameraCharacteristics.get(
                            CameraCharacteristics
                                    .SENSOR_INFO_TIMESTAMP_SOURCE);

            cameraClockExact =
                    timestampSource != null
                    && timestampSource ==
                    CameraMetadata
                    .SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME;

            cameraTimestampShift = cameraClockExact
                    ? 0
                    : SystemClock.elapsedRealtimeNanos()
                    - System.nanoTime();

            cameraInfoIntervalUpdater =
                    new CameraInfoIntervalUpdater(
                            TimeUnit.SECONDS.toNanos(2),
                            textViewCamera,
                            recordingDir);

            fpsTextUpdater =
                    new FpsTextUpdater(
                            TimeUnit.SECONDS.toNanos(1),
                            textViewFps);

            try {

                openJson(ROTATIONS);
                openJson(ACCELERATIONS);
                openJson(LOCATIONS);
                openJson(GPS_STATUS);
                openJson(FRAMES);
                openJson(PRESSURES);
                openJson(CAN_FRAMES);
                openJson("all_sensors");
                openJson("events");

                openCsv(
                        ROTATIONS,
                        "timestamp_ns,relative_seconds,x,y,z");

                openCsv(
                        ACCELERATIONS,
                        "timestamp_ns,relative_seconds,x,y,z");

                openCsv(
                        PRESSURES,
                        "timestamp_ns,relative_seconds,hpa");

                openCsv(
                        LOCATIONS,
                        "timestamp_ns,relative_seconds,utc_ms,"
                        + "latitude,longitude,altitude_m,"
                        + "speed_m_s,bearing_deg,accuracy_m,"
                        + "vertical_accuracy_m,gps_valid");

                openCsv(
                        GPS_STATUS,
                        "timestamp_ns,relative_seconds,"
                        + "satellites_used,satellites_visible");

                openCsv(
                        FRAMES,
                        "frame_id,camera_timestamp_ns,"
                        + "estimated_elapsed_timestamp_ns,"
                        + "relative_seconds,clock_exact");

                openCsv(
                        "all_sensors",
                        "timestamp_ns,relative_seconds,"
                        + "sensor_type,sensor_name,vendor,"
                        + "accuracy,values");

                openCsv(
                        "events",
                        "timestamp_ns,relative_seconds,"
                        + "event,detail");

                startUniversalSensors();

                writeMetadata(cameraCharacteristics);

                isRecording = true;

                writeEventLocked(
                        "SESSION_STARTED",
                        "Sensor recording initialized");

            } catch (IOException |
                     RuntimeException e) {

                isRecording = false;

                stopUniversalSensors();

                closeAllWriters();

                throw new IllegalStateException(
                        "Cannot initialize recording files",
                        e);
            }
        }
    }

    private void startUniversalSensors() {

        universalSensorManager =
                (SensorManager) parentActivity
                        .getSystemService(
                                Context.SENSOR_SERVICE);

        if (universalSensorManager == null) {
            return;
        }

        List<Sensor> sensors =
                universalSensorManager.getSensorList(
                        Sensor.TYPE_ALL);

        for (Sensor sensor : sensors) {

            int type = sensor.getType();

            // Skip trigger-only sensors.
            if (sensor.getReportingMode()
                    == Sensor.REPORTING_MODE_ONE_SHOT) {
                continue;
            }

            if (sensor.getReportingMode()
                    == Sensor.REPORTING_MODE_SPECIAL_TRIGGER) {
                continue;
            }

            // Body-related sensors need separate permissions.
            if (type == Sensor.TYPE_HEART_RATE) {
                continue;
            }

            try {

                boolean registered =
                        universalSensorManager.registerListener(
                                universalListener,
                                sensor,
                                SAMPLE_PERIOD_US);

                if (registered) {

                    registeredSensors.add(sensor);

                    sensorCounts.put(sensor, 0L);
                }

            } catch (RuntimeException e) {

                Log.w(
                        "RoadScan",
                        "Sensor unavailable: "
                                + sensor.getName());
            }
        }
    }

    private void stopUniversalSensors() {

        if (universalSensorManager != null) {

            universalSensorManager.unregisterListener(
                    universalListener);
        }
    }

    private void openJson(String name)
            throws IOException {

        File file = new File(
                recordingDir,
                name + ".json");

        JsonWriter writer = new JsonWriter(
                new BufferedWriter(
                        new FileWriter(file)));

        jsonWriters.put(name, writer);

        outputFiles.add(file.getAbsolutePath());

        writer.beginObject();
        writer.name(name);
        writer.beginArray();
    }

    private void openCsv(
            String name,
            String header) throws IOException {

        File file = new File(
                recordingDir,
                name + ".csv");

        BufferedWriter writer =
                new BufferedWriter(
                        new FileWriter(file));

        csvWriters.put(name, writer);

        outputFiles.add(file.getAbsolutePath());

        writer.write(header);
        writer.newLine();
    }

    private static String csvEscape(Object value) {

        if (value == null) {
            return "";
        }

        String text = String.valueOf(value);

        return "\"" + text.replace("\"", "\"\"") + "\"";
    }

    private void writeCsv(
            String name,
            Object... values) throws IOException {

        BufferedWriter writer =
                csvWriters.get(name);

        if (writer == null) {
            return;
        }

        for (int i = 0; i < values.length; i++) {

            if (i > 0) {
                writer.write(",");
            }

            writer.write(csvEscape(values[i]));
        }

        writer.newLine();
    }

    private static long toMicros(long nanos) {

        return TimeUnit.NANOSECONDS.toMicros(nanos);
    }

    private double relativeSeconds(long nanos) {

        return (nanos - sessionStartNanos)
                / 1000000000.0;
    }

    private static boolean finite(float value) {

        return !Float.isNaN(value)
                && !Float.isInfinite(value);
    }

    private static boolean finite(double value) {

        return !Double.isNaN(value)
                && !Double.isInfinite(value);
    }

    private void writeNumber(
            JsonWriter writer,
            String name,
            double value) throws IOException {

        writer.name(name);

        if (finite(value)) {
            writer.value(value);
        } else {
            writer.nullValue();
        }
    }

    private void writeUniversalSensor(
            SensorEvent event) throws IOException {

        Sensor sensor = event.sensor;

        long time = event.timestamp;

        JsonWriter writer =
                jsonWriters.get("all_sensors");

        writer.beginObject();

        writer.name("timestamp_ns").value(time);

        writer.name(TIME_USEC).value(toMicros(time));

        writer.name("relative_seconds")
                .value(relativeSeconds(time));

        writer.name("sensor_type")
                .value(sensor.getType());

        writer.name("sensor_name")
                .value(sensor.getName());

        writer.name("vendor")
                .value(sensor.getVendor());

        writer.name("accuracy")
                .value(event.accuracy);

        writer.name("values").beginArray();

        StringBuilder values =
                new StringBuilder();

        for (int i = 0;
             i < event.values.length;
             i++) {

            float value = event.values[i];

            if (i > 0) {
                values.append(";");
            }

            if (finite(value)) {

                writer.value(value);

                values.append(value);

            } else {

                writer.nullValue();

                values.append("null");
            }
        }

        writer.endArray();
        writer.endObject();

        writeCsv(
                "all_sensors",
                time,
                relativeSeconds(time),
                sensor.getType(),
                sensor.getName(),
                sensor.getVendor(),
                event.accuracy,
                values.toString());

        Long count = sensorCounts.get(sensor);

        sensorCounts.put(
                sensor,
                count == null ? 1L : count + 1L);

        if (!firstSensorTimes.containsKey(sensor)) {

            firstSensorTimes.put(sensor, time);
        }

        lastSensorTimes.put(sensor, time);

        totalSensorSamples++;
    }

    private void writeLegacySensor(
            String name,
            SensorEvent event,
            String[] fieldNames) throws IOException {

        if (event.values.length < fieldNames.length) {
            return;
        }

        JsonWriter writer = jsonWriters.get(name);

        writer.beginObject();

        Object[] row =
                new Object[fieldNames.length + 2];

        row[0] = event.timestamp;
        row[1] = relativeSeconds(event.timestamp);

        for (int i = 0;
             i < fieldNames.length;
             i++) {

            float value = event.values[i];

            writeNumber(
                    writer,
                    fieldNames[i],
                    value);

            row[i + 2] =
                    finite(value) ? value : null;
        }

        writer.name(TIME_USEC)
                .value(toMicros(event.timestamp));

        writer.name("timestamp_ns")
                .value(event.timestamp);

        writer.endObject();

        writeCsv(name, row);
    }

    @Override
    public void onSensorChanged(SensorEvent event) {

        synchronized (ioLock) {

            if (!isRecording || writeFailed) {
                return;
            }

            try {

                int type = event.sensor.getType();

                switch (type) {

                    case Sensor.TYPE_ACCELEROMETER:

                        writeLegacySensor(
                                ACCELERATIONS,
                                event,
                                new String[]{"x", "y", "z"});

                        break;

                    case Sensor.TYPE_GYROSCOPE:

                        writeLegacySensor(
                                ROTATIONS,
                                event,
                                new String[]{"x", "y", "z"});

                        break;

                    case Sensor.TYPE_PRESSURE:

                        if (!registeredSensors.contains(
                                event.sensor)) {

                            writeLegacySensor(
                                    PRESSURES,
                                    event,
                                    new String[]{"hpa"});
                        }

                        break;

                    default:
                        break;
                }

                flushPeriodically();

            } catch (IOException e) {

                reportWriteFailure(e);
            }
        }
    }

    @Override
    public void onAccuracyChanged(
            Sensor sensor,
            int accuracy) {
    }

    private boolean isValidGps(Location location) {

        long age =
                SystemClock.elapsedRealtimeNanos()
                        - location.getElapsedRealtimeNanos();

        return LocationManager.GPS_PROVIDER.equals(
                        location.getProvider())
                && location.hasAccuracy()
                && location.getAccuracy() > 0
                && location.getAccuracy() <= GPS_MAX_ACCURACY
                && age >= 0
                && age <= GPS_MAX_AGE_NS
                && !location.isFromMockProvider();
    }

    @Override
    public void onLocationChanged(Location location) {

        synchronized (ioLock) {

            if (!isRecording || writeFailed) {
                return;
            }

            try {

                long time =
                        location.getElapsedRealtimeNanos();

                boolean valid = isValidGps(location);

                Double altitude =
                        location.hasAltitude()
                        ? location.getAltitude() : null;

                Float speed =
                        location.hasSpeed()
                        ? location.getSpeed() : null;

                Float bearing =
                        location.hasBearing()
                        ? location.getBearing() : null;

                Float accuracy =
                        location.hasAccuracy()
                        ? location.getAccuracy() : null;

                Float verticalAccuracy = null;

                if (Build.VERSION.SDK_INT >= 26
                        && location.hasVerticalAccuracy()) {

                    verticalAccuracy =
                            location.getVerticalAccuracyMeters();
                }

                JsonWriter writer =
                        jsonWriters.get(LOCATIONS);

                writer.beginObject();

                writer.name("lat")
                        .value(location.getLatitude());

                writer.name("lon")
                        .value(location.getLongitude());

                writer.name("altitude_m").value(altitude);

                writer.name("speed_m_s").value(speed);

                writer.name("bearing_degrees").value(bearing);

                writer.name("accuracy_m").value(accuracy);

                writer.name("vertical_accuracy_m")
                        .value(verticalAccuracy);

                writer.name("gps_valid").value(valid);

                writer.name("utc_ms")
                        .value(location.getTime());

                writer.name(TIME_USEC)
                        .value(toMicros(time));

                writer.name("timestamp_ns").value(time);

                writer.name("relative_seconds")
                        .value(relativeSeconds(time));

                writer.endObject();

                writeCsv(
                        LOCATIONS,
                        time,
                        relativeSeconds(time),
                        location.getTime(),
                        location.getLatitude(),
                        location.getLongitude(),
                        altitude,
                        speed,
                        bearing,
                        accuracy,
                        verticalAccuracy,
                        valid);

                gpsCount++;

                if (valid) {
                    validGpsCount++;
                }

                flushPeriodically();

            } catch (IOException e) {

                reportWriteFailure(e);
            }
        }
    }

    @Override
    public void onProviderDisabled(String provider) {

        recordEvent("GPS_PROVIDER_DISABLED", provider);
    }

    @Override
    public void onProviderEnabled(String provider) {

        recordEvent("GPS_PROVIDER_ENABLED", provider);
    }

    @Override
    public void onStatusChanged(
            String provider,
            int status,
            Bundle extras) {

        recordEvent(
                "GPS_PROVIDER_STATUS",
                provider + ":" + status);
    }

    @Override
    public void onCaptureCompleted(
            @NonNull CameraCaptureSession session,
            @NonNull CaptureRequest request,
            @NonNull TotalCaptureResult result) {

        synchronized (ioLock) {

            if (!isRecording || writeFailed) {
                return;
            }

            try {

                long frameNumber =
                        result.getFrameNumber();

                if (firstFrameNumber < 0) {

                    firstFrameNumber = frameNumber;
                }

                long frameId =
                        frameNumber - firstFrameNumber;

                Long cameraTime =
                        result.get(
                                CaptureResult.SENSOR_TIMESTAMP);

                if (cameraTime == null) {
                    return;
                }

                long adjustedTime =
                        cameraTime + cameraTimestampShift;

                JsonWriter writer =
                        jsonWriters.get(FRAMES);

                writer.beginObject();

                writer.name("frame_id").value(frameId);

                writer.name("sensor_timestamp")
                        .value(cameraTime);

                writer.name("timestamp_ns")
                        .value(adjustedTime);

                writer.name(TIME_USEC)
                        .value(toMicros(adjustedTime));

                writer.name("relative_seconds")
                        .value(relativeSeconds(adjustedTime));

                writer.name("clock_exact")
                        .value(cameraClockExact);

                writer.endObject();

                writeCsv(
                        FRAMES,
                        frameId,
                        cameraTime,
                        adjustedTime,
                        relativeSeconds(adjustedTime),
                        cameraClockExact);

                frameCount++;

                fpsTextUpdater
                        .setCurrentFrameNanosMaybeUpdate(
                                cameraTime);

                cameraInfoIntervalUpdater.maybeUpdate(
                        cameraTime,
                        result);

                flushPeriodically();

            } catch (IOException e) {

                reportWriteFailure(e);
            }
        }
    }

    @Override
    public void onELM327ResponseReceived(
            @NonNull
            ELM327Receiver.TimestampedResponse response) {

        synchronized (ioLock) {

            if (!isRecording || writeFailed) {
                return;
            }

            try {

                JsonWriter writer =
                        jsonWriters.get(CAN_FRAMES);

                writer.beginObject();

                writer.name("can_frame")
                        .value(response.getText());

                writer.name(TIME_USEC)
                        .value(
                                toMicros(
                                        response.getStartNanos()));

                writer.endObject();

            } catch (IOException e) {

                reportWriteFailure(e);
            }
        }
    }

    public void recordEvent(
            String event,
            String detail) {

        synchronized (ioLock) {

            if (!isRecording || writeFailed) {
                return;
            }

            try {

                writeEventLocked(event, detail);

            } catch (IOException e) {

                reportWriteFailure(e);
            }
        }
    }

    private void writeEventLocked(
            String event,
            String detail) throws IOException {

        long time =
                SystemClock.elapsedRealtimeNanos();

        JsonWriter writer =
                jsonWriters.get("events");

        writer.beginObject();

        writer.name("timestamp_ns").value(time);

        writer.name("relative_seconds")
                .value(relativeSeconds(time));

        writer.name("event").value(event);

        writer.name("detail").value(detail);

        writer.endObject();

        writeCsv(
                "events",
                time,
                relativeSeconds(time),
                event,
                detail);
    }

    private void writeMetadata(
            CameraCharacteristics characteristics)
            throws IOException {

        File file = new File(
                recordingDir,
                "metadata.json");

        outputFiles.add(file.getAbsolutePath());

        try (JsonWriter writer =
                     new JsonWriter(
                             new BufferedWriter(
                                     new FileWriter(file)))) {

            writer.setIndent("  ");

            writer.beginObject();

            writer.name("application")
                    .value("RoadScan Open");

            writer.name("schema_version").value(1);

            writer.name("manufacturer")
                    .value(Build.MANUFACTURER);

            writer.name("model").value(Build.MODEL);

            writer.name("android_version")
                    .value(Build.VERSION.RELEASE);

            writer.name("android_api")
                    .value(Build.VERSION.SDK_INT);

            writer.name("session_start_utc_ms")
                    .value(sessionStartUtcMillis);

            writer.name("session_start_elapsed_ns")
                    .value(sessionStartNanos);

            writer.name("camera_clock_exact")
                    .value(cameraClockExact);

            writer.name("camera_timestamp_shift_ns")
                    .value(cameraTimestampShift);

            writer.name("requested_sensor_rate_hz")
                    .value(100);

            writer.name("gps_accuracy_threshold_m")
                    .value(GPS_MAX_ACCURACY);

            writer.name("sensors").beginArray();

            for (Sensor sensor : registeredSensors) {

                writer.beginObject();

                writer.name("name")
                        .value(sensor.getName());

                writer.name("vendor")
                        .value(sensor.getVendor());

                writer.name("type")
                        .value(sensor.getType());

                writer.name("string_type")
                        .value(sensor.getStringType());

                writer.name("version")
                        .value(sensor.getVersion());

                writeNumber(
                        writer,
                        "resolution",
                        sensor.getResolution());

                writeNumber(
                        writer,
                        "maximum_range",
                        sensor.getMaximumRange());

                writeNumber(
                        writer,
                        "power_ma",
                        sensor.getPower());

                writer.name("min_delay_us")
                        .value(sensor.getMinDelay());

                writer.name("max_delay_us")
                        .value(sensor.getMaxDelay());

                writer.name("reporting_mode")
                        .value(sensor.getReportingMode());

                writer.endObject();
            }

            writer.endArray();

            writer.endObject();
        }
    }

    private void writeSummary() throws IOException {

        File file = new File(
                recordingDir,
                "session_summary.json");

        outputFiles.add(file.getAbsolutePath());

        long endNanos =
                SystemClock.elapsedRealtimeNanos();

        try (JsonWriter writer =
                     new JsonWriter(
                             new BufferedWriter(
                                     new FileWriter(file)))) {

            writer.setIndent("  ");

            writer.beginObject();

            writer.name("duration_seconds")
                    .value(relativeSeconds(endNanos));

            writer.name("camera_frames").value(frameCount);

            writer.name("gps_samples").value(gpsCount);

            writer.name("valid_gps_samples")
                    .value(validGpsCount);

            writer.name("valid_gps_sample_percent")
                    .value(gpsCount == 0
                            ? 0.0
                            : 100.0 * validGpsCount / gpsCount);

            writer.name("total_sensor_samples")
                    .value(totalSensorSamples);

            writer.name("data_write_error")
                    .value(writeFailed);

            writer.name("sensor_statistics")
                    .beginArray();

            for (Sensor sensor : registeredSensors) {

                Long count = sensorCounts.get(sensor);

                Long first = firstSensorTimes.get(sensor);

                Long last = lastSensorTimes.get(sensor);

                double rate = 0;

                if (count != null
                        && count > 1
                        && first != null
                        && last != null
                        && last > first) {

                    rate = (count - 1)
                            * 1000000000.0
                            / (last - first);
                }

                writer.beginObject();

                writer.name("name")
                        .value(sensor.getName());

                writer.name("type")
                        .value(sensor.getType());

                writer.name("samples")
                        .value(count == null ? 0 : count);

                writer.name("actual_rate_hz")
                        .value(rate);

                writer.endObject();
            }

            writer.endArray();

            writer.endObject();
        }
    }

    private void flushPeriodically()
            throws IOException {

        long now = SystemClock.elapsedRealtimeNanos();

        if (now - lastFlushNanos < 2000000000L) {
            return;
        }

        for (JsonWriter writer : jsonWriters.values()) {

            writer.flush();
        }

        for (BufferedWriter writer :
                csvWriters.values()) {

            writer.flush();
        }

        lastFlushNanos = now;
    }

    private void reportWriteFailure(Exception e) {

        if (writeFailed) {
            return;
        }

        writeFailed = true;

        Log.e(
                "RoadScan",
                "Data recording failure",
                e);

        parentActivity.runOnUiThread(
                new Runnable() {

            @Override
            public void run() {

                android.widget.Toast.makeText(
                        parentActivity,
                        "RoadScan: DATA WRITE ERROR",
                        android.widget.Toast.LENGTH_LONG)
                        .show();
            }
        });
    }

    private void closeAllWriters() {

        for (JsonWriter writer :
                jsonWriters.values()) {

            try {

                writer.endArray();
                writer.endObject();

            } catch (IOException |
                     RuntimeException e) {

                writeFailed = true;

            } finally {

                try {

                    writer.close();

                } catch (IOException e) {

                    writeFailed = true;
                }
            }
        }

        for (BufferedWriter writer :
                csvWriters.values()) {

            try {

                writer.close();

            } catch (IOException e) {

                writeFailed = true;
            }
        }

        jsonWriters.clear();
        csvWriters.clear();
    }

    public void stop(Context context) {

        synchronized (ioLock) {

            if (!isRecording) {
                return;
            }

            if (!writeFailed) {

                try {

                    writeEventLocked(
                            "SESSION_STOPPED",
                            "Recording finished");

                } catch (IOException e) {

                    reportWriteFailure(e);
                }
            }

            isRecording = false;

            stopUniversalSensors();

            closeAllWriters();

            try {

                writeSummary();

            } catch (IOException e) {

                reportWriteFailure(e);
            }

            MediaScannerConnection.scanFile(
                    context,
                    outputFiles.toArray(new String[0]),
                    null,
                    null);
        }
    }

    public boolean isRecording() {

        return isRecording;
    }

    public boolean hasWriteError() {

        return writeFailed;
    }

    public long getFrameCount() {

        synchronized (ioLock) {

            return frameCount;
        }
    }

    public long getGpsCount() {

        synchronized (ioLock) {

            return gpsCount;
        }
    }

    public long getTotalSensorSamples() {

        synchronized (ioLock) {

            return totalSensorSamples;
        }
    }
}
