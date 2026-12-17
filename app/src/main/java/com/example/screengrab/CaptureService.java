package com.example.screengrab;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.util.DisplayMetrics;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;

public class CaptureService extends Service {
    private static final String CHANNEL_ID = "capture_channel";
    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private HandlerThread workerThread;
    private Handler workerHandler;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        createNotificationChannel();
        Notification notif = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("ScreenGrab")
                .setContentText("Background capture active")
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .build();
        startForeground(1, notif);

        if (intent == null) return START_STICKY;
        int resultCode = intent.getIntExtra("resultCode", -1);
        Intent data = intent.getParcelableExtra("data");
        if (resultCode == -1 || data == null) return START_STOP_STICKY;

        startCapture(resultCode, data);
        return START_STICKY;
    }

    private void startCapture(int resultCode, Intent data) {
        DisplayMetrics metrics = getResources().getDisplayMetrics();
        int width = Math.max(1, metrics.widthPixels / 2);
        int height = Math.max(1, metrics.heightPixels / 2);
        int density = metrics.densityDpi;

        workerThread = new HandlerThread("CaptureWorker");
        workerThread.start();
        workerHandler = new Handler(workerThread.getLooper());

        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);

        MediaProjectionManager mgr = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        projection = mgr.getMediaProjection(resultCode, data);

        virtualDisplay = projection.createVirtualDisplay(
                "ScreenGrabDisplay",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader.getSurface(),
                null,
                workerHandler
        );

        workerHandler.postDelayed(this::grabFrameLoop, 1500);
    }

    private void grabFrameLoop() {
        try (Image image = imageReader.acquireLatestImage()) {
            if (image != null) {
                saveAtomic(image);
            }
        } catch (Exception ignored) {
        }
        workerHandler.postDelayed(this::grabFrameLoop, 15000);
    }

    private void saveAtomic(Image image) throws Exception {
        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer buffer = plane.getBuffer();
        int pixelStride = plane.getPixelStride();
        int rowStride = plane.getRowStride();
        int rowPadding = rowStride - pixelStride * image.getWidth();

        Bitmap raw = Bitmap.createBitmap(
                image.getWidth() + rowPadding / pixelStride,
                image.getHeight(),
                Bitmap.Config.ARGB_8888
        );
        raw.copyPixelsFromBuffer(buffer);
        Bitmap cropped = Bitmap.createBitmap(raw, 0, 0, image.getWidth(), image.getHeight());
        raw.recycle();

        File outDir = getExternalFilesDir(null);
        if (outDir == null) return;
        File tmpFile = new File(outDir, "latest_screen.png.tmp");
        File finalFile = new File(outDir, "latest_screen.png");

        try (FileOutputStream fos = new FileOutputStream(tmpFile)) {
            cropped.compress(Bitmap.CompressFormat.PNG, 80, fos);
            fos.flush();
        }
        cropped.recycle();

        if (!tmpFile.renameTo(finalFile)) {
            if (finalFile.exists()) finalFile.delete();
            tmpFile.renameTo(finalFile);
        }
    }

    private void createNotificationChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "Capture", NotificationManager.IMPORTANCE_LOW
        );
        nm.createNotificationChannel(ch);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        if (virtualDisplay != null) virtualDisplay.release();
        if (projection != null) projection.stop();
        if (imageReader != null) imageReader.close();
        if (workerThread != null) workerThread.quitSafely();
        super.onDestroy();
    }
}
