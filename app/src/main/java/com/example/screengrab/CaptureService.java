package com.example.screengrab;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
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
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.util.DisplayMetrics;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;

public class CaptureService extends Service {
    static final String ACTION_STOP = "com.example.screengrab.STOP_HOST";
    private static final String CHANNEL_ID = "capture_channel";
    private static final String CONNECTION_CHANNEL_ID = "connection_channel";
    private static final int NOTIFICATION_ID = 1;
    private static final int CONNECTION_NOTIFICATION_ID = 2;
    static volatile String statusText = "Host stopped";
    static volatile boolean active;

    private static final String TAG = "CaptureService";
    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private HandlerThread workerThread;
    private Handler workerHandler;
    private RemoteHostServer remoteServer;
    private long lastPreviewSavedAt;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }

        createNotificationChannels();
        startForeground(NOTIFICATION_ID, buildHostNotification("Starting host"));

        if (intent == null) {
            statusText = "Host stopped";
            stopSelf();
            return START_NOT_STICKY;
        }

        int resultCode = intent.getIntExtra("resultCode", -1);
        Intent data = getProjectionData(intent);
        String accessCode = intent.getStringExtra("accessCode");
        if (resultCode != Activity.RESULT_OK || data == null || accessCode == null) {
            statusText = "Host could not start";
            stopSelf();
            return START_NOT_STICKY;
        }

        try {
            statusText = "Host active; waiting for client";
            active = true;
            remoteServer = new RemoteHostServer(accessCode, new RemoteHostServer.Listener() {
                        @Override
                        public void onClientConnected(String address) {
                            if (!active) {
                                return;
                            }
                            statusText = "Connected: " + address;
                            updateHostNotification(statusText);
                            showConnectionNotification(address);
                        }

                        @Override
                        public void onClientDisconnected() {
                            if (!active) {
                                return;
                            }
                            getSystemService(NotificationManager.class)
                                    .cancel(CONNECTION_NOTIFICATION_ID);
                            statusText = "Host active; waiting for client";
                            updateHostNotification(statusText);
                        }

                        @Override
                        public void onTap(float x, float y) {
                            DisplayMetrics metrics = getResources().getDisplayMetrics();
                            TapAccessibilityService.tap(
                                    x * metrics.widthPixels,
                                    y * metrics.heightPixels
                            );
                        }

                        @Override
                        public void onError(String message) {
                            if (!active) {
                                return;
                            }
                            statusText = message;
                            updateHostNotification(message);
                            stopSelf();
                        }
                    });
            remoteServer.start();
            startCapture(resultCode, data);
            updateHostNotification(statusText);
        } catch (RuntimeException e) {
            Log.e(TAG, "Could not start screen sharing", e);
            statusText = "Host failed to start";
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private void startCapture(int resultCode, Intent data) {
        DisplayMetrics metrics = getResources().getDisplayMetrics();
        int width = Math.max(1, metrics.widthPixels / 2);
        int height = Math.max(1, metrics.heightPixels / 2);

        workerThread = new HandlerThread("CaptureWorker");
        workerThread.start();
        workerHandler = new Handler(workerThread.getLooper());
        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);

        MediaProjectionManager manager =
                (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        projection = manager.getMediaProjection(resultCode, data);
        if (projection == null) {
            throw new IllegalStateException("MediaProjection is unavailable");
        }
        projection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                stopSelf();
            }
        }, workerHandler);

        virtualDisplay = projection.createVirtualDisplay(
                "ScreenGrabDisplay",
                width,
                height,
                metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader.getSurface(),
                null,
                workerHandler
        );
        workerHandler.postDelayed(this::grabFrameLoop, 1000);
    }

    private void grabFrameLoop() {
        if (imageReader == null || workerHandler == null) {
            return;
        }

        Image image = null;
        try {
            image = imageReader.acquireLatestImage();
            if (image != null) {
                processImage(image);
            }
        } catch (RuntimeException | IOException e) {
            Log.e(TAG, "Could not process captured frame", e);
        } finally {
            if (image != null) {
                image.close();
            }
        }

        if (projection != null && workerHandler != null) {
            workerHandler.postDelayed(this::grabFrameLoop, 1000);
        }
    }

    private void processImage(Image image) throws IOException {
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
        buffer.rewind();
        raw.copyPixelsFromBuffer(buffer);

        Bitmap cropped = Bitmap.createBitmap(raw, 0, 0, image.getWidth(), image.getHeight());
        if (cropped != raw) {
            raw.recycle();
        }

        try {
            if (remoteServer != null && remoteServer.hasClient()) {
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                if (cropped.compress(Bitmap.CompressFormat.JPEG, 60, output)) {
                    remoteServer.sendFrame(output.toByteArray());
                }
            }

            long now = System.currentTimeMillis();
            if (now - lastPreviewSavedAt >= 5000) {
                savePreview(cropped);
                lastPreviewSavedAt = now;
            }
        } finally {
            cropped.recycle();
        }
    }

    private void savePreview(Bitmap bitmap) throws IOException {
        File outDir = getExternalFilesDir(null);
        if (outDir == null) {
            throw new IOException("App storage is unavailable");
        }

        File tmpFile = new File(outDir, "latest_screen.png.tmp");
        File finalFile = new File(outDir, "latest_screen.png");
        try (FileOutputStream stream = new FileOutputStream(tmpFile)) {
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) {
                throw new IOException("Could not encode screen preview");
            }
            stream.flush();
        }

        if (!tmpFile.renameTo(finalFile)) {
            if (finalFile.exists() && !finalFile.delete()) {
                throw new IOException("Could not replace screen preview");
            }
            if (!tmpFile.renameTo(finalFile)) {
                throw new IOException("Could not publish screen preview");
            }
        }
    }

    private void createNotificationChannels() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(
                CHANNEL_ID, "Screen sharing", NotificationManager.IMPORTANCE_LOW
        ));
        manager.createNotificationChannel(new NotificationChannel(
                CONNECTION_CHANNEL_ID, "Remote connections", NotificationManager.IMPORTANCE_DEFAULT
        ));
    }

    private Notification buildHostNotification(String message) {
        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("ScreenGrab host active")
                .setContentText(message)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setOngoing(true)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel,
                        "Stop sharing", stopPendingIntent(0))
                .build();
    }

    private void updateHostNotification(String message) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.notify(NOTIFICATION_ID, buildHostNotification(message));
    }

    private void showConnectionNotification(String address) {
        Notification notification = new Notification.Builder(this, CONNECTION_CHANNEL_ID)
                .setContentTitle("ScreenGrab client connected")
                .setContentText("Remote control active from " + address)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setAutoCancel(true)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel,
                        "Disconnect", stopPendingIntent(1))
                .build();
        getSystemService(NotificationManager.class)
                .notify(CONNECTION_NOTIFICATION_ID, notification);
    }

    private PendingIntent stopPendingIntent(int requestCode) {
        Intent stopIntent = new Intent(this, CaptureService.class);
        stopIntent.setAction(ACTION_STOP);
        return PendingIntent.getService(
                this,
                requestCode,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
    }

    private static Intent getProjectionData(Intent intent) {
        if (Build.VERSION.SDK_INT >= 33) {
            return intent.getParcelableExtra("data", Intent.class);
        }
        //noinspection deprecation
        return intent.getParcelableExtra("data");
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        active = false;
        statusText = "Host stopped";
        if (remoteServer != null) {
            remoteServer.close();
            remoteServer = null;
        }
        if (virtualDisplay != null) {
            virtualDisplay.release();
            virtualDisplay = null;
        }
        if (projection != null) {
            projection.stop();
            projection = null;
        }
        if (imageReader != null) {
            imageReader.close();
            imageReader = null;
        }
        if (workerThread != null) {
            workerThread.quitSafely();
            workerThread = null;
            workerHandler = null;
        }
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.cancel(CONNECTION_NOTIFICATION_ID);
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}
