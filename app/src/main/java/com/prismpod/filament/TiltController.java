package com.prismpod.filament;

import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.view.Surface;
import java.util.function.IntSupplier;

final class TiltController implements SensorEventListener {
    interface Listener {
        void onTilt(double yaw, double pitch);
        void onUnavailable();
    }

    private static final long FRAME_INTERVAL_NS = 33_000_000L;

    private final SensorManager manager;
    private final Sensor sensor;
    private final IntSupplier displayRotation;
    private final Listener listener;
    private final float[] device = new float[9];
    private final float[] screen = new float[9];
    private final float[] baseline = new float[9];
    private boolean requested;
    private boolean foreground;
    private boolean registered;
    private boolean centered;
    private long lastSent;
    private int lastRotation = -1;

    TiltController(SensorManager manager, IntSupplier displayRotation, Listener listener) {
        this.manager = manager;
        this.displayRotation = displayRotation;
        this.listener = listener;
        Sensor relative = manager == null ? null : manager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR);
        sensor = relative == null && manager != null ? manager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) : relative;
    }

    boolean isAvailable() {
        return sensor != null;
    }

    void setEnabled(boolean enabled) {
        requested = enabled && isAvailable();
        centered = false;
        updateRegistration();
    }

    void setForeground(boolean value) {
        foreground = value;
        centered = false;
        updateRegistration();
    }

    private void updateRegistration() {
        if (requested && foreground && !registered) {
            registered = manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME);
            if (!registered) {
                requested = false;
                listener.onUnavailable();
            }
        } else if ((!requested || !foreground) && registered) {
            manager.unregisterListener(this);
            registered = false;
        }
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (!registered) return;
        int rotation = displayRotation.getAsInt();
        if (rotation != lastRotation) {
            lastRotation = rotation;
            centered = false;
        }
        if (centered && event.timestamp - lastSent < FRAME_INTERVAL_NS) return;

        SensorManager.getRotationMatrixFromVector(device, event.values);
        int x = SensorManager.AXIS_X;
        int y = SensorManager.AXIS_Y;
        switch (rotation) {
            case Surface.ROTATION_90:
                x = SensorManager.AXIS_Y;
                y = SensorManager.AXIS_MINUS_X;
                break;
            case Surface.ROTATION_180:
                x = SensorManager.AXIS_MINUS_X;
                y = SensorManager.AXIS_MINUS_Y;
                break;
            case Surface.ROTATION_270:
                x = SensorManager.AXIS_MINUS_Y;
                y = SensorManager.AXIS_X;
                break;
            default:
                break;
        }
        if (!SensorManager.remapCoordinateSystem(device, x, y, screen)) return;
        lastSent = event.timestamp;
        if (!centered) {
            System.arraycopy(screen, 0, baseline, 0, screen.length);
            centered = true;
            listener.onTilt(0, 0);
            return;
        }

        // Project the current screen normal into the orientation at enable time.
        double side = normalAlong(0);
        double up = normalAlong(1);
        double forward = normalAlong(2);
        double yaw = Math.toDegrees(Math.atan2(side, forward));
        double pitch = Math.toDegrees(Math.atan2(up, Math.hypot(side, forward)));
        if (Double.isFinite(yaw) && Double.isFinite(pitch)) listener.onTilt(yaw, pitch);
    }

    private double normalAlong(int axis) {
        return baseline[axis] * screen[2] + baseline[axis + 3] * screen[5] + baseline[axis + 6] * screen[8];
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {}
}
