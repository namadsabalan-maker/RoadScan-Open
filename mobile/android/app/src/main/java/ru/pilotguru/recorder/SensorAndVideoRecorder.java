package ru.pilotguru.recorder;

import android.app.Activity;
import android.content.Context;
import android.hardware.camera2.CameraCharacteristics;
import android.media.CamcorderProfile;
import android.media.MediaRecorder;
import android.media.MediaScannerConnection;
import android.media.MediaMetadataRetriever;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.SystemClock;
import android.support.annotation.NonNull;
import android.util.JsonWriter;
import android.util.Log;
import android.view.Surface;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.UUID;

public class SensorAndVideoRecorder {

    private static final String TAG = "RoadScanRecorder";

    private final Activity parentActivity;
    private final File storageDir;

    private final SensorDataSaver sensorRecorder;
    private final RecordingHealthMonitor healthMonitor;

    private MediaRecorder videoRecorder;

    private File recordingDir;
    private File videoFile;

    private boolean recording = false;
    private boolean mediaRecorderStarted = false;
    private boolean lastRecordingSaved = false;

    private volatile boolean mediaRecorderError = false;

    private String lastError = "";

    private long recordingStartNanos;
    private long recordingEndNanos;
    private long recordingStartUtcMs;

    private long finalVideoBytes;
    private long finalVideoDurationMs;

    private int videoWidth;
    private int videoHeight;
    private int requestedFps;
    private int requestedBitrate;

    public SensorAndVideoRecorder(
            @NonNull Activity parentActivity,
            @NonNull File storageDir) {

        this.parentActivity = parentActivity;
        this.storageDir = storageDir;

        this.sensorRecorder =
                new SensorDataSaver(parentActivity);

        this.healthMonitor =
                new RecordingHealthMonitor(parentActivity);
    }

    public synchronized Surface start(
            @NonNull CamcorderProfile profile,
            TextView textViewFps,
            TextView textViewCamera,
            int displayRotationEnum,
            CameraCharacteristics cameraCharacteristics)
            throws IOException {

        if (recording || sensorRecorder.isRecording()) {

            throw new IllegalStateException(
                    "Recording already active");
        }

        resetSessionState();

        recordingStartUtcMs =
                System.currentTimeMillis();

        String sessionName =
                new SimpleDateFormat(
                        "yyyy_MM_dd-HH_mm_ss_SSS",
                        Locale.US)
                        .format(
                                new Date(
                                        recordingStartUtcMs));

        sessionName += "-"
                + UUID.randomUUID()
                .toString()
                .substring(0, 6);

        recordingDir =
                new File(storageDir, sessionName);

        if (!recordingDir.exists()
                && !recordingDir.mkdirs()) {

            throw new IOException(
                    "Cannot create recording directory");
        }

        videoFile =
                new File(recordingDir, "video.mp4");

        videoWidth = profile.videoFrameWidth;
        videoHeight = profile.videoFrameHeight;
        requestedFps = profile.videoFrameRate;
        requestedBitrate = profile.videoBitRate;

        try {

            videoRecorder = new MediaRecorder();

            videoRecorder.setOnErrorListener(
                    new MediaRecorder.OnErrorListener() {

                @Override
                public void onError(
                        MediaRecorder mr,
                        int what,
                        int extra) {

                    mediaRecorderError = true;

                    lastError =
                            "MediaRecorder error: "
                            + what + "/" + extra;

                    Log.e(TAG, lastError);

                    sensorRecorder.recordEvent(
                            "MEDIA_RECORDER_ERROR",
                            lastError);
                }
            });

            videoRecorder.setOnInfoListener(
                    new MediaRecorder.OnInfoListener() {

                @Override
                public void onInfo(
                        MediaRecorder mr,
                        int what,
                        int extra) {

                    sensorRecorder.recordEvent(
                            "MEDIA_RECORDER_INFO",
                            what + "/" + extra);
                }
            });

            videoRecorder.setVideoSource(
                    MediaRecorder.VideoSource.SURFACE);

            videoRecorder.setOutputFormat(
                    MediaRecorder.OutputFormat.MPEG_4);

            videoRecorder.setVideoFrameRate(
                    profile.videoFrameRate);

            videoRecorder.setVideoSize(
                    profile.videoFrameWidth,
                    profile.videoFrameHeight);

            videoRecorder.setVideoEncodingBitRate(
                    profile.videoBitRate);

            videoRecorder.setVideoEncoder(
                    profile.videoCodec);

            videoRecorder.setMaxDuration(0);

            videoRecorder.setMaxFileSize(0);

            videoRecorder.setOutputFile(
                    videoFile.getAbsolutePath());

            Integer sensorOrientation =
                    cameraCharacteristics.get(
                            CameraCharacteristics
                                    .SENSOR_ORIENTATION);

            if (sensorOrientation != null) {

                int orientation =
                        (sensorOrientation
                        - displayRotationEnum * 90
                        + 360) % 360;

                videoRecorder.setOrientationHint(
                        orientation);
            }

            videoRecorder.prepare();

            Surface recorderSurface =
                    videoRecorder.getSurface();

            sensorRecorder.start(
                    recordingDir,
                    textViewFps,
                    textViewCamera,
                    cameraCharacteristics);

            recordingStartNanos =
                    SystemClock.elapsedRealtimeNanos();

            videoRecorder.start();

            mediaRecorderStarted = true;
            recording = true;

            healthMonitor.begin(
                    videoFile,
                    recordingDir);

            sensorRecorder.recordEvent(
                    "VIDEO_RECORDING_STARTED",
                    videoWidth + "x" + videoHeight
                    + " @ " + requestedFps + " FPS");

            return recorderSurface;

        } catch (IOException e) {

            lastError =
                    String.valueOf(e.getMessage());

            cleanupFailedStart();

            throw e;

        } catch (RuntimeException e) {

            lastError =
                    String.valueOf(e.getMessage());

            cleanupFailedStart();

            throw new IOException(
                    "Cannot start video recording",
                    e);
        }
    }

    private void resetSessionState() {

        recording = false;
        mediaRecorderStarted = false;
        mediaRecorderError = false;
        lastRecordingSaved = false;

        lastError = "";

        recordingStartNanos = 0;
        recordingEndNanos = 0;

        finalVideoBytes = 0;
        finalVideoDurationMs = 0;

        healthMonitor.reset();
    }

    private void cleanupFailedStart() {

        if (mediaRecorderStarted
                && videoRecorder != null) {

            try {

                videoRecorder.stop();

            } catch (RuntimeException ignored) {
            }
        }

        mediaRecorderStarted = false;

        if (sensorRecorder.isRecording()) {

            try {

                sensorRecorder.recordEvent(
                        "RECORDING_START_FAILED",
                        lastError);

                sensorRecorder.stop(parentActivity);

            } catch (RuntimeException ignored) {
            }
        }

        releaseMediaRecorder();

        recording = false;
        lastRecordingSaved = false;

        healthMonitor.finish(false);
    }

    public synchronized void updateHealth(
            boolean gpsValid,
            float gpsAccuracyM,
            boolean requiredSensorsReady) {

        if (!recording) {
            return;
        }

        healthMonitor.update(
                sensorRecorder.getFrameCount(),
                sensorRecorder.getTotalSensorSamples(),
                gpsValid,
                gpsAccuracyM,
                requiredSensorsReady,
                sensorRecorder.hasWriteError()
                        || mediaRecorderError);
    }

    public synchronized void stop(
            @NonNull Context context) {

        if (!recording
                && !sensorRecorder.isRecording()) {

            return;
        }

        healthMonitor.setStopping();

        boolean stopSuccessful = true;

        recordingEndNanos =
                SystemClock.elapsedRealtimeNanos();

        if (mediaRecorderStarted
                && videoRecorder != null) {

            try {

                videoRecorder.stop();

            } catch (RuntimeException e) {

                stopSuccessful = false;

                lastError =
                        "Video finalization failed: "
                        + e.getMessage();

                Log.e(TAG, lastError, e);
            }
        }

        mediaRecorderStarted = false;

        releaseMediaRecorder();

        if (sensorRecorder.isRecording()) {

            try {

                sensorRecorder.recordEvent(
                        "VIDEO_RECORDING_STOPPED",
                        stopSuccessful
                        ? "Recorder stopped"
                        : lastError);

                sensorRecorder.stop(context);

            } catch (RuntimeException e) {

                stopSuccessful = false;

                lastError =
                        "Sensor finalization failed: "
                        + e.getMessage();

                Log.e(TAG, lastError, e);
            }
        }

        recording = false;

        boolean videoValid =
                validateVideoFile();

        lastRecordingSaved =
                stopSuccessful
                && videoValid
                && !mediaRecorderError
                && !sensorRecorder.hasWriteError();

        try {

            writeRecordingReport();

        } catch (IOException |
                 RuntimeException e) {

            lastRecordingSaved = false;

            lastError =
                    "Report writing failed: "
                    + e.getMessage();

            Log.e(TAG, lastError, e);
        }

        healthMonitor.finish(
                lastRecordingSaved);

        scanOutputFiles(context);

        if (lastRecordingSaved) {

            Toast.makeText(
                    context,
                    "RoadScan: recording saved",
                    Toast.LENGTH_SHORT)
                    .show();

        } else {

            Toast.makeText(
                    context,
                    "RoadScan: recording incomplete. "
                    + "Check output report.",
                    Toast.LENGTH_LONG)
                    .show();

            throw new IllegalStateException(
                    lastError.isEmpty()
                    ? "Recording validation failed"
                    : lastError);
        }
    }

    private void releaseMediaRecorder() {

        if (videoRecorder == null) {
            return;
        }

        try {

            videoRecorder.reset();

        } catch (RuntimeException e) {

            Log.w(TAG, "Recorder reset failed", e);
        }

        try {

            videoRecorder.release();

        } catch (RuntimeException e) {

            Log.w(TAG, "Recorder release failed", e);
        }

        videoRecorder = null;
    }

    private boolean validateVideoFile() {

        if (videoFile == null
                || !videoFile.exists()) {

            lastError = "Video file not found";

            return false;
        }

        finalVideoBytes = videoFile.length();

        if (finalVideoBytes <= 0) {

            lastError = "Video file is empty";

            return false;
        }

        MediaMetadataRetriever retriever =
                new MediaMetadataRetriever();

        MediaExtractor extractor =
                new MediaExtractor();

        try {

            retriever.setDataSource(
                    videoFile.getAbsolutePath());

            String duration =
                    retriever.extractMetadata(
                            MediaMetadataRetriever
                            .METADATA_KEY_DURATION);

            if (duration == null) {

                lastError = "Video duration unavailable";

                return false;
            }

            finalVideoDurationMs =
                    Long.parseLong(duration);

            if (finalVideoDurationMs <= 0) {

                lastError = "Invalid video duration";

                return false;
            }

            extractor.setDataSource(
                    videoFile.getAbsolutePath());

            boolean videoTrackFound = false;
            boolean videoSampleFound = false;

            for (int i = 0;
                 i < extractor.getTrackCount();
                 i++) {

                MediaFormat format =
                        extractor.getTrackFormat(i);

                String mime =
                        format.getString(
                                MediaFormat.KEY_MIME);

                if (mime != null
                        && mime.startsWith("video/")) {

                    videoTrackFound = true;

                    extractor.selectTrack(i);

                    videoSampleFound =
                            extractor.getSampleTime() >= 0;

                    break;
                }
            }

            if (!videoTrackFound) {

                lastError = "No video track found";

                return false;
            }

            if (!videoSampleFound) {

                lastError = "No video sample found";

                return false;
            }

            return true;

        } catch (Exception e) {

            lastError =
                    "MP4 validation failed: "
                    + e.getMessage();

            Log.e(TAG, lastError, e);

            return false;

        } finally {

            try {

                retriever.release();

            } catch (Exception ignored) {
            }

            try {

                extractor.release();

            } catch (Exception ignored) {
            }
        }
    }

    private void writeRecordingReport()
            throws IOException {

        if (recordingDir == null) {
            return;
        }

        File reportFile =
                new File(
                        recordingDir,
                        "recording_validation.json");

        try (JsonWriter writer =
                     new JsonWriter(
                             new BufferedWriter(
                                     new FileWriter(
                                             reportFile)))) {

            writer.setIndent("  ");

            writer.beginObject();

            writer.name("application")
                    .value("RoadScan Open");

            writer.name("recording_saved")
                    .value(lastRecordingSaved);

            writer.name("video_file")
                    .value("video.mp4");

            writer.name("video_size_bytes")
                    .value(finalVideoBytes);

            writer.name("video_duration_ms")
                    .value(finalVideoDurationMs);

            writer.name("width")
                    .value(videoWidth);

            writer.name("height")
                    .value(videoHeight);

            writer.name("requested_fps")
                    .value(requestedFps);

            writer.name("requested_bitrate")
                    .value(requestedBitrate);

            writer.name("start_utc_ms")
                    .value(recordingStartUtcMs);

            writer.name("start_elapsed_ns")
                    .value(recordingStartNanos);

            writer.name("end_elapsed_ns")
                    .value(recordingEndNanos);

            writer.name("camera_frames")
                    .value(sensorRecorder.getFrameCount());

            writer.name("gps_samples")
                    .value(sensorRecorder.getGpsCount());

            writer.name("sensor_samples")
                    .value(
                            sensorRecorder
                            .getTotalSensorSamples());

            writer.name("data_write_error")
                    .value(
                            sensorRecorder
                            .hasWriteError());

            writer.name("media_recorder_error")
                    .value(mediaRecorderError);

            writer.name("error_message")
                    .value(lastError);

            writer.endObject();
        }
    }

    private void scanOutputFiles(Context context) {

        if (recordingDir == null) {
            return;
        }

        File[] files = recordingDir.listFiles();

        if (files == null) {
            return;
        }

        String[] paths = new String[files.length];

        for (int i = 0; i < files.length; i++) {

            paths[i] =
                    files[i].getAbsolutePath();
        }

        MediaScannerConnection.scanFile(
                context,
                paths,
                null,
                null);
    }

    public synchronized boolean isRecording() {

        return recording;
    }

    public SensorDataSaver getSensorDataSaver() {

        return sensorRecorder;
    }

    public RecordingHealthMonitor getHealthMonitor() {

        return healthMonitor;
    }

    public synchronized File getVideoFile() {

        return videoFile;
    }

    public synchronized File getRecordingDirectory() {

        return recordingDir;
    }

    public synchronized long getVideoSizeBytes() {

        return videoFile == null
                ? 0
                : videoFile.length();
    }

    public synchronized boolean hasRecordingError() {

        return mediaRecorderError
                || sensorRecorder.hasWriteError();
    }

    public synchronized boolean wasLastRecordingSaved() {

        return lastRecordingSaved;
    }

    public synchronized String getLastError() {

        return lastError;
    }

    public synchronized long getRecordingDurationMs() {

        if (recordingStartNanos == 0) {
            return 0;
        }

        long end = recording
                ? SystemClock.elapsedRealtimeNanos()
                : recordingEndNanos;

        return Math.max(
                0,
                (end - recordingStartNanos)
                / 1000000L);
    }

    public synchronized String getHealthStatusJson() {

        return healthMonitor.toStatusJson();
    }
}
