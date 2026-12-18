package com.example.screengrab;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Drawable;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.MotionEvent;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.TextView;

import java.io.File;

public class MainActivity extends Activity {
    private static final int REQ_CODE = 1001;
    private MediaProjectionManager projectionManager;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final Runnable frameUpdater = new Runnable() {
        @Override
        public void run() {
            updateFrame();
            uiHandler.postDelayed(this, 1000);
        }
    };
    private ImageView screenView;
    private TextView statusText;
    private Bitmap displayedBitmap;
    private boolean captureStarted;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        projectionManager = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        screenView = findViewById(R.id.screen_view);
        statusText = findViewById(R.id.status_text);

        findViewById(R.id.btn_start).setOnClickListener(v -> {
            Intent intent = projectionManager.createScreenCaptureIntent();
            startActivityForResult(intent, REQ_CODE);
        });

        findViewById(R.id.btn_stop).setOnClickListener(v -> stopCapture());
        findViewById(R.id.btn_accessibility).setOnClickListener(v ->
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));

        screenView.setOnTouchListener((view, event) -> {
            if (event.getAction() == MotionEvent.ACTION_UP) {
                dispatchTap(event.getX(), event.getY());
                return true;
            }
            return true;
        });

        uiHandler.post(frameUpdater);
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateAccessibilityStatus();
    }

    @Override
    protected void onDestroy() {
        uiHandler.removeCallbacks(frameUpdater);
        if (displayedBitmap != null) displayedBitmap.recycle();
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_CODE && resultCode == RESULT_OK && data != null) {
            Intent svc = new Intent(this, CaptureService.class);
            svc.putExtra("resultCode", resultCode);
            svc.putExtra("data", data);
            startForegroundService(svc);
            captureStarted = true;
            statusText.setText("Capture active");
        }
    }

    private void stopCapture() {
        stopService(new Intent(this, CaptureService.class));
        captureStarted = false;
        statusText.setText("Capture stopped");
    }

    private void updateAccessibilityStatus() {
        if (!TapAccessibilityService.isEnabled()) {
            statusText.setText(captureStarted
                    ? "Capture active - enable Tap access"
                    : "Enable Tap access, then start capture");
        } else if (captureStarted) {
            statusText.setText("Capture active - tap the screen");
        }
    }

    private void updateFrame() {
        File outDir = getExternalFilesDir(null);
        if (outDir == null) return;
        File frame = new File(outDir, "latest_screen.png");
        if (!frame.exists()) return;

        Bitmap bitmap = BitmapFactory.decodeFile(frame.getAbsolutePath());
        if (bitmap == null) return;
        if (displayedBitmap != null) displayedBitmap.recycle();
        displayedBitmap = bitmap;
        screenView.setImageBitmap(bitmap);
        updateAccessibilityStatus();
    }

    private void dispatchTap(float viewX, float viewY) {
        Drawable drawable = screenView.getDrawable();
        if (drawable == null) return;
        if (!TapAccessibilityService.isEnabled()) {
            statusText.setText("Enable Tap access first");
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            return;
        }

        int viewWidth = screenView.getWidth();
        int viewHeight = screenView.getHeight();
        int bitmapWidth = drawable.getIntrinsicWidth();
        int bitmapHeight = drawable.getIntrinsicHeight();
        if (viewWidth <= 0 || viewHeight <= 0 || bitmapWidth <= 0 || bitmapHeight <= 0) return;

        float scale = Math.min((float) viewWidth / bitmapWidth, (float) viewHeight / bitmapHeight);
        float displayedWidth = bitmapWidth * scale;
        float displayedHeight = bitmapHeight * scale;
        float offsetX = (viewWidth - displayedWidth) / 2f;
        float offsetY = (viewHeight - displayedHeight) / 2f;

        float normalizedX = (viewX - offsetX) / displayedWidth;
        float normalizedY = (viewY - offsetY) / displayedHeight;
        normalizedX = Math.max(0f, Math.min(1f, normalizedX));
        normalizedY = Math.max(0f, Math.min(1f, normalizedY));

        DisplayMetrics metrics = getResources().getDisplayMetrics();
        TapAccessibilityService.tap(
                normalizedX * metrics.widthPixels,
                normalizedY * metrics.heightPixels
        );
    }
}
