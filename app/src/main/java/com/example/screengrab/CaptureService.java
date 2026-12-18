package com.example.screengrab;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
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
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.WindowManager;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;

public class CaptureService extends Service {
    static final String PREFS_NAME = "capture_state";
    static final String PREF_ACTIVE = "capture_active";
    static final String PREF_STATUS = "capture_status";
    static final String EXTRA_RESULT_CODE = "resultCode";
    static final String EXTRA_RESULT_DATA = "data";
    private static final String TAG = "ScreenGrabCapture";
    private static final String CHANNEL_ID = "capture_channel";
    private static final String ACTION_STOP = "com.example.screengrab.STOP_CAPTURE";
    private static final int NOTIFICATION_ID = 1;

    private final Object frameLock = new Object();
    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private HandlerThread workerThread;
    private Handler workerHandler;
    private TelegramBotClient botClient;
    private Bitmap latestFrame;
    private volatile boolean stopping;
    private boolean startupFailed;
    private long lastFrameAt;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }

        createNotificationChannel();
        startCaptureNotification(getString(R.string.notification_starting));

        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }

        int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, -1);
        Intent data = intent.getParcelableExtra(EXTRA_RESULT_DATA);
        if (resultCode != android.app.Activity.RESULT_OK || data == null) {
            startupFailed = true;
            updateNotification(getString(R.string.notification_capture_failed));
            stopSelf();
            return START_NOT_STICKY;
        }

        try {
            startCapture(resultCode, data);
            return START_NOT_STICKY;
        } catch (Exception e) {
            startupFailed = true;
            Log.e(TAG, "Could not start screen capture", e);
            updateNotification(getString(R.string.notification_capture_failed));
            stopSelf();
            return START_NOT_STICKY;
        }
    }

    private void startCapture(int resultCode, Intent data) throws Exception {
        DisplayMetrics metrics = new DisplayMetrics();
        WindowManager windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        windowManager.getDefaultDisplay().getRealMetrics(metrics);
        int width = Math.max(1, metrics.widthPixels);
        int height = Math.max(1, metrics.heightPixels);
        int density = metrics.densityDpi;

        workerThread = new HandlerThread("CaptureWorker");
        workerThread.start();
        workerHandler = new Handler(workerThread.getLooper());
        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
        imageReader.setOnImageAvailableListener(this::captureLatestFrame, workerHandler);

        MediaProjectionManager manager =
                (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        projection = manager.getMediaProjection(resultCode, data);
        if (projection == null) throw new IllegalStateException("Screen capture permission was lost");
        projection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                if (!stopping) stopSelf();
            }
        }, workerHandler);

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
        if (virtualDisplay == null) throw new IllegalStateException("Could not create virtual display");

        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit().putBoolean(PREF_ACTIVE, true).apply();
        updateNotification(getString(R.string.notification_capture_active));
        startBotIfConfigured();
    }

    private void captureLatestFrame(ImageReader reader) {
        try (Image image = reader.acquireLatestImage()) {
            if (image == null) return;
            long now = SystemClock.elapsedRealtime();
            if (now - lastFrameAt < 1000) return;
            lastFrameAt = now;

            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int rowPadding = rowStride - pixelStride * image.getWidth();
            int paddedWidth = image.getWidth() + rowPadding / pixelStride;

            Bitmap raw = Bitmap.createBitmap(paddedWidth, image.getHeight(), Bitmap.Config.ARGB_8888);
            buffer.rewind();
            raw.copyPixelsFromBuffer(buffer);
            Bitmap frame = Bitmap.createBitmap(raw, 0, 0, image.getWidth(), image.getHeight());
            raw.recycle();

            synchronized (frameLock) {
                if (latestFrame != null) latestFrame.recycle();
                latestFrame = frame;
            }
        } catch (Exception e) {
            Log.e(TAG, "Could not read the latest screen frame", e);
        }
    }

    private void startBotIfConfigured() {
        try {
            String token = CredentialStore.readToken(this);
            String chatId = CredentialStore.readChatId(this);
            if (token.isEmpty() || chatId.isEmpty()) return;

            botClient = new TelegramBotClient(
                    token,
                    chatId,
                    this::createScreenshotFile,
                    this::updateNotification
            );
            botClient.start();
        } catch (Exception e) {
            Log.e(TAG, "Could not load Telegram settings", e);
            updateNotification(getString(R.string.notification_bot_settings_failed));
        }
    }

    private File createScreenshotFile() throws Exception {
        Bitmap frame;
        synchronized (frameLock) {
            if (latestFrame == null || latestFrame.isRecycled()) return null;
            frame = Bitmap.createBitmap(latestFrame);
        }

        File file = File.createTempFile("screen-", ".jpg", getCacheDir());
        try (FileOutputStream output = new FileOutputStream(file)) {
            if (!frame.compress(Bitmap.CompressFormat.JPEG, 88, output)) {
                throw new IllegalStateException("Could not encode the screen image");
            }
            output.flush();
            return file;
        } catch (Exception e) {
            if (!file.delete()) Log.w(TAG, "Could not delete incomplete screenshot");
            throw e;
        } finally {
            frame.recycle();
        }
    }

    private void createNotificationChannel() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
        );
        manager.createNotificationChannel(channel);
    }

    private void startCaptureNotification(String message) {
        Notification notification = buildNotification(message);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            );
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void updateNotification(String message) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit().putString(PREF_STATUS, message).apply();
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.notify(NOTIFICATION_ID, buildNotification(message));
    }

    private Notification buildNotification(String message) {
        Intent stopIntent = new Intent(this, CaptureService.class).setAction(ACTION_STOP);
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int pendingIntentFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            pendingIntentFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent stopPendingIntent =
                PendingIntent.getService(this, 1, stopIntent, pendingIntentFlags);
        PendingIntent openPendingIntent =
                PendingIntent.getActivity(this, 2, openIntent, pendingIntentFlags);

        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(message)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentIntent(openPendingIntent)
                .setOngoing(true)
                .addAction(android.R.drawable.ic_media_pause,
                        getString(R.string.stop_capture), stopPendingIntent)
                .build();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        stopping = true;
        if (botClient != null) botClient.stop();
        if (virtualDisplay != null) virtualDisplay.release();
        if (projection != null) projection.stop();
        if (imageReader != null) imageReader.close();
        if (workerThread != null) workerThread.quitSafely();
        synchronized (frameLock) {
            if (latestFrame != null) {
                latestFrame.recycle();
                latestFrame = null;
            }
        }
        android.content.SharedPreferences.Editor state =
                getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                        .putBoolean(PREF_ACTIVE, false);
        if (!startupFailed) state.putString(PREF_STATUS, getString(R.string.capture_stopped));
        state.apply();
        super.onDestroy();
    }
}
