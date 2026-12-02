package com.pooltrainer;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.WindowManager;

import java.nio.ByteBuffer;
import java.util.List;

public class CaptureService extends Service {

    private MediaProjection projection;
    private VirtualDisplay vd;
    private ImageReader reader;
    private HandlerThread ht;
    private Handler handler;
    private final Handler main = new Handler(Looper.getMainLooper());
    private WindowManager wm;
    private OverlayView overlay;
    private final Detector detector = new Detector();
    private byte[] bytes;
    private long lastRun = 0, lastGoodAt = 0;
    private OverlayView.Frame lastGood;
    private int capW, capH, screenW, screenH;
    private boolean down = false;
    private SharedPreferences sp;

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent i, int flags, int startId) {
        if (i == null || "STOP".equals(i.getAction())) {
            doShutdown();
            stopSelf();
            return START_NOT_STICKY;
        }
        startFg();
        if (projection != null) return START_NOT_STICKY;
        int code = i.getIntExtra("code", 0);
        Intent data = i.getParcelableExtra("data");
        if (data == null) { stopSelf(); return START_NOT_STICKY; }
        sp = getSharedPreferences("cfg", Context.MODE_PRIVATE);
        try {
            startCapture(code, data);
        } catch (Throwable t) {
            doShutdown();
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private void startFg() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel("pool", "pool", NotificationManager.IMPORTANCE_LOW));
        }
        Notification.Builder nb = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, "pool") : new Notification.Builder(this);
        Notification n = nb.setContentTitle("مساعد البلياردو شغّال")
                .setContentText("للإيقاف افتح التطبيق واضغط إيقاف")
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(1, n);
        }
    }

    private void startCapture(int code, Intent data) {
        ht = new HandlerThread("pool-capture");
        ht.start();
        handler = new Handler(ht.getLooper());

        wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        DisplayMetrics dm = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(dm);
        screenW = dm.widthPixels;
        screenH = dm.heightPixels;
        float scale = Math.min(1f, 720f / Math.min(screenW, screenH));
        capW = Math.round(screenW * scale);
        capH = Math.round(screenH * scale);

        // الطبقة الشفافة
        overlay = new OverlayView(this);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                screenW, screenH,
                Build.VERSION.SDK_INT >= 26 ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                                            : WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        if (Build.VERSION.SDK_INT >= 28) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        wm.addView(overlay, lp);

        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        projection = mpm.getMediaProjection(code, data);
        projection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                main.post(new Runnable() {
                    @Override public void run() { doShutdown(); stopSelf(); }
                });
            }
        }, handler);

        reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2);
        vd = projection.createVirtualDisplay("pool", capW, capH, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, handler);
        reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            @Override
            public void onImageAvailable(ImageReader r) {
                Image img = null;
                try {
                    img = r.acquireLatestImage();
                    if (img == null) return;
                    long now = SystemClock.uptimeMillis();
                    if (now - lastRun < 70) return;
                    lastRun = now;
                    process(img);
                } catch (Throwable t) {
                    // نتجاهل إطار تالف
                } finally {
                    if (img != null) img.close();
                }
            }
        }, handler);
    }

    private void process(Image img) {
        Image.Plane p = img.getPlanes()[0];
        ByteBuffer buf = p.getBuffer();
        int rs = p.getRowStride();
        int need = buf.remaining();
        if (bytes == null || bytes.length != need) bytes = new byte[need];
        buf.get(bytes);

        Detector.Cfg cfg = new Detector.Cfg();
        cfg.radiusScale = 0.7f + sp.getInt("radius", 30) / 100f;
        cfg.wallAdjust = (sp.getInt("wall", 20) - 20) * 0.5f;
        int bounces = sp.getInt("bounces", 3);

        Detector.Result res = detector.analyze(bytes, capW, capH, rs, cfg);
        List<TrajectoryPredictor.Seg> segs = Planner.plan(res, bounces, sp.getInt("power", 50));

        OverlayView.Frame f = new OverlayView.Frame();
        f.sx = screenW / (float) capW;
        f.sy = screenH / (float) capH;
        f.segs = segs;
        f.det = res;
        f.debug = sp.getBoolean("debug", false);
        f.showObj = sp.getBoolean("obj", true);

        long now = SystemClock.uptimeMillis();
        if (res.aimOk && segs.size() > 0) {
            lastGood = f;
            lastGoodAt = now;
            overlay.setFrame(f);
        } else if (lastGood != null && now - lastGoodAt < 350) {
            lastGood.debug = f.debug;
            overlay.setFrame(lastGood);       // نثبّت الرسم لحظة عشان ما يومض
        } else {
            overlay.setFrame(f);              // بدون مسار، وفي وضع التصحيح يرسم الكشف
        }
    }

    private void doShutdown() {
        if (down) return;
        down = true;
        try { if (reader != null) reader.setOnImageAvailableListener(null, null); } catch (Throwable t) { }
        try { if (vd != null) vd.release(); } catch (Throwable t) { }
        try { if (reader != null) reader.close(); } catch (Throwable t) { }
        try { if (projection != null) projection.stop(); } catch (Throwable t) { }
        try { if (overlay != null && wm != null) wm.removeView(overlay); } catch (Throwable t) { }
        try { if (ht != null) ht.quitSafely(); } catch (Throwable t) { }
        overlay = null;
    }

    @Override
    public void onDestroy() {
        doShutdown();
        super.onDestroy();
    }
}
