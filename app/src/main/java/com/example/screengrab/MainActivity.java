package com.example.screengrab;

import android.app.Activity;
import android.app.NotificationManager;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Drawable;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.MotionEvent;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.SecureRandom;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final int REQ_CODE_CAPTURE = 1001;
    private static final int REQ_CODE_NOTIFICATIONS = 1002;
    private static final int MAX_FRAME_SIZE = 8 * 1024 * 1024;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService clientWriteExecutor = Executors.newSingleThreadExecutor();
    private final Object clientWriteLock = new Object();
    private final Runnable frameUpdater = new Runnable() {
        @Override
        public void run() {
            updateHostFrame();
            updateHostStatus();
            uiHandler.postDelayed(this, 1000);
        }
    };

    private MediaProjectionManager projectionManager;
    private LinearLayout hostPanel;
    private LinearLayout clientPanel;
    private ImageView hostScreenView;
    private ImageView clientScreenView;
    private TextView hostStatusText;
    private TextView clientStatusText;
    private TextView hostCodeText;
    private EditText hostAddressInput;
    private EditText clientAddressInput;
    private EditText clientCodeInput;
    private volatile Socket clientSocket;
    private volatile DataOutputStream clientOutput;
    private Bitmap hostBitmap;
    private Bitmap clientBitmap;
    private String pendingAccessCode;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        projectionManager =
                (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        hostPanel = findViewById(R.id.host_panel);
        clientPanel = findViewById(R.id.client_panel);
        hostScreenView = findViewById(R.id.host_screen_view);
        clientScreenView = findViewById(R.id.client_screen_view);
        hostStatusText = findViewById(R.id.host_status_text);
        clientStatusText = findViewById(R.id.client_status_text);
        hostCodeText = findViewById(R.id.host_code_text);
        hostAddressInput = findViewById(R.id.host_address_input);
        clientAddressInput = findViewById(R.id.client_address_input);
        clientCodeInput = findViewById(R.id.client_code_input);

        findViewById(R.id.btn_mode_host).setOnClickListener(v -> showHostMode());
        findViewById(R.id.btn_mode_client).setOnClickListener(v -> showClientMode());
        findViewById(R.id.btn_start).setOnClickListener(v -> startHost());
        findViewById(R.id.btn_stop).setOnClickListener(v -> stopHost());
        findViewById(R.id.btn_accessibility).setOnClickListener(v ->
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        findViewById(R.id.btn_connect).setOnClickListener(v -> connectClient());
        findViewById(R.id.btn_disconnect).setOnClickListener(v -> disconnectClient());

        clientScreenView.setOnTouchListener((view, event) -> {
            if (event.getAction() == MotionEvent.ACTION_UP) {
                sendRemoteTap(event.getX(), event.getY());
            }
            return true;
        });

        showHostMode();
        uiHandler.post(frameUpdater);
    }

    private void showHostMode() {
        hostPanel.setVisibility(LinearLayout.VISIBLE);
        clientPanel.setVisibility(LinearLayout.GONE);
        updateHostStatus();
    }

    private void showClientMode() {
        hostPanel.setVisibility(LinearLayout.GONE);
        clientPanel.setVisibility(LinearLayout.VISIBLE);
    }

    private void startHost() {
        if (CaptureService.active) {
            hostStatusText.setText(CaptureService.statusText);
            return;
        }
        String hostAddress = hostAddressInput.getText().toString().trim();
        if (!RemoteHostServer.isTailscaleIpv4(hostAddress)) {
            hostStatusText.setText("Enter the host's 100.x Tailscale IPv4 address");
            return;
        }
        if (!TapAccessibilityService.isEnabled()) {
            hostStatusText.setText("Enable Tap access before starting the host");
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            return;
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                    new String[]{android.Manifest.permission.POST_NOTIFICATIONS},
                    REQ_CODE_NOTIFICATIONS
            );
            hostStatusText.setText("Allow notifications, then start the host again");
            return;
        }
        NotificationManager notificationManager = getSystemService(NotificationManager.class);
        if (!notificationManager.areNotificationsEnabled()) {
            hostStatusText.setText("Enable ScreenGrab notifications before starting the host");
            startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()));
            return;
        }

        pendingAccessCode = createAccessCode();
        hostCodeText.setText("Access code: " + pendingAccessCode);
        Intent captureIntent = projectionManager.createScreenCaptureIntent();
        startActivityForResult(captureIntent, REQ_CODE_CAPTURE);
    }

    private String createAccessCode() {
        int value = new SecureRandom().nextInt(100_000_000);
        return String.format(java.util.Locale.US, "%08d", value);
    }

    private void stopHost() {
        stopService(new Intent(this, CaptureService.class));
        hostCodeText.setText("Access code: inactive");
        hostStatusText.setText("Host stopped");
    }

    private void connectClient() {
        String address = clientAddressInput.getText().toString().trim();
        String code = clientCodeInput.getText().toString().trim();
        if (!RemoteHostServer.isTailscaleIpv4(address)) {
            clientStatusText.setText("Enter the host's 100.x Tailscale IPv4 address");
            return;
        }
        if (!code.matches("\\d{8}")) {
            clientStatusText.setText("Enter the 8-digit host access code");
            return;
        }

        Socket socket = new Socket();
        synchronized (clientWriteLock) {
            if (clientSocket != null) {
                clientStatusText.setText("Already connecting or connected");
                return;
            }
            clientSocket = socket;
        }
        clientStatusText.setText("Connecting...");
        Thread readerThread = new Thread(
                () -> readRemoteStream(socket, address, code), "RemoteClient"
        );
        readerThread.start();
    }

    private void readRemoteStream(Socket socket, String address, String code) {
        try {
            InetAddress host = InetAddress.getByName(address);
            if (!RemoteHostServer.isTailscaleAddress(host)) {
                throw new IOException("Host address is not a Tailscale IPv4 address");
            }

            socket.connect(new InetSocketAddress(host, RemoteHostServer.PORT), 10_000);
            socket.setSoTimeout(15_000);
            socket.setTcpNoDelay(true);
            DataOutputStream output = new DataOutputStream(socket.getOutputStream());
            DataInputStream input = new DataInputStream(socket.getInputStream());
            output.writeUTF(code);
            output.flush();
            String result = input.readUTF();
            if (!"OK".equals(result)) {
                String reason = "BUSY".equals(result) ? "Host already has a client" : "Access denied";
                throw new IOException(reason);
            }

            synchronized (clientWriteLock) {
                if (clientSocket != socket) {
                    return;
                }
                clientOutput = output;
            }
            runOnUiThread(() -> clientStatusText.setText("Connected — tap the screen to control"));

            while (!socket.isClosed()) {
                int frameLength = input.readInt();
                if (frameLength <= 0 || frameLength > MAX_FRAME_SIZE) {
                    throw new IOException("Invalid screen frame size");
                }
                byte[] frame = new byte[frameLength];
                input.readFully(frame);
                Bitmap bitmap = BitmapFactory.decodeByteArray(frame, 0, frame.length);
                if (bitmap == null) {
                    continue;
                }
                runOnUiThread(() -> showClientFrame(socket, bitmap));
            }
        } catch (EOFException e) {
            runOnUiThread(() -> setClientDisconnected(socket, "Host disconnected"));
        } catch (IOException e) {
            String message = e.getMessage() == null ? "Connection failed" : e.getMessage();
            runOnUiThread(() -> setClientDisconnected(socket, message));
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Closing an already disconnected socket needs no further action.
            }
            synchronized (clientWriteLock) {
                if (clientSocket == socket) {
                    clientSocket = null;
                    clientOutput = null;
                }
            }
        }
    }

    private void showClientFrame(Socket socket, Bitmap bitmap) {
        if (clientSocket != socket) {
            bitmap.recycle();
            return;
        }
        if (clientBitmap != null) {
            clientBitmap.recycle();
        }
        clientBitmap = bitmap;
        clientScreenView.setImageBitmap(bitmap);
    }

    private void setClientDisconnected(Socket socket, String message) {
        if (clientSocket == socket || clientSocket == null) {
            if (clientBitmap != null) {
                clientBitmap.recycle();
                clientBitmap = null;
            }
            clientScreenView.setImageDrawable(null);
            clientStatusText.setText(message);
        }
    }

    private void sendRemoteTap(float viewX, float viewY) {
        Drawable drawable = clientScreenView.getDrawable();
        if (drawable == null || clientSocket == null || clientOutput == null) {
            return;
        }

        int viewWidth = clientScreenView.getWidth();
        int viewHeight = clientScreenView.getHeight();
        int bitmapWidth = drawable.getIntrinsicWidth();
        int bitmapHeight = drawable.getIntrinsicHeight();
        if (viewWidth <= 0 || viewHeight <= 0 || bitmapWidth <= 0 || bitmapHeight <= 0) {
            return;
        }

        float scale = Math.min((float) viewWidth / bitmapWidth, (float) viewHeight / bitmapHeight);
        float displayedWidth = bitmapWidth * scale;
        float displayedHeight = bitmapHeight * scale;
        float offsetX = (viewWidth - displayedWidth) / 2f;
        float offsetY = (viewHeight - displayedHeight) / 2f;
        float normalizedX = (viewX - offsetX) / displayedWidth;
        float normalizedY = (viewY - offsetY) / displayedHeight;
        if (normalizedX < 0f || normalizedX > 1f || normalizedY < 0f || normalizedY > 1f) {
            return;
        }

        DataOutputStream output = clientOutput;
        clientWriteExecutor.execute(() -> {
            try {
                synchronized (clientWriteLock) {
                    if (clientOutput != output || clientSocket == null) {
                        return;
                    }
                    output.writeByte(1);
                    output.writeFloat(normalizedX);
                    output.writeFloat(normalizedY);
                    output.flush();
                }
            } catch (IOException e) {
                runOnUiThread(() -> clientStatusText.setText("Tap could not be sent"));
            }
        });
    }

    private void disconnectClient() {
        Socket socket;
        synchronized (clientWriteLock) {
            socket = clientSocket;
            clientSocket = null;
            clientOutput = null;
        }
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException e) {
                clientStatusText.setText("Could not close connection");
                return;
            }
        }
        if (clientBitmap != null) {
            clientBitmap.recycle();
            clientBitmap = null;
        }
        clientScreenView.setImageDrawable(null);
        clientStatusText.setText("Disconnected");
    }

    private void updateHostFrame() {
        if (!CaptureService.active) {
            return;
        }
        java.io.File outDir = getExternalFilesDir(null);
        if (outDir == null) {
            return;
        }
        java.io.File frame = new java.io.File(outDir, "latest_screen.png");
        if (!frame.exists()) {
            return;
        }

        Bitmap bitmap = BitmapFactory.decodeFile(frame.getAbsolutePath());
        if (bitmap == null) {
            return;
        }
        if (hostBitmap != null) {
            hostBitmap.recycle();
        }
        hostBitmap = bitmap;
        hostScreenView.setImageBitmap(bitmap);
    }

    private void updateHostStatus() {
        hostStatusText.setText(CaptureService.active ? CaptureService.statusText : "Host stopped");
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_CODE_CAPTURE) {
            if (resultCode == RESULT_OK && data != null && pendingAccessCode != null) {
                Intent serviceIntent = new Intent(this, CaptureService.class);
                serviceIntent.putExtra("resultCode", resultCode);
                serviceIntent.putExtra("data", data);
                serviceIntent.putExtra("accessCode", pendingAccessCode);
                startForegroundService(serviceIntent);
                hostStatusText.setText("Starting host...");
            } else {
                pendingAccessCode = null;
                hostCodeText.setText("Access code: inactive");
                hostStatusText.setText("Screen sharing permission was not granted");
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateHostStatus();
    }

    @Override
    protected void onDestroy() {
        uiHandler.removeCallbacks(frameUpdater);
        disconnectClient();
        clientWriteExecutor.shutdownNow();
        if (hostBitmap != null) {
            hostBitmap.recycle();
        }
        if (clientBitmap != null) {
            clientBitmap.recycle();
        }
        super.onDestroy();
    }
}
