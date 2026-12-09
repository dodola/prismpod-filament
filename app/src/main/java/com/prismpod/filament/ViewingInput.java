package com.prismpod.filament;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.hardware.SensorManager;
import android.os.Build;
import android.view.Display;
import android.view.Surface;

final class ViewingInput {
    private static final int CAMERA_REQUEST = 5002;

    interface Listener {
        void onObservation(float yaw, float pitch);
        void onFaceStatus(String status);
        default void onTiltAvailability(boolean available) {}
    }

    private final Activity activity;
    private final Listener listener;
    private final FaceTrackingController face;
    private final TiltController tilt;
    private final FaceView faceView = new FaceView();
    private boolean faceRequested;
    private boolean permissionPending;
    private boolean tiltRequested;
    private boolean destroyed;
    private String faceStatus;

    ViewingInput(Activity activity, Listener listener) {
        this.activity = activity;
        this.listener = listener;
        face = new FaceTrackingController(activity, this::displayRotation, new FaceTrackingController.Listener() {
            @Override
            public void onFace(float x, float y, float width) {
                if (!destroyed && faceRequested) faceView.observe(x, y, width);
            }

            @Override
            public void onStatus(String status) {
                cameraStatus(status);
            }
        });
        tilt = new TiltController(activity.getSystemService(SensorManager.class), this::displayRotation,
                new TiltController.Listener() {
                    @Override
                    public void onTilt(double yaw, double pitch) {
                        if (!destroyed && tiltRequested) listener.onObservation((float) yaw, (float) pitch);
                    }

                    @Override
                    public void onUnavailable() {
                        tiltRequested = false;
                        if (!destroyed) listener.onTiltAvailability(false);
                    }
                });
    }

    boolean isFaceAvailable() {
        return face.isAvailable();
    }

    boolean isTiltAvailable() {
        return tilt.isAvailable();
    }

    void setFaceEnabled(boolean enabled) {
        if (destroyed) return;
        if (!enabled) {
            faceRequested = false;
            faceView.reset();
            face.setEnabled(false);
            return;
        }
        if (faceRequested) return;
        if (!isFaceAvailable()) {
            reportFaceStatus("unavailable");
            return;
        }

        if (tiltRequested) setTiltEnabled(false);
        faceRequested = true;
        faceView.reset();
        listener.onObservation(0, 0);
        if (activity.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            face.setEnabled(true);
        } else {
            reportFaceStatus("permission");
            if (!permissionPending) {
                permissionPending = true;
                activity.requestPermissions(new String[]{Manifest.permission.CAMERA}, CAMERA_REQUEST);
            }
        }
    }

    void recenterFace() {
        if (destroyed || !faceRequested) return;
        faceView.reset();
        listener.onObservation(0, 0);
        if (!permissionPending) reportFaceStatus("calibrating");
    }

    void setTiltEnabled(boolean enabled) {
        if (destroyed) return;
        if (enabled && !isTiltAvailable()) {
            listener.onTiltAvailability(false);
            return;
        }
        if (enabled && faceRequested) setFaceEnabled(false);
        tiltRequested = enabled;
        tilt.setEnabled(enabled);
    }

    void resume() {
        if (destroyed) return;
        face.setForeground(true);
        tilt.setForeground(true);
    }

    void pause() {
        if (destroyed) return;
        face.setForeground(false);
        tilt.setForeground(false);
        if (!faceView.calibrated) faceView.reset();
    }

    void destroy() {
        if (destroyed) return;
        pause();
        destroyed = true;
        faceRequested = false;
        tiltRequested = false;
        face.setEnabled(false);
        tilt.setEnabled(false);
    }

    boolean onPermissionResult(int requestCode, int[] results) {
        if (requestCode != CAMERA_REQUEST) return false;
        permissionPending = false;
        if (destroyed || !faceRequested) return true;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            face.setEnabled(true);
        } else {
            faceRequested = false;
            reportFaceStatus("denied");
        }
        return true;
    }

    private void cameraStatus(String status) {
        if (destroyed || (!faceRequested && !"off".equals(status))) return;
        switch (status) {
            case "denied", "error" -> {
                faceRequested = false;
                faceView.reset();
            }
            case "tracking" -> {
                if (!faceView.calibrated) status = "calibrating";
            }
            case "finding" -> {
                if (!faceView.calibrated) faceView.reset();
            }
            default -> {}
        }
        reportFaceStatus(status);
    }

    private void reportFaceStatus(String status) {
        if (status.equals(faceStatus)) return;
        faceStatus = status;
        listener.onFaceStatus(status);
    }

    @SuppressWarnings("deprecation")
    private int displayRotation() {
        Display display = Build.VERSION.SDK_INT >= 30 ? activity.getDisplay() : activity.getWindowManager().getDefaultDisplay();
        return display == null ? Surface.ROTATION_0 : display.getRotation();
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    private static float outsideDeadZone(float value) {
        return Math.copySign(Math.max(0, Math.abs(value) - 0.022f), value);
    }

    private final class FaceView {
        private static final int CALIBRATION_SAMPLES = 6;
        private static final float MAX_CALIBRATION_DRIFT = 0.075f;
        private static final float RESPONSE = 0.24f;

        private boolean calibrated;
        private int count;
        private float firstX;
        private float firstY;
        private float sumX;
        private float sumY;
        private float sumWidth;
        private float originX;
        private float originY;
        private float distanceFactor;
        private float filteredX;
        private float filteredY;

        void reset() {
            calibrated = false;
            count = 0;
            sumX = sumY = sumWidth = 0;
        }

        void observe(float x, float y, float width) {
            if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(width)
                    || x < 0 || x > 1 || y < 0 || y > 1 || width < 0.035f || width > 1) return;
            if (!calibrated) {
                if (count > 0 && Math.hypot(x - firstX, y - firstY) > MAX_CALIBRATION_DRIFT) reset();
                if (count == 0) {
                    firstX = x;
                    firstY = y;
                }
                sumX += x;
                sumY += y;
                sumWidth += width;
                if (++count < CALIBRATION_SAMPLES) return;
                filteredX = originX = sumX / count;
                filteredY = originY = sumY / count;
                distanceFactor = clamp(0.22f / (sumWidth / count), 0.8f, 1.25f);
                calibrated = true;
            }

            filteredX += (x - filteredX) * RESPONSE;
            filteredY += (y - filteredY) * RESPONSE;
            float yaw = clamp(outsideDeadZone(filteredX - originX) * 88f * distanceFactor, -22f, 22f);
            float pitch = clamp(outsideDeadZone(originY - filteredY) * 74f * distanceFactor, -12f, 12f);
            reportFaceStatus("tracking");
            listener.onObservation(yaw, pitch);
        }
    }
}
