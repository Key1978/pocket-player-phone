package com.pocketplayer.app;

import android.content.Context;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.audiofx.Visualizer;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

/**
 * Beat light: listens to what the phone is playing (Android's built-in audio visualizer) and flashes
 * the camera light on the back of the phone on each bass beat. Runs natively, so it keeps working
 * with the screen off or the app in the background.
 */
public class BeatLight {

    private static BeatLight instance;
    public static synchronized BeatLight get() { if (instance == null) instance = new BeatLight(); return instance; }

    private HandlerThread thread;
    private Handler handler;
    private Visualizer vis;
    private CameraManager cameras;
    private String torchId;
    private int maxStrength = 1;
    private volatile boolean torchOn = false;
    private double avg = 0, sensitivity = 1.45;
    private long lastBeat = 0;
    private final Runnable lightOff = this::off;

    /** Returns "" when started, otherwise a short reason: "noflash" or "visualizer". */
    public synchronized String start(Context ctx, double sens) {
        sensitivity = sens;
        if (vis != null) return "";
        try {
            cameras = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
            torchId = null;
            for (String id : cameras.getCameraIdList()) {
                CameraCharacteristics c = cameras.getCameraCharacteristics(id);
                Boolean flash = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                if (flash != null && flash) {
                    if (torchId == null || (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK)) {
                        torchId = id;
                        maxStrength = 1;
                        if (Build.VERSION.SDK_INT >= 33) {
                            Integer m = c.get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL);
                            if (m != null && m > 1) maxStrength = m;
                        }
                    }
                }
            }
        } catch (Exception e) { torchId = null; }
        if (torchId == null) return "noflash";

        thread = new HandlerThread("pocket-beat");
        thread.start();
        handler = new Handler(thread.getLooper());
        final String[] err = {""};
        final Object lock = new Object();
        final boolean[] done = {false};
        handler.post(() -> {
            try {
                Visualizer v = new Visualizer(0);
                v.setEnabled(false);
                int[] range = Visualizer.getCaptureSizeRange();
                v.setCaptureSize(Math.max(range[0], Math.min(range[1], 1024)));
                v.setScalingMode(Visualizer.SCALING_MODE_NORMALIZED);
                v.setDataCaptureListener(new Visualizer.OnDataCaptureListener() {
                    @Override public void onWaveFormDataCapture(Visualizer vz, byte[] w, int rate) { }
                    @Override public void onFftDataCapture(Visualizer vz, byte[] fft, int rate) { onFft(fft, rate); }
                }, Math.min(Visualizer.getMaxCaptureRate(), 20000), false, true);
                v.setEnabled(true);
                vis = v;
            } catch (Throwable t) { err[0] = "visualizer"; }
            synchronized (lock) { done[0] = true; lock.notifyAll(); }
        });
        synchronized (lock) { long end = SystemClock.uptimeMillis() + 3000; while (!done[0] && SystemClock.uptimeMillis() < end) { try { lock.wait(200); } catch (InterruptedException e) { break; } } }
        if (!err[0].isEmpty() || vis == null) { stop(); return err[0].isEmpty() ? "visualizer" : err[0]; }
        return "";
    }

    public synchronized void setSensitivity(double s) { sensitivity = s; }

    public synchronized void stop() {
        final Visualizer v = vis; vis = null;
        if (handler != null) {
            handler.removeCallbacksAndMessages(null);
            handler.post(() -> { try { if (v != null) { v.setEnabled(false); v.release(); } } catch (Throwable t) { /* ignore */ } off(); });
        }
        if (thread != null) thread.quitSafely();
        thread = null; handler = null; avg = 0;
    }

    public boolean running() { return vis != null; }

    /* called about 20 times a second with the frequency spectrum of what's playing */
    private void onFft(byte[] fft, int rateMilliHz) {
        if (fft == null || fft.length < 8) return;
        int n = fft.length;
        double binHz = (rateMilliHz / 1000.0) / n;
        int lo = Math.max(1, (int) Math.floor(40 / binHz)), hi = Math.min(n / 2 - 1, Math.max(lo, (int) Math.ceil(180 / binHz)));
        double e = 0;
        for (int k = lo; k <= hi; k++) { double re = fft[2 * k], im = fft[2 * k + 1]; e += re * re + im * im; }
        e /= (hi - lo + 1);
        long now = SystemClock.uptimeMillis();
        boolean beat = avg > 0 && e > avg * sensitivity && e > 40 && now - lastBeat > 170;
        avg = avg == 0 ? e : avg * 0.9 + e * 0.1;
        if (beat) {
            lastBeat = now;
            double strength = Math.min(1, (e / Math.max(1, avg) - 1) / 1.5);
            on(strength);
            if (handler != null) { handler.removeCallbacks(lightOff); handler.postDelayed(lightOff, 90); }
        }
    }

    private void on(double strength) {
        try {
            if (Build.VERSION.SDK_INT >= 33 && maxStrength > 1) {
                int level = Math.max(1, (int) Math.round(maxStrength * (0.35 + 0.65 * strength)));
                cameras.turnOnTorchWithStrengthLevel(torchId, level);
            } else {
                cameras.setTorchMode(torchId, true);
            }
            torchOn = true;
        } catch (Exception e) { /* the camera may be busy (another app using it) */ }
    }

    private void off() {
        if (!torchOn || cameras == null || torchId == null) return;
        try { cameras.setTorchMode(torchId, false); } catch (Exception e) { /* ignore */ }
        torchOn = false;
    }
}
