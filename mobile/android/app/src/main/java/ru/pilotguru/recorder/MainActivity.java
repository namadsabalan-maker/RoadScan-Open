package ru.pilotguru.recorder;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.AudioManager;
import android.media.CamcorderProfile;
import android.media.ToneGenerator;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.preference.PreferenceManager;
import android.support.annotation.NonNull;
import android.support.annotation.Nullable;
import android.support.v4.app.ActivityCompat;
import android.support.v4.content.ContextCompat;
import android.view.Surface;
import android.view.TextureView;
import android.view.WindowManager;
import android.view.View;
import android.widget.ImageButton;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static ru.pilotguru.recorder.SettingsConstants.PREF_LOG_PRESSURES;

public class MainActivity extends Activity {

    private static final int REQUEST_ALL_PERMISSIONS = 200;

    private static final String[] necessaryPermissions = {
        Manifest.permission.CAMERA,
        Manifest.permission.WRITE_EXTERNAL_STORAGE,
        Manifest.permission.ACCESS_FINE_LOCATION
    };

    private static final long CHECK_INTERVAL_MS = 1000L;
    private static final long FRAME_TIMEOUT_NS = 3000000000L;
    private static final long START_TIMEOUT_MS = 20000L;

    private static final int WARNING_COLOR =
            Color.rgb(255, 165, 0);

    private final RecordingReadiness readiness =
            new RecordingReadiness();

    private final Handler mainHandler =
            new Handler(Looper.getMainLooper());

    private final Set<String> activeWarnings =
            new HashSet<>();

    private boolean activityActive;
    private boolean sensorsConnected;
    private boolean previewAvailable;
    private boolean cameraOpened;
    private boolean cameraOpening;
    private boolean sessionReady;
    private boolean startingRecording;
    private boolean recordingConfirmed;
    private boolean stoppingRecording;

    private long lastPreviewFrameNanos;
    private long startRequestTimeMs;
    private long sessionGeneration;

    private long resultDisplayUntilMs;
    private boolean lastSaveSuccessful;
    private String persistentError = "";

    private ToneGenerator toneGenerator;

    private TextureView videoPreviewTextureView;

    private TextView textViewCoords;
    private TextView textViewGpsStatus;
    private TextView textViewIMU;
    private TextView textViewElm327;
    private TextView textViewFps;
    private TextView textViewCamera;

    private PreviewCoordinatesTextUpdater coordinatesTextUpdater;
    private GPSStatusTextUpdater gpsStatusTextUpdater;
    private PreviewImuTextUpdater imuTextUpdater;

    private ImageButton takePictureButton;
    private ImageButton settingsButton;

    private CameraDevice cameraDevice;
    private CameraCaptureSession cameraCaptureSession;

    private final File storageDir = new File(
            Environment.getExternalStorageDirectory(),
            "RoadScan-Open");

    private final SensorAndVideoRecorder recorder =
            new SensorAndVideoRecorder(this, storageDir);

    private final LocationListener readinessLocationListener =
            new LocationListener() {

        @Override
        public void onLocationChanged(Location location) {

            if (location != null &&
                    location.isFromMockProvider()) {

                readiness.resetGps();

                return;
            }

            readiness.onLocation(location);
        }

        @Override
        public void onProviderDisabled(String provider) {

            readiness.resetGps();
        }

        @Override
        public void onProviderEnabled(String provider) {

            readiness.resetGps();
        }

        @Override
        public void onStatusChanged(
                String provider,
                int status,
                Bundle extras) {
        }
    };

    private final SensorEventListener readinessSensorListener =
            new SensorEventListener() {

        @Override
        public void onSensorChanged(SensorEvent event) {

            readiness.onSensorEvent(event);
        }

        @Override
        public void onAccuracyChanged(
                Sensor sensor,
                int accuracy) {
        }
    };

    private final Runnable healthTask = new Runnable() {

        @Override
        public void run() {

            if (!activityActive) {
                return;
            }

            try {

                updateSystemStatus();

            } catch (RuntimeException e) {

                android.util.Log.e(
                        "RoadScan",
                        "Health monitoring error",
                        e);

                displayStatus(
                        "MONITOR ERROR",
                        Color.RED);
            }

            if (activityActive) {

                mainHandler.postDelayed(
                        this,
                        CHECK_INTERVAL_MS);
            }
        }
    };

    private final TextureView.SurfaceTextureListener
            textureListener =
            new TextureView.SurfaceTextureListener() {

        @Override
        public void onSurfaceTextureAvailable(
                SurfaceTexture surface,
                int width,
                int height) {

            previewAvailable = true;

            maybeConnectSensors();
            maybeConnectCamera();
        }

        @Override
        public void onSurfaceTextureSizeChanged(
                SurfaceTexture surface,
                int width,
                int height) {
        }

        @Override
        public boolean onSurfaceTextureDestroyed(
                SurfaceTexture surface) {

            previewAvailable = false;

            readiness.setCameraReady(false);
            readiness.cancelStart();

            stopRecording();
            closeCamera();

            return true;
        }

        @Override
        public void onSurfaceTextureUpdated(
                SurfaceTexture surface) {

            lastPreviewFrameNanos =
                    SystemClock.elapsedRealtimeNanos();
        }
    };

    private final CameraDevice.StateCallback cameraCallback =
            new CameraDevice.StateCallback() {

        @Override
        public void onOpened(
                @NonNull CameraDevice camera) {

            cameraOpening = false;

            if (!activityActive ||
                    !previewAvailable) {

                camera.close();

                return;
            }

            cameraDevice = camera;
            cameraOpened = true;

            createCameraSession(
                    camera,
                    Collections.<Surface>emptyList(),
                    null);
        }

        @Override
        public void onDisconnected(
                @NonNull CameraDevice camera) {

            handleCameraFailure(
                    camera,
                    "CAMERA DISCONNECTED");
        }

        @Override
        public void onError(
                @NonNull CameraDevice camera,
                int error) {

            handleCameraFailure(
                    camera,
                    "CAMERA ERROR " + error);
        }
    };

    private void handleCameraFailure(
            CameraDevice camera,
            String error) {

        readiness.cancelStart();

        readiness.setCameraReady(false);

        recorder.getSensorDataSaver()
                .recordEvent(
                        "CAMERA_FAILURE",
                        error);

        stopRecording();

        camera.close();

        cameraDevice = null;
        cameraOpened = false;
        cameraOpening = false;
        sessionReady = false;

        persistentError = error;

        displayStatus(error, Color.RED);

        playWarningTone();
    }

    private void displayStatus(
            String text,
            int color) {

        if (textViewElm327 == null) {
            return;
        }

        textViewElm327.setVisibility(View.VISIBLE);

        textViewElm327.setText(
                "ROADSCAN\n" + text);

        textViewElm327.setTextColor(color);

        textViewElm327.setBackgroundColor(
                Color.argb(190, 0, 0, 0));
    }

    private void playStartTone() {

        if (toneGenerator != null) {

            toneGenerator.startTone(
                    ToneGenerator.TONE_PROP_ACK,
                    500);
        }
    }

    private void playStopTone() {

        if (toneGenerator != null) {

            toneGenerator.startTone(
                    ToneGenerator.TONE_PROP_BEEP,
                    300);
        }
    }

    private void playWarningTone() {

        if (toneGenerator != null) {

            toneGenerator.startTone(
                    ToneGenerator.TONE_PROP_NACK,
                    500);
        }
    }

    private String durationText(long milliseconds) {

        long seconds = milliseconds / 1000L;

        return String.format(
                Locale.US,
                "%02d:%02d:%02d",
                seconds / 3600,
                (seconds % 3600) / 60,
                seconds % 60);
    }

    private void updateSystemStatus() {

        long nowNanos =
                SystemClock.elapsedRealtimeNanos();

        long nowMs =
                SystemClock.elapsedRealtime();

        boolean previewFresh =
                lastPreviewFrameNanos > 0
                && nowNanos - lastPreviewFrameNanos
                <= FRAME_TIMEOUT_NS;

        readiness.setCameraReady(
                cameraOpened
                && sessionReady
                && previewFresh);

        File spacePath =
                storageDir.exists()
                ? storageDir
                : Environment
                .getExternalStorageDirectory();

        readiness.setFreeStorageBytes(
                spacePath.getUsableSpace());

        if (stoppingRecording) {

            displayStatus(
                    "SAVING FILES",
                    Color.CYAN);

            return;
        }

        if (recorder.isRecording()) {

            updateRecordingHealth();

            return;
        }

        if (startingRecording) {

            if (nowMs - startRequestTimeMs
                    > START_TIMEOUT_MS) {

                startingRecording = false;

                stopRecording();

                persistentError =
                        "RECORDING START TIMEOUT";

                displayStatus(
                        persistentError,
                        Color.RED);

                playWarningTone();

                restartPreview();

            } else {

                displayStatus(
                        "STARTING CAMERA",
                        Color.YELLOW);
            }

            return;
        }

        if (!persistentError.isEmpty()) {

            displayStatus(
                    persistentError,
                    Color.RED);

            return;
        }

        if (nowMs < resultDisplayUntilMs) {

            if (lastSaveSuccessful) {

                displayStatus(
                        "RECORDING SAVED",
                        Color.GREEN);

            } else {

                displayStatus(
                        "RECORDING INCOMPLETE",
                        Color.RED);
            }

            return;
        }

        RecordingHealthMonitor monitor =
                recorder.getHealthMonitor();

        if (readiness.shouldStart()) {

            readiness.cancelStart();

            startActualRecording();

            return;
        }

        if (readiness.isReady()) {

            monitor.setReady();

            displayStatus(
                    String.format(
                            Locale.US,
                            "READY | GPS %.1f m",
                            readiness.getGpsAccuracy()),
                    Color.GREEN);

        } else {

            monitor.setWaiting();

            displayStatus(
                    readiness.getStatus(),
                    Color.YELLOW);
        }
    }

    private void updateRecordingHealth() {

        recorder.updateHealth(
                readiness.isGpsReady(),
                readiness.getGpsAccuracy(),
                readiness.areSensorsReady());

        RecordingHealthMonitor monitor =
                recorder.getHealthMonitor();

        updateWarningEvents(
                monitor.getWarnings());

        if (startingRecording &&
                SystemClock.elapsedRealtime()
                - startRequestTimeMs
                > START_TIMEOUT_MS) {

            recorder.getSensorDataSaver()
                    .recordEvent(
                            "START_TIMEOUT",
                            "Recording session not ready");

            stopRecording();

            persistentError =
                    "START TIMEOUT - CHECK CAMERA";

            playWarningTone();

            restartPreview();

            return;
        }

        RecordingHealthMonitor.State state =
                monitor.getState();

        if (state ==
                RecordingHealthMonitor.State.ERROR) {

            displayStatus(
                    monitor.getStatusMessage(),
                    Color.RED);

            return;
        }

        if (state ==
                RecordingHealthMonitor.State.WARNING) {

            displayStatus(
                    monitor.getStatusMessage()
                    + "\n"
                    + durationText(
                            monitor.getDurationMs()),
                    WARNING_COLOR);

            return;
        }

        if (state ==
                RecordingHealthMonitor.State.RECORDING) {

            if (!recordingConfirmed) {

                recordingConfirmed = true;

                startingRecording = false;

                playStartTone();

                recorder.getSensorDataSaver()
                        .recordEvent(
                                "RECORDING_HEALTH_CONFIRMED",
                                "Frames, sensor samples and file growth observed");

                takePictureButton.setImageResource(
                        R.mipmap.icon_rec_on);

                Toast.makeText(
                        this,
                        "RoadScan: recording confirmed",
                        Toast.LENGTH_SHORT).show();
            }

            float accuracy =
                    monitor.getGpsAccuracyM();

            String gpsText =
                    Float.isNaN(accuracy)
                    ? "--"
                    : String.format(
                            Locale.US,
                            "%.1f m",
                            accuracy);

            float temperature =
                    monitor.getBatteryTemperatureC();

            String temperatureText =
                    Float.isNaN(temperature)
                    ? "--"
                    : String.format(
                            Locale.US,
                            "%.1f C",
                            temperature);

            String healthText =
                    String.format(
                            Locale.US,
                            "REC %s | %.1f FPS\n"
                            + "GPS %s | Sensors %.0f/s\n"
                            + "Video %.1f MB | Free %.2f GB\n"
                            + "Battery %d%% | %s",
                            durationText(
                                    monitor.getDurationMs()),
                            monitor.getActualFps(),
                            gpsText,
                            monitor.getSensorSamplesPerSecond(),
                            monitor.getVideoBytes()
                                    / 1048576.0,
                            monitor.getFreeStorageBytes()
                                    / 1073741824.0,
                            monitor.getBatteryPercent(),
                            temperatureText);

            displayStatus(
                    healthText,
                    Color.RED);

            return;
        }

        displayStatus(
                "VERIFYING RECORDING\n"
                + durationText(
                        monitor.getDurationMs()),
                Color.YELLOW);
    }

    private void updateWarningEvents(
            List<String> warnings) {

        Set<String> currentWarnings =
                new HashSet<>(warnings);

        boolean newWarning = false;

        for (String warning : currentWarnings) {

            if (!activeWarnings.contains(warning)) {

                recorder.getSensorDataSaver()
                        .recordEvent(
                                "WARNING_STARTED",
                                warning);

                newWarning = true;
            }
        }

        for (String warning : activeWarnings) {

            if (!currentWarnings.contains(warning)) {

                recorder.getSensorDataSaver()
                        .recordEvent(
                                "WARNING_ENDED",
                                warning);
            }
        }

        activeWarnings.clear();

        activeWarnings.addAll(currentWarnings);

        if (newWarning) {

            playWarningTone();
        }
    }

    private void requestStartRecording() {

        if (!activityActive
                || recorder.isRecording()
                || startingRecording
                || stoppingRecording) {

            return;
        }

        persistentError = "";

        resultDisplayUntilMs = 0;

        readiness.requestStart();

        settingsButton.setEnabled(false);

        maybeConnectSensors();
        maybeConnectCamera();

        displayStatus(
                "WAITING FOR VALID GPS AND SENSORS",
                Color.YELLOW);

        updateSystemStatus();
    }

    private void cancelStartRequest() {

        readiness.cancelStart();

        settingsButton.setEnabled(true);

        takePictureButton.setImageResource(
                R.mipmap.icon_rec);

        Toast.makeText(
                this,
                "Start request cancelled",
                Toast.LENGTH_SHORT).show();
    }

    private CamcorderProfile effectiveCamcorderProfile() {

        CaptureSettings settings =
                new CaptureSettings(
                        PreferenceManager
                        .getDefaultSharedPreferences(this));

        return settings.getSupportedQualityProfile();
    }

    private void startActualRecording() {

        if (!activityActive
                || !readiness.isReady()
                || cameraDevice == null
                || cameraCaptureSession == null
                || recorder.isRecording()) {

            readiness.requestStart();

            return;
        }

        startingRecording = true;

        recordingConfirmed = false;

        activeWarnings.clear();

        startRequestTimeMs =
                SystemClock.elapsedRealtime();

        sessionReady = false;

        settingsButton.setEnabled(false);

        displayStatus(
                "STARTING RECORDING",
                Color.YELLOW);

        try {

            cameraCaptureSession.stopRepeating();

            cameraCaptureSession.close();

            cameraCaptureSession = null;

            int rotation =
                    getWindowManager()
                    .getDefaultDisplay()
                    .getRotation();

            Surface recorderSurface =
                    recorder.start(
                            effectiveCamcorderProfile(),
                            textViewFps,
                            textViewCamera,
                            rotation,
                            getCameraCharacteristics());

            createCameraSession(
                    cameraDevice,
                    Collections.singletonList(
                            recorderSurface),
                    recorder.getSensorDataSaver());

        } catch (CameraAccessException
                 | IOException
                 | RuntimeException e) {

            startingRecording = false;

            stopRecording();

            persistentError =
                    "START ERROR: "
                    + e.getMessage();

            displayStatus(
                    persistentError,
                    Color.RED);

            playWarningTone();

            restartPreview();
        }
    }

    private void stopRecording() {

        readiness.cancelStart();

        if (stoppingRecording) {
            return;
        }

        boolean hadRecording =
                recorder.isRecording();

        boolean hadStart =
                startingRecording;

        startingRecording = false;

        recordingConfirmed = false;

        if (hadRecording || hadStart) {

            sessionGeneration++;

            sessionReady = false;
        }

        if (hadRecording) {

            stoppingRecording = true;

            displayStatus(
                    "STOPPING - SAVING FILES",
                    Color.CYAN);

            for (String warning : activeWarnings) {

                recorder.getSensorDataSaver()
                        .recordEvent(
                                "WARNING_ACTIVE_AT_STOP",
                                warning);
            }

            activeWarnings.clear();

            if (cameraCaptureSession != null) {

                try {

                    cameraCaptureSession.stopRepeating();

                } catch (CameraAccessException
                         | RuntimeException ignored) {
                }

                cameraCaptureSession.close();

                cameraCaptureSession = null;
            }

            try {

                recorder.stop(this);

                lastSaveSuccessful =
                        recorder.wasLastRecordingSaved();

                if (lastSaveSuccessful) {

                    playStopTone();

                } else {

                    playWarningTone();
                }

            } catch (RuntimeException e) {

                lastSaveSuccessful = false;

                persistentError =
                        "SAVE ERROR: "
                        + e.getMessage();

                playWarningTone();
            }

            resultDisplayUntilMs =
                    SystemClock.elapsedRealtime()
                    + 5000L;
        }

        stoppingRecording = false;

        if (takePictureButton != null) {

            takePictureButton.setImageResource(
                    R.mipmap.icon_rec);
        }

        if (settingsButton != null) {

            settingsButton.setEnabled(true);
        }
    }

    private void restartPreview() {

        if (activityActive
                && previewAvailable
                && cameraDevice != null) {

            if (cameraCaptureSession != null) {

                cameraCaptureSession.close();

                cameraCaptureSession = null;
            }

            createCameraSession(
                    cameraDevice,
                    Collections.<Surface>emptyList(),
                    null);
        }
    }

    private final View.OnClickListener recordButtonListener =
            new View.OnClickListener() {

        @Override
        public void onClick(View view) {

            if (recorder.isRecording()
                    || startingRecording) {

                stopRecording();

                restartPreview();

            } else if (readiness.isStartRequested()) {

                cancelStartRequest();

            } else {

                requestStartRecording();
            }
        }
    };

    @Override
    protected void onCreate(
            Bundle savedInstanceState) {

        super.onCreate(savedInstanceState);

        getWindow().addFlags(
                WindowManager.LayoutParams
                        .FLAG_KEEP_SCREEN_ON);

        PreferenceManager.setDefaultValues(
                this,
                R.xml.preferences,
                false);

        setContentView(R.layout.activity_main);

        try {

            toneGenerator =
                    new ToneGenerator(
                            AudioManager.STREAM_MUSIC,
                            80);

        } catch (RuntimeException e) {

            toneGenerator = null;
        }

        videoPreviewTextureView =
                (TextureView) findViewById(
                        R.id.video_preview_texture);

        takePictureButton =
                (ImageButton) findViewById(
                        R.id.btn_takepicture);

        settingsButton =
                (ImageButton) findViewById(
                        R.id.btn_settings);

        textViewCoords =
                (TextView) findViewById(
                        R.id.textview_coords);

        textViewGpsStatus =
                (TextView) findViewById(
                        R.id.textview_gps_status);

        textViewIMU =
                (TextView) findViewById(
                        R.id.textview_imu);

        textViewElm327 =
                (TextView) findViewById(
                        R.id.textview_elm327);

        textViewFps =
                (TextView) findViewById(
                        R.id.textview_fps);

        textViewCamera =
                (TextView) findViewById(
                        R.id.textview_camera);

        coordinatesTextUpdater =
                new PreviewCoordinatesTextUpdater(
                        textViewCoords);

        gpsStatusTextUpdater =
                new GPSStatusTextUpdater(
                        textViewGpsStatus);

        imuTextUpdater =
                new PreviewImuTextUpdater(
                        TimeUnit.MILLISECONDS
                                .toNanos(500),
                        textViewIMU);

        takePictureButton.setOnClickListener(
                recordButtonListener);

        settingsButton.setOnClickListener(
                new View.OnClickListener() {

            @Override
            public void onClick(View view) {

                if (!recorder.isRecording()
                        && !startingRecording
                        && !stoppingRecording
                        && !readiness.isStartRequested()) {

                    startActivity(
                            new Intent(
                                    MainActivity.this,
                                    SettingsActivity.class));
                }
            }
        });

        displayStatus(
                "INITIALIZING",
                Color.YELLOW);
    }

    @Override
    protected void onStart() {

        super.onStart();

        activityActive = true;

        readiness.reset();

        persistentError = "";

        lastPreviewFrameNanos = 0;

        videoPreviewTextureView
                .setSurfaceTextureListener(
                        textureListener);

        previewAvailable =
                videoPreviewTextureView.isAvailable();

        List<String> missingPermissions =
                new LinkedList<>();

        for (String permission :
                necessaryPermissions) {

            if (ContextCompat.checkSelfPermission(
                    this,
                    permission)
                    != PackageManager.PERMISSION_GRANTED) {

                missingPermissions.add(permission);
            }
        }

        if (!missingPermissions.isEmpty()) {

            ActivityCompat.requestPermissions(
                    this,
                    missingPermissions.toArray(
                            new String[0]),
                    REQUEST_ALL_PERMISSIONS);

        } else {

            maybeConnectSensors();

            maybeConnectCamera();
        }

        mainHandler.removeCallbacks(healthTask);

        mainHandler.post(healthTask);
    }

    @Override
    protected void onResume() {

        super.onResume();

        maybeConnectSensors();

        maybeConnectCamera();
    }

    @Override
    protected void onStop() {

        activityActive = false;

        mainHandler.removeCallbacks(healthTask);

        readiness.cancelStart();

        stopRecording();

        disconnectSensors();

        closeCamera();

        readiness.reset();

        super.onStop();
    }

    @Override
    protected void onDestroy() {

        mainHandler.removeCallbacksAndMessages(null);

        if (toneGenerator != null) {

            toneGenerator.release();

            toneGenerator = null;
        }

        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(
            int requestCode,
            @NonNull String[] permissions,
            @NonNull int[] grantResults) {

        super.onRequestPermissionsResult(
                requestCode,
                permissions,
                grantResults);

        if (requestCode != REQUEST_ALL_PERMISSIONS) {
            return;
        }

        if (!hasAllPermissions()) {

            persistentError =
                    "CAMERA, LOCATION AND STORAGE PERMISSIONS REQUIRED";

            displayStatus(
                    persistentError,
                    Color.RED);

            return;
        }

        persistentError = "";

        maybeConnectSensors();

        maybeConnectCamera();
    }

    private boolean hasAllPermissions() {

        for (String permission :
                necessaryPermissions) {

            if (ContextCompat.checkSelfPermission(
                    this,
                    permission)
                    != PackageManager.PERMISSION_GRANTED) {

                return false;
            }
        }

        return true;
    }

    private synchronized void maybeConnectSensors() {

        if (!activityActive
                || sensorsConnected
                || !hasAllPermissions()) {

            return;
        }

        SensorDataSaver saver =
                recorder.getSensorDataSaver();

        SensorManager manager =
                (SensorManager) getSystemService(
                        Context.SENSOR_SERVICE);

        if (manager != null) {

            int[] requiredTypes = {
                    Sensor.TYPE_ACCELEROMETER,
                    Sensor.TYPE_GYROSCOPE
            };

            for (int type : requiredTypes) {

                Sensor sensor =
                        manager.getDefaultSensor(type);

                if (sensor == null) {
                    continue;
                }

                readiness.requireSensor(type);

                manager.registerListener(
                        readinessSensorListener,
                        sensor,
                        SensorManager.SENSOR_DELAY_GAME);

                manager.registerListener(
                        saver,
                        sensor,
                        10000);

                manager.registerListener(
                        imuTextUpdater,
                        sensor,
                        SensorManager.SENSOR_DELAY_NORMAL);
            }

            SharedPreferences preferences =
                    PreferenceManager
                    .getDefaultSharedPreferences(this);

            if (preferences.getBoolean(
                    PREF_LOG_PRESSURES,
                    false)) {

                Sensor pressure =
                        manager.getDefaultSensor(
                                Sensor.TYPE_PRESSURE);

                if (pressure != null) {

                    manager.registerListener(
                            saver,
                            pressure,
                            SensorManager.SENSOR_DELAY_NORMAL);
                }
            }
        }

        LocationManager locationManager =
                getLocationManager();

        if (locationManager != null) {

            try {

                locationManager.requestLocationUpdates(
                        LocationManager.GPS_PROVIDER,
                        0L,
                        0.0f,
                        readinessLocationListener);

                locationManager.requestLocationUpdates(
                        LocationManager.GPS_PROVIDER,
                        0L,
                        0.0f,
                        saver);

                locationManager.requestLocationUpdates(
                        LocationManager.GPS_PROVIDER,
                        500L,
                        0.0f,
                        coordinatesTextUpdater);

                locationManager.registerGnssStatusCallback(
                        saver.gpsStatusSaver);

                locationManager.registerGnssStatusCallback(
                        gpsStatusTextUpdater);

            } catch (SecurityException
                     | IllegalArgumentException e) {

                readiness.resetGps();

                displayStatus(
                        "GPS UNAVAILABLE",
                        Color.YELLOW);
            }
        }

        sensorsConnected = true;
    }

    private synchronized void disconnectSensors() {

        SensorManager manager =
                (SensorManager) getSystemService(
                        Context.SENSOR_SERVICE);

        SensorDataSaver saver =
                recorder.getSensorDataSaver();

        if (manager != null) {

            manager.unregisterListener(
                    readinessSensorListener);

            manager.unregisterListener(saver);

            manager.unregisterListener(
                    imuTextUpdater);
        }

        LocationManager locationManager =
                getLocationManager();

        if (locationManager != null) {

            try {

                locationManager.removeUpdates(
                        readinessLocationListener);

                locationManager.removeUpdates(saver);

                locationManager.removeUpdates(
                        coordinatesTextUpdater);

                locationManager.unregisterGnssStatusCallback(
                        saver.gpsStatusSaver);

                locationManager.unregisterGnssStatusCallback(
                        gpsStatusTextUpdater);

            } catch (RuntimeException ignored) {
            }
        }

        sensorsConnected = false;
    }

    private synchronized void maybeConnectCamera() {

        if (!activityActive
                || cameraOpened
                || cameraOpening
                || !previewAvailable
                || !hasAllPermissions()) {

            return;
        }

        try {

            CameraManager manager =
                    (CameraManager) getSystemService(
                            Context.CAMERA_SERVICE);

            String[] cameraIds =
                    manager.getCameraIdList();

            if (cameraIds.length == 0) {

                persistentError =
                        "NO CAMERA FOUND";

                return;
            }

            String selectedCamera =
                    cameraIds[0];

            for (String id : cameraIds) {

                CameraCharacteristics characteristics =
                        manager.getCameraCharacteristics(id);

                Integer facing =
                        characteristics.get(
                                CameraCharacteristics
                                        .LENS_FACING);

                if (facing != null
                        && facing ==
                        CameraCharacteristics
                                .LENS_FACING_BACK) {

                    selectedCamera = id;

                    break;
                }
            }

            cameraOpening = true;

            manager.openCamera(
                    selectedCamera,
                    cameraCallback,
                    mainHandler);

        } catch (CameraAccessException
                 | RuntimeException e) {

            cameraOpening = false;

            persistentError =
                    "CAMERA CONNECTION ERROR";
        }
    }

    private synchronized void closeCamera() {

        sessionGeneration++;

        readiness.setCameraReady(false);

        sessionReady = false;

        if (cameraCaptureSession != null) {

            cameraCaptureSession.close();

            cameraCaptureSession = null;
        }

        if (cameraDevice != null) {

            cameraDevice.close();

            cameraDevice = null;
        }

        cameraOpened = false;

        cameraOpening = false;

        lastPreviewFrameNanos = 0;
    }

    protected void createCameraSession(
            @NonNull CameraDevice camera,
            @NonNull Collection<Surface> extraSurfaces,
            final @Nullable
            CameraCaptureSession.CaptureCallback
                    captureListener) {

        SurfaceTexture texture =
                videoPreviewTextureView.getSurfaceTexture();

        if (texture == null) {

            stopRecording();

            persistentError =
                    "PREVIEW UNAVAILABLE";

            return;
        }

        final long generation =
                ++sessionGeneration;

        final boolean recordingSession =
                !extraSurfaces.isEmpty();

        sessionReady = false;

        try {

            CamcorderProfile profile =
                    effectiveCamcorderProfile();

            texture.setDefaultBufferSize(
                    profile.videoFrameWidth,
                    profile.videoFrameHeight);

            configureTransform(
                    profile,
                    videoPreviewTextureView.getWidth(),
                    videoPreviewTextureView.getHeight());

            List<Surface> surfaces =
                    new LinkedList<>(extraSurfaces);

            final Surface previewSurface =
                    new Surface(texture);

            surfaces.add(previewSurface);

            CaptureSettings settings =
                    new CaptureSettings(
                            PreferenceManager
                            .getDefaultSharedPreferences(this));

            final CaptureRequest.Builder builder =
                    settings.makeCaptureRequestBuilder(
                            camera,
                            surfaces,
                            getWindowManager()
                            .getDefaultDisplay()
                            .getRotation());

            CameraCaptureSession.StateCallback callback =
                    new CameraCaptureSession.StateCallback() {

                @Override
                public void onConfigured(
                        @NonNull CameraCaptureSession session) {

                    if (!activityActive
                            || generation != sessionGeneration) {

                        session.close();

                        return;
                    }

                    try {

                        cameraCaptureSession = session;

                        session.setRepeatingRequest(
                                builder.build(),
                                captureListener,
                                mainHandler);

                        sessionReady = true;

                        if (recordingSession) {

                            startingRecording = false;

                            recordingConfirmed = false;

                            settingsButton.setEnabled(false);

                            displayStatus(
                                    "VERIFYING RECORDING",
                                    Color.YELLOW);

                            recorder.getSensorDataSaver()
                                    .recordEvent(
                                            "CAPTURE_SESSION_CONFIGURED",
                                            "Waiting for recording health confirmation");
                        }

                    } catch (CameraAccessException
                             | RuntimeException e) {

                        stopRecording();

                        persistentError =
                                "CAPTURE SESSION ERROR";

                        playWarningTone();
                    }
                }

                @Override
                public void onConfigureFailed(
                        @NonNull CameraCaptureSession session) {

                    session.close();

                    if (generation != sessionGeneration) {
                        return;
                    }

                    stopRecording();

                    persistentError =
                            "CAMERA CONFIGURATION FAILED";

                    playWarningTone();
                }

                @Override
                public void onClosed(
                        @NonNull CameraCaptureSession session) {

                    previewSurface.release();
                }
            };

            camera.createCaptureSession(
                    surfaces,
                    callback,
                    mainHandler);

        } catch (CameraAccessException
                 | RuntimeException e) {

            stopRecording();

            persistentError =
                    "SESSION CREATION ERROR";

            playWarningTone();
        }
    }

    private CameraCharacteristics
            getCameraCharacteristics()
            throws CameraAccessException {

        CameraManager manager =
                (CameraManager) getSystemService(
                        Context.CAMERA_SERVICE);

        return manager.getCameraCharacteristics(
                cameraDevice.getId());
    }

    private void configureTransform(
            CamcorderProfile profile,
            int viewWidth,
            int viewHeight) {

        if (viewWidth <= 0 || viewHeight <= 0) {
            return;
        }

        int rotation =
                getWindowManager()
                .getDefaultDisplay()
                .getRotation();

        Matrix transform = new Matrix();

        RectF viewRect =
                new RectF(
                        0,
                        0,
                        viewWidth,
                        viewHeight);

        RectF bufferRect =
                new RectF(
                        0,
                        0,
                        profile.videoFrameHeight,
                        profile.videoFrameWidth);

        if (rotation == Surface.ROTATION_90
                || rotation == Surface.ROTATION_270) {

            bufferRect.offset(
                    viewRect.centerX()
                            - bufferRect.centerX(),
                    viewRect.centerY()
                            - bufferRect.centerY());

            transform.setRectToRect(
                    viewRect,
                    bufferRect,
                    Matrix.ScaleToFit.FILL);

            float scale = Math.max(
                    (float) viewHeight
                            / profile.videoFrameHeight,
                    (float) viewWidth
                            / profile.videoFrameWidth);

            transform.postScale(
                    scale,
                    scale,
                    viewRect.centerX(),
                    viewRect.centerY());

            transform.postRotate(
                    90 * (rotation - 2),
                    viewRect.centerX(),
                    viewRect.centerY());

        } else if (rotation ==
                Surface.ROTATION_180) {

            transform.postRotate(
                    180,
                    viewRect.centerX(),
                    viewRect.centerY());
        }

        videoPreviewTextureView.setTransform(
                transform);
    }

    private LocationManager getLocationManager() {

        return (LocationManager)
                getSystemService(
                        LOCATION_SERVICE);
    }
}
