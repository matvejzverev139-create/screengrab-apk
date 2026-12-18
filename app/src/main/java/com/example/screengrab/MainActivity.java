package com.example.screengrab;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;

public class MainActivity extends Activity {
    private static final int REQ_CAPTURE = 1001;
    private static final int REQ_NOTIFICATIONS = 1002;

    private MediaProjectionManager projectionManager;
    private EditText tokenInput;
    private EditText chatIdInput;
    private TextView statusText;
    private SharedPreferences statePreferences;
    private final SharedPreferences.OnSharedPreferenceChangeListener stateListener =
            (preferences, key) -> updateCaptureStatus();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        projectionManager = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        tokenInput = findViewById(R.id.input_bot_token);
        chatIdInput = findViewById(R.id.input_chat_id);
        statusText = findViewById(R.id.capture_status);
        statePreferences = getSharedPreferences(CaptureService.PREFS_NAME, MODE_PRIVATE);

        Button saveButton = findViewById(R.id.btn_save);
        Button startButton = findViewById(R.id.btn_start);
        Button stopButton = findViewById(R.id.btn_stop);

        loadCredentials();
        saveButton.setOnClickListener(v -> saveCredentials());
        startButton.setOnClickListener(v -> requestCapture());
        stopButton.setOnClickListener(v -> stopCapture());
    }

    @Override
    protected void onResume() {
        super.onResume();
        statePreferences.registerOnSharedPreferenceChangeListener(stateListener);
        updateCaptureStatus();
    }

    @Override
    protected void onPause() {
        statePreferences.unregisterOnSharedPreferenceChangeListener(stateListener);
        super.onPause();
    }

    private void loadCredentials() {
        try {
            tokenInput.setText(CredentialStore.readToken(this));
            chatIdInput.setText(CredentialStore.readChatId(this));
        } catch (Exception e) {
            setStatus(getString(R.string.credentials_unavailable));
        }
    }

    private boolean saveCredentials() {
        String token = tokenInput.getText().toString().trim();
        String chatId = chatIdInput.getText().toString().trim();

        if (token.isEmpty() != chatId.isEmpty()) {
            setStatus(getString(R.string.enter_both_credentials));
            return false;
        }
        if (!token.isEmpty()) {
            if (!token.matches("\\d+:[A-Za-z0-9_-]+") || !chatId.matches("-?\\d+")) {
                setStatus(getString(R.string.invalid_credentials));
                return false;
            }
            try {
                chatId = Long.toString(Long.parseLong(chatId));
                chatIdInput.setText(chatId);
            } catch (NumberFormatException e) {
                setStatus(getString(R.string.invalid_credentials));
                return false;
            }
        }

        try {
            CredentialStore.save(this, token, chatId);
            setStatus(getString(R.string.settings_saved));
            return true;
        } catch (Exception e) {
            setStatus(getString(R.string.credentials_save_failed));
            return false;
        }
    }

    private void requestCapture() {
        if (getSharedPreferences(CaptureService.PREFS_NAME, MODE_PRIVATE)
                .getBoolean(CaptureService.PREF_ACTIVE, false)) {
            setStatus(getString(R.string.capture_running));
            return;
        }
        if (!saveCredentials()) return;

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                    new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    REQ_NOTIFICATIONS
            );
            return;
        }
        showCapturePermission();
    }

    private void showCapturePermission() {
        startActivityForResult(projectionManager.createScreenCaptureIntent(), REQ_CAPTURE);
    }

    @Override
    public void onRequestPermissionsResult(
            int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_NOTIFICATIONS) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                showCapturePermission();
            } else {
                setStatus(getString(R.string.notifications_required));
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_CAPTURE) return;

        if (resultCode == RESULT_OK && data != null) {
            Intent service = new Intent(this, CaptureService.class);
            service.putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode);
            service.putExtra(CaptureService.EXTRA_RESULT_DATA, data);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(service);
            } else {
                startService(service);
            }
            setStatus(getString(R.string.capture_starting));
        } else {
            setStatus(getString(R.string.capture_permission_denied));
        }
    }

    private void stopCapture() {
        stopService(new Intent(this, CaptureService.class));
        setStatus(getString(R.string.capture_stopped));
    }

    private void updateCaptureStatus() {
        String status = statePreferences.getString(CaptureService.PREF_STATUS, null);
        if (status == null) {
            boolean active = statePreferences.getBoolean(CaptureService.PREF_ACTIVE, false);
            status = getString(active ? R.string.capture_running : R.string.capture_idle);
        }
        setStatus(status);
    }

    private void setStatus(String message) {
        statusText.setText(message);
    }
}
