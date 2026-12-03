package top.niunaijun.blackbox.bridge;

import android.content.Context;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.view.Display;

/** A private rendering surface owned by one runner lease in the BlackBox server process. */
final class BridgeDisplay implements AutoCloseable {
    private static final int WIDTH = 720;
    private static final int HEIGHT = 1280;
    private volatile boolean paused;
    private final ImageReader frames;
    private final VirtualDisplay virtualDisplay;
    private final PowerManager.WakeLock cpu;

    BridgeDisplay(Context context) {
        cpu = context.getSystemService(PowerManager.class).newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "BlackBoxBridge:headless");
        cpu.setReferenceCounted(false);
        frames = ImageReader.newInstance(WIDTH, HEIGHT, PixelFormat.RGBA_8888, 2);
        try {
            // The broker thread can be waiting for guest UI. Drain on a separate looper.
            Handler main = new Handler(Looper.getMainLooper());
            frames.setOnImageAvailableListener(reader -> {
                try (Image ignored = reader.acquireLatestImage()) {
                    // GuestBridgeUi captures the requested guest window on demand.
                } catch (IllegalStateException closed) {
                    // A final callback may already be queued when the lease ends.
                }
            }, main);
            virtualDisplay = context.getSystemService(DisplayManager.class).createVirtualDisplay(
                    "BlackBox test runner", WIDTH, HEIGHT, 240, frames.getSurface(),
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY, new VirtualDisplay.Callback() {
                        @Override public void onPaused() { paused = true; }
                        @Override public void onResumed() { paused = false; }
                        @Override public void onStopped() { paused = true; }
                    }, main);
            if (virtualDisplay == null) throw new IllegalStateException("Private display unavailable");
        } catch (RuntimeException error) {
            frames.close();
            throw error;
        }
    }

    Display display() {
        return virtualDisplay.getDisplay();
    }

    boolean available() {
        return !paused && display().isValid() && display().getState() != Display.STATE_OFF;
    }

    void keepCpuAwake(long remainingMillis) {
        cpu.acquire(Math.max(1, remainingMillis));
    }

    @Override
    public void close() {
        try {
            virtualDisplay.release();
        } finally {
            frames.close();
            if (cpu.isHeld()) cpu.release();
        }
    }
}
