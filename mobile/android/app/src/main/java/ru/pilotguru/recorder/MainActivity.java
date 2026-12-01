package ru.pilotguru.recorder;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.graphics.Color;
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
import android.media.CamcorderProfile;
import android.media.AudioManager;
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
import android.view.TextureView.SurfaceTextureListener;
import android.view.WindowManager;
import android.view.View;
import android.widget.ImageButton;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static ru.pilotguru.recorder.SettingsConstants.PREF_LOG_PRESSURES;

public class MainActivity extends Activity {

    private static final int REQUEST_ALL_PERMISSIONS = 200;

    private static final String[] necessaryPermissions = {
        Manifest.permission.CAMERA,
        Manifest.permission.WRITE_EXTERNAL_STORAGE,
        Manifest.permission.ACCESS_FINE_LOCATION
    };

    private static final long FRAME_TIMEOUT_NS =
            3000000000L;

    private static final long CHECK_INTERVAL_MS = 500;

    private final RecordingReadiness readiness =
            new RecordingReadiness();

    private final Handler readinessHandler =
            new Handler(Looper.getMainLooper());

    private boolean activityActive = false;
    private boolean sensorsConnected = false;
    private boolean isPreviewTextureAvailable = false;
    private boolean isCameraOpened = false;
    private boolean cameraOpening = false;
    private boolean sessionReady = false;
    private boolean startingRecording = false;
    private boolean recordingConfirmed = false;
    private boolean warningActive = false;

    private long lastPreviewFrameNanos = 0;
    private long recordingStartNanos = 0;
    private long sessionGeneration = 0;

    private String lastDisplayedStatus = "";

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

    private final Runnable readinessMonitor = new Runnable() {

        @Override
        public void run() {

            if (!activityActive) {
                return;
            }

            updateRecordingStatus();

            readinessHandler.postDelayed(
                    this,
                    CHECK_INTERVAL_MS);
        }
    };

    private final SurfaceTextureListener textureStatusListener =
            new SurfaceTextureListener() {

        @Override
        public void onSurfaceTextureAvailable(
                SurfaceTexture surface,
                int width,
                int height) {

            isPreviewTextureAvailable = true;
            maybeConnectAllSensors();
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

            isPreviewTextureAvailable = false;

            readiness.setCameraReady(false);
            readiness.cancelStart();

            maybeStopRecording();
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

    private final CameraDevice.StateCallback cameraStateCallback =
            new CameraDevice.StateCallback() {

        @Override
        public void onOpened(@NonNull CameraDevice camera) {

            cameraOpening = false;

            if (!activityActive ||
                    !isPreviewTextureAvailable) {

                camera.close();
                return;
            }

            cameraDevice = camera;
            isCameraOpened = true;

            createCameraSession(
                    camera,
                    Collections.<Surface>emptyList(),
                    null);
        }

        @Override
        public void onDisconnected(
                @NonNull CameraDevice camera) {

            readiness.cancelStart();
            readiness.setCameraReady(false);

            maybeStopRecording();
            camera.close();

            cameraDevice = null;
            isCameraOpened = false;
            cameraOpening = false;
            sessionReady = false;

            displayStatus(
                    "CAMERA DISCONNECTED",
                    Color.RED);
        }

        @Override
        public void onError(
                @NonNull CameraDevice camera,
                int error) {

            readiness.cancelStart();
            readiness.setCameraReady(false);

            maybeStopRecording();
            camera.close();

            cameraDevice = null;
            isCameraOpened = false;
            cameraOpening = false;
            sessionReady = false;

            displayStatus(
                    "CAMERA ERROR: " + error,
                    Color.RED);

            playWarningTone();
        }
    };

    private CamcorderProfile effectiveCamcorderProfile() {

        CaptureSettings captureSettings =
                new CaptureSettings(
                        PreferenceManager
                                .getDefaultSharedPreferences(this));

        return captureSettings.getSupportedQualityProfile();
    }

    private void displayStatus(String status, int color) {

        if (textViewElm327 != null) {

            textViewElm327.setText(
                    "ROADSCAN: " + status);

            textViewElm327.setTextColor(color);
        }

        if (!status.equals(lastDisplayedStatus)) {

            lastDisplayedStatus = status;
        }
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
                    400);
        }
    }

    private void updateRecordingStatus() {

        long now = SystemClock.elapsedRealtimeNanos();

        boolean cameraFramesFresh =
                lastPreviewFrameNanos > 0
                && now - lastPreviewFrameNanos
                <= FRAME_TIMEOUT_NS;

        readiness.setCameraReady(
                isCameraOpened
                && sessionReady
                && cameraFramesFresh);

        if (storageDir.exists()) {

            readiness.setFreeStorageBytes(
                    storageDir.getUsableSpace());

        } else {

            readiness.setFreeStorageBytes(
                    Environment
                    .getExternalStorageDirectory()
                    .getUsableSpace());
        }

        if (startingRecording) {

            displayStatus(
                    "STARTING CAMERA",
                    Color.YELLOW);

            return;
        }

        if (recorder.isRecording()) {

            if (!recordingConfirmed) {

                displayStatus(
                        "WAITING FOR RECORDING FRAMES",
                        Color.YELLOW);

                return;
            }

            if (!cameraFramesFresh) {

                displayStatus(
                        "WARNING: CAMERA PREVIEW LOST",
                        Color.RED);

                if (!warningActive) {
                    playWarningTone();
                }

                warningActive = true;

                return;
            }

            if (!readiness.isGpsReady()) {

                displayStatus(
                        "REC - WARNING: GPS LOST",
                        Color.rgb(255, 165, 0));

                if (!warningActive) {
                    playWarningTone();
                }

                warningActive = true;

                return;
            }

            if (!readiness.areSensorsReady()) {

                displayStatus(
                        "REC - SENSOR WARNING",
                        Color.rgb(255, 165, 0));

                if (!warningActive) {
                    playWarningTone();
                }

                warningActive = true;

                return;
            }

            if (!readiness.isStorageReady()) {

                displayStatus(
                        "REC - LOW STORAGE",
                        Color.RED);

                if (!warningActive) {
                    playWarningTone();
                }

                warningActive = true;

                return;
            }

            warningActive = false;

            long elapsedSeconds =
                    TimeUnit.NANOSECONDS.toSeconds(
                            now - recordingStartNanos);

            long hours = elapsedSeconds / 3600;
            long minutes = (elapsedSeconds % 3600) / 60;
            long seconds = elapsedSeconds % 60;

            String duration = String.format(
                    java.util.Locale.US,
                    "%02d:%02d:%02d",
                    hours,
                    minutes,
                    seconds);

            displayStatus(
                    "REC " + duration + " | GPS OK",
                    Color.RED);

            return;
        }

        if (readiness.shouldStart()) {

            readiness.cancelStart();
            startActualRecording();

            return;
        }

        if (readiness.isStartRequested()) {

            displayStatus(
                    readiness.getStatus(),
                    Color.YELLOW);

            return;
        }

        if (readiness.isReady()) {

            displayStatus(
                    "READY",
                    Color.GREEN);

        } else {

            displayStatus(
                    readiness.getStatus(),
                    Color.YELLOW);
        }
    }

    private void requestStartRecording() {

        if (!activityActive ||
                recorder.isRecording() ||
                startingRecording) {
            return;
        }

        readiness.requestStart();

        settingsButton.setEnabled(false);

        Toast.makeText(
                this,
                "Waiting for valid GPS and sensors",
                Toast.LENGTH_SHORT).show();

        updateRecordingStatus();
    }

    private void cancelStartRecording() {

        readiness.cancelStart();

        settingsButton.setEnabled(true);

        takePictureButton.setImageResource(
                R.mipmap.icon_rec);

        Toast.makeText(
                this,
                "Start request cancelled",
                Toast.LENGTH_SHORT).show();
    }

    private void startActualRecording() {

        if (!activityActive ||
                !readiness.isReady() ||
                startingRecording ||
                recorder.isRecording() ||
                cameraDevice == null ||
                cameraCaptureSession == null) {

            readiness.requestStart();

            return;
        }

        startingRecording = true;
        recordingConfirmed = false;
        warningActive = false;
        sessionReady = false;

        displayStatus(
                "STARTING RECORDING",
                Color.YELLOW);

        try {

            cameraCaptureSession.stopRepeating();
            cameraCaptureSession.close();
            cameraCaptureSession = null;

            final int displayRotation =
                    getWindowManager()
                    .getDefaultDisplay()
                    .getRotation();

            final Surface videoRecorderSurface =
                    recorder.start(
                            effectiveCamcorderProfile(),
                            textViewFps,
                            textViewCamera,
                            displayRotation,
                            getCameraCharacteristics());

            createCameraSession(
                    cameraDevice,
                    Collections.singletonList(
                            videoRecorderSurface),
                    recorder.getSensorDataSaver());

        } catch (CameraAccessException |
                 IOException |
                 RuntimeException e) {

            startingRecording = false;
            recordingConfirmed = false;

            readiness.cancelStart();

            displayStatus(
                    "RECORDING START ERROR",
                    Color.RED);

            playWarningTone();

            maybeStopRecording();

            Toast.makeText(
                    this,
                    String.valueOf(e.getMessage()),
                    Toast.LENGTH_LONG).show();

            if (cameraDevice != null &&
                    activityActive) {

                createCameraSession(
                        cameraDevice,
                        Collections.<Surface>emptyList(),
                        null);
            }
        }
    }

    private void maybeStopRecording() {

        readiness.cancelStart();

        startingRecording = false;
        recordingConfirmed = false;
        warningActive = false;

        sessionGeneration++;

        if (recorder.isRecording()) {

            displayStatus(
                    "STOPPING - SAVING FILES",
                    Color.CYAN);

            if (cameraCaptureSession != null) {

                try {

                    cameraCaptureSession.stopRepeating();

                } catch (CameraAccessException |
                         IllegalStateException e) {
                }

                cameraCaptureSession.close();
                cameraCaptureSession = null;
            }

            try {

                recorder.stop(this);

                playStopTone();

                Toast.makeText(
                        this,
                        "Recording stopped",
                        Toast.LENGTH_LONG).show();

            } catch (RuntimeException e) {

                displayStatus(
                        "ERROR SAVING RECORDING",
                        Color.RED);

                playWarningTone();
            }
        }

        sessionReady = false;

        if (takePictureButton != null) {

            takePictureButton.setImageResource(
                    R.mipmap.icon_rec);
        }

        if (settingsButton != null) {

            settingsButton.setEnabled(true);
        }
    }

    private final View.OnClickListener recordButtonListener =
            new View.OnClickListener() {

        @Override
        public void onClick(View v) {

            if (recorder.isRecording() ||
                    startingRecording) {

                maybeStopRecording();

                if (cameraDevice != null &&
                        activityActive) {

                    createCameraSession(
                            cameraDevice,
                            Collections.<Surface>emptyList(),
                            null);
                }

            } else if (readiness.isStartRequested()) {

                cancelStartRecording();

            } else {

                requestStartRecording();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {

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

            toneGenerator = new ToneGenerator(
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
                        TimeUnit.MILLISECONDS.toNanos(500),
                        textViewIMU);

        takePictureButton.setOnClickListener(
                recordButtonListener);

        settingsButton.setOnClickListener(
                new View.OnClickListener() {

            @Override
            public void onClick(View v) {

                if (!recorder.isRecording() &&
                        !startingRecording &&
                        !readiness.isStartRequested()) {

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

        lastPreviewFrameNanos = 0;

        videoPreviewTextureView
                .setSurfaceTextureListener(
                        textureStatusListener);

        isPreviewTextureAvailable =
                videoPreviewTextureView.isAvailable();

        List<String> lackingPermissions =
                new LinkedList<>();

        for (String permission : necessaryPermissions) {

            if (ContextCompat.checkSelfPermission(
                    this,
                    permission)
                    != PackageManager.PERMISSION_GRANTED) {

                lackingPermissions.add(permission);
            }
        }

        if (!lackingPermissions.isEmpty()) {

            ActivityCompat.requestPermissions(
                    this,
                    lackingPermissions.toArray(
                            new String[0]),
                    REQUEST_ALL_PERMISSIONS);

        } else {

            maybeConnectAllSensors();
            maybeConnectCamera();
        }

        readinessHandler.removeCallbacks(
                readinessMonitor);

        readinessHandler.post(
                readinessMonitor);
    }

    @Override
    protected void onResume() {

        super.onResume();

        maybeConnectAllSensors();
        maybeConnectCamera();
    }

    @Override
    protected void onStop() {

        activityActive = false;

        readinessHandler.removeCallbacks(
                readinessMonitor);

        readiness.cancelStart();

        maybeStopRecording();

        disconnectSensors();

        closeCamera();

        readiness.reset();

        super.onStop();
    }

    @Override
    protected void onDestroy() {

        readinessHandler.removeCallbacksAndMessages(null);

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

        if (requestCode == REQUEST_ALL_PERMISSIONS) {

            if (!isHaveAllPermissions()) {

                displayStatus(
                        "PERMISSIONS REQUIRED",
                        Color.RED);

                return;
            }

            maybeConnectAllSensors();
            maybeConnectCamera();
        }
    }

    private synchronized void maybeConnectAllSensors() {

        if (!activityActive ||
                sensorsConnected ||
                !isHaveAllPermissions()) {
            return;
        }

        SensorDataSaver dataSaver =
                recorder.getSensorDataSaver();

        SensorManager sm =
                (SensorManager) getSystemService(
                        Context.SENSOR_SERVICE);

        if (sm != null) {

            int[] requiredTypes = {
                Sensor.TYPE_ACCELEROMETER,
                Sensor.TYPE_GYROSCOPE
            };

            for (int type : requiredTypes) {

                Sensor sensor = sm.getDefaultSensor(type);

                if (sensor != null) {

                    readiness.requireSensor(type);

                    sm.registerListener(
                            readinessSensorListener,
                            sensor,
                            SensorManager.SENSOR_DELAY_GAME);

                    sm.registerListener(
                            dataSaver,
                            sensor,
                            SensorManager.SENSOR_DELAY_FASTEST);

                    sm.registerListener(
                            imuTextUpdater,
                            sensor,
                            SensorManager.SENSOR_DELAY_NORMAL);
                }
            }

            SharedPreferences prefs =
                    PreferenceManager
                    .getDefaultSharedPreferences(this);

            if (prefs.getBoolean(
                    PREF_LOG_PRESSURES,
                    false)) {

                Sensor pressure =
                        sm.getDefaultSensor(
                                Sensor.TYPE_PRESSURE);

                if (pressure != null) {

                    sm.registerListener(
                            dataSaver,
                            pressure,
                            SensorManager.SENSOR_DELAY_NORMAL);
                }
            }
        }

        LocationManager lm = getLocationManager();

        if (lm != null) {

            try {

                lm.requestLocationUpdates(
                        LocationManager.GPS_PROVIDER,
                        0L,
                        0.0f,
                        readinessLocationListener);

                lm.requestLocationUpdates(
                        LocationManager.GPS_PROVIDER,
                        0L,
                        0.0f,
                        dataSaver);

                lm.requestLocationUpdates(
                        LocationManager.GPS_PROVIDER,
                        500L,
                        0.0f,
                        coordinatesTextUpdater);

                lm.registerGnssStatusCallback(
                        dataSaver.gpsStatusSaver);

                lm.registerGnssStatusCallback(
                        gpsStatusTextUpdater);

            } catch (SecurityException |
                     IllegalArgumentException e) {

                readiness.resetGps();

                displayStatus(
                        "GPS UNAVAILABLE",
                        Color.YELLOW);
            }
        }

        sensorsConnected = true;
    }

    private synchronized void disconnectSensors() {

        SensorManager sm =
                (SensorManager) getSystemService(
                        Context.SENSOR_SERVICE);

        SensorDataSaver dataSaver =
                recorder.getSensorDataSaver();

        if (sm != null) {

            sm.unregisterListener(dataSaver);
            sm.unregisterListener(imuTextUpdater);
            sm.unregisterListener(readinessSensorListener);
        }

        LocationManager lm = getLocationManager();

        if (lm != null) {

            try {

                lm.removeUpdates(dataSaver);
                lm.removeUpdates(coordinatesTextUpdater);
                lm.removeUpdates(readinessLocationListener);

                lm.unregisterGnssStatusCallback(
                        gpsStatusTextUpdater);

                lm.unregisterGnssStatusCallback(
                        dataSaver.gpsStatusSaver);

            } catch (RuntimeException e) {
            }
        }

        sensorsConnected = false;
    }

    private synchronized void maybeConnectCamera() {

        if (!activityActive ||
                isCameraOpened ||
                cameraOpening ||
                !isPreviewTextureAvailable ||
                !isHaveAllPermissions()) {

            return;
        }

        try {

            CameraManager cameraManager =
                    (CameraManager) getSystemService(
                            Context.CAMERA_SERVICE);

            String[] cameraIds =
                    cameraManager.getCameraIdList();

            if (cameraIds.length == 0) {

                displayStatus(
                        "NO CAMERA FOUND",
                        Color.RED);

                return;
            }

            String selectedCamera = cameraIds[0];

            for (String id : cameraIds) {

                CameraCharacteristics characteristics =
                        cameraManager.getCameraCharacteristics(id);

                Integer facing = characteristics.get(
                        CameraCharacteristics.LENS_FACING);

                if (facing != null &&
                        facing ==
                        CameraCharacteristics.LENS_FACING_BACK) {

                    selectedCamera = id;
                    break;
                }
            }

            cameraOpening = true;

            cameraManager.openCamera(
                    selectedCamera,
                    cameraStateCallback,
                    readinessHandler);

        } catch (CameraAccessException |
                 SecurityException e) {

            cameraOpening = false;

            displayStatus(
                    "CAMERA CONNECTION ERROR",
                    Color.RED);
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

        isCameraOpened = false;
        cameraOpening = false;
        lastPreviewFrameNanos = 0;
    }

    private boolean isHaveAllPermissions() {

        for (String permission : necessaryPermissions) {

            if (ContextCompat.checkSelfPermission(
                    this,
                    permission)
                    != PackageManager.PERMISSION_GRANTED) {

                return false;
            }
        }

        return true;
    }

    protected void createCameraSession(
            @NonNull CameraDevice camera,
            @NonNull Collection<Surface> nonPreviewSurfaces,
            final @Nullable CameraCaptureSession.CaptureCallback
                    captureListener) {

        final SurfaceTexture texture =
                videoPreviewTextureView.getSurfaceTexture();

        if (texture == null) {

            startingRecording = false;

            maybeStopRecording();

            displayStatus(
                    "PREVIEW UNAVAILABLE",
                    Color.RED);

            return;
        }

        final long generation = ++sessionGeneration;

        final boolean recordingSession =
                !nonPreviewSurfaces.isEmpty();

        sessionReady = false;

        try {

            final CamcorderProfile profile =
                    effectiveCamcorderProfile();

            texture.setDefaultBufferSize(
                    profile.videoFrameWidth,
                    profile.videoFrameHeight);

            configureTransform(
                    profile,
                    videoPreviewTextureView.getWidth(),
                    videoPreviewTextureView.getHeight());

            final List<Surface> surfaces =
                    new LinkedList<>(nonPreviewSurfaces);

            surfaces.add(new Surface(texture));

            CaptureSettings captureSettings =
                    new CaptureSettings(
                            PreferenceManager
                            .getDefaultSharedPreferences(this));

            final CaptureRequest.Builder requestBuilder =
                    captureSettings.makeCaptureRequestBuilder(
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

                    if (!activityActive ||
                            generation != sessionGeneration) {

                        session.close();

                        return;
                    }

                    try {

                        cameraCaptureSession = session;

                        session.setRepeatingRequest(
                                requestBuilder.build(),
                                captureListener,
                                readinessHandler);

                        sessionReady = true;

                        if (recordingSession) {

                            startingRecording = false;
                            recordingConfirmed = true;

                            recordingStartNanos =
                                    SystemClock
                                    .elapsedRealtimeNanos();

                            takePictureButton.setImageResource(
                                    R.mipmap.icon_rec_on);

                            settingsButton.setEnabled(false);

                            playStartTone();

                            Toast.makeText(
                                    MainActivity.this,
                                    "RoadScan recording started",
                                    Toast.LENGTH_SHORT).show();
                        }

                    } catch (CameraAccessException |
                             IllegalStateException e) {

                        startingRecording = false;

                        maybeStopRecording();

                        displayStatus(
                                "CAPTURE SESSION ERROR",
                                Color.RED);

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

                    sessionReady = false;
                    startingRecording = false;

                    maybeStopRecording();

                    displayStatus(
                            "CAMERA CONFIGURATION FAILED",
                            Color.RED);

                    playWarningTone();
                }
            };

            camera.createCaptureSession(
                    surfaces,
                    callback,
                    readinessHandler);

        } catch (CameraAccessException |
                 RuntimeException e) {

            startingRecording = false;

            maybeStopRecording();

            displayStatus(
                    "SESSION CREATION ERROR",
                    Color.RED);

            playWarningTone();
        }
    }

    private CameraCharacteristics getCameraCharacteristics()
            throws CameraAccessException {

        CameraManager cameraManager =
                (CameraManager) getSystemService(
                        Context.CAMERA_SERVICE);

        return cameraManager.getCameraCharacteristics(
                cameraDevice.getId());
    }

    private void configureTransform(
            CamcorderProfile profile,
            int viewWidth,
            int viewHeight) {

        final int rotation =
                getWindowManager()
                .getDefaultDisplay()
                .getRotation();

        final Matrix transform = new Matrix();

        final RectF viewRect =
                new RectF(
                        0,
                        0,
                        viewWidth,
                        viewHeight);

        final RectF bufferRect =
                new RectF(
                        0,
                        0,
                        profile.videoFrameHeight,
                        profile.videoFrameWidth);

        if (rotation == Surface.ROTATION_90 ||
                rotation == Surface.ROTATION_270) {

            bufferRect.offset(
                    viewRect.centerX() -
                            bufferRect.centerX(),
                    viewRect.centerY() -
                            bufferRect.centerY());

            transform.setRectToRect(
                    viewRect,
                    bufferRect,
                    Matrix.ScaleToFit.FILL);

            float scale = Math.max(
                    (float) viewHeight /
                            profile.videoFrameHeight,
                    (float) viewWidth /
                            profile.videoFrameWidth);

            transform.postScale(
                    scale,
                    scale,
                    viewRect.centerX(),
                    viewRect.centerY());

            transform.postRotate(
                    90 * (rotation - 2),
                    viewRect.centerX(),
                    viewRect.centerY());

        } else if (rotation == Surface.ROTATION_180) {

            transform.postRotate(
                    180,
                    viewRect.centerX(),
                    viewRect.centerY());
        }

        videoPreviewTextureView.setTransform(transform);
    }

    private LocationManager getLocationManager() {

        return (LocationManager) getSystemService(
                LOCATION_SERVICE);
    }
}
