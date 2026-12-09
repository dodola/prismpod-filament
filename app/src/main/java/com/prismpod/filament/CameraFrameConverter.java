package com.prismpod.filament;

import android.graphics.Rect;
import android.media.Image;

import com.google.mediapipe.framework.image.ByteBufferImageBuilder;
import com.google.mediapipe.framework.image.MPImage;

import java.nio.ByteBuffer;

/** Owned by one capture worker. The next frame reuses the buffer after synchronous VIDEO detection. */
final class CameraFrameConverter {
    static {
        System.loadLibrary("prism_camera");
    }

    private ByteBuffer rgba;
    private ByteBuffer planeCache;

    MPImage convert(Image image, int rotation) {
        Rect crop = image.getCropRect();
        int width = crop.width();
        int height = crop.height();
        int bytes = Math.multiplyExact(Math.multiplyExact(width, height), 4);
        if (rgba == null || rgba.capacity() != bytes) rgba = ByteBuffer.allocateDirect(bytes);
        Image.Plane[] planes = image.getPlanes();
        Image.Plane y = planes[0], u = planes[1], v = planes[2];
        ByteBuffer yBuffer = y.getBuffer().slice(), uBuffer = u.getBuffer().slice(), vBuffer = v.getBuffer().slice();
        int planeBytes = Math.addExact(yBuffer.remaining(), Math.addExact(uBuffer.remaining(), vBuffer.remaining()));
        if (planeCache == null || planeCache.capacity() < planeBytes) planeCache = ByteBuffer.allocateDirect(planeBytes);
        if (!convertPlanes(yBuffer, y.getRowStride(), y.getPixelStride(), uBuffer, u.getRowStride(), u.getPixelStride(),
                vBuffer, v.getRowStride(), v.getPixelStride(), crop.left, crop.top, width, height, rotation, rgba, planeCache)) {
            throw new IllegalArgumentException("Invalid camera YUV planes or crop");
        }
        boolean quarterTurn = rotation == 90 || rotation == 270;
        return new ByteBufferImageBuilder(rgba, quarterTurn ? height : width, quarterTurn ? width : height,
                MPImage.IMAGE_FORMAT_RGBA).build();
    }

    private static native boolean convertPlanes(ByteBuffer y, int yRow, int yStep,
            ByteBuffer u, int uRow, int uStep, ByteBuffer v, int vRow, int vStep,
            int left, int top, int width, int height, int rotation, ByteBuffer rgba, ByteBuffer planeCache);
}
