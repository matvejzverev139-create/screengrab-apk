package com.example.screengrab;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

final class TelegramBotClient {
    interface ScreenshotProvider {
        File createScreenshot() throws Exception;
    }

    interface StatusListener {
        void onStatus(String message);
    }

    private static final String TAG = "ScreenGrabBot";
    private final String token;
    private final String allowedChatId;
    private final ScreenshotProvider screenshotProvider;
    private final StatusListener statusListener;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private volatile HttpURLConnection activeConnection;
    private long nextUpdateId;

    TelegramBotClient(
            String token,
            String allowedChatId,
            ScreenshotProvider screenshotProvider,
            StatusListener statusListener) {
        this.token = token;
        this.allowedChatId = allowedChatId;
        this.screenshotProvider = screenshotProvider;
        this.statusListener = statusListener;
    }

    void start() {
        Thread thread = new Thread(this::pollLoop, "TelegramBotPoller");
        thread.start();
    }

    void stop() {
        running.set(false);
        HttpURLConnection connection = activeConnection;
        if (connection != null) connection.disconnect();
    }

    private void pollLoop() {
        statusListener.onStatus("Connecting to Telegram...");
        boolean initialized = false;
        while (running.get()) {
            try {
                if (!initialized) {
                    discardPendingUpdates();
                    initialized = true;
                    statusListener.onStatus("Telegram connected - send /screenshot");
                }
                JSONArray updates = getUpdates(nextUpdateId, 15);
                for (int i = 0; i < updates.length() && running.get(); i++) {
                    JSONObject update = updates.getJSONObject(i);
                    handleUpdate(update);
                    nextUpdateId = update.getLong("update_id") + 1;
                }
            } catch (Exception e) {
                if (!running.get()) break;
                Log.e(TAG, "Telegram request failed (" + e.getClass().getSimpleName() + ")");
                statusListener.onStatus("Telegram connection interrupted; retrying");
                retryAfterFailure();
            }
        }
    }

    private void discardPendingUpdates() throws Exception {
        JSONArray pending = getUpdates(-1, 0);
        for (int i = 0; i < pending.length(); i++) {
            nextUpdateId = Math.max(nextUpdateId, pending.getJSONObject(i).getLong("update_id") + 1);
        }
    }

    private JSONArray getUpdates(long offset, int timeoutSeconds) throws Exception {
        String query = "offset=" + offset + "&limit=100&timeout=" + timeoutSeconds;
        JSONObject response = requestJson("GET", "getUpdates?" + query, null, null);
        return response.getJSONArray("result");
    }

    private void handleUpdate(JSONObject update) throws Exception {
        JSONObject message = update.optJSONObject("message");
        if (message == null) return;

        JSONObject chat = message.optJSONObject("chat");
        if (chat == null
                || !"private".equals(chat.optString("type"))
                || !allowedChatId.equals(chat.optString("id"))) return;

        String text = message.optString("text", "").trim();
        if (text.isEmpty()) return;
        String command = text.split("\\s+", 2)[0].split("@", 2)[0];
        if ("/start".equals(command)) {
            sendMessage("ScreenGrab is active. Send /screenshot to get the current screen.");
        } else if ("/screenshot".equals(command) || "/screen".equals(command)) {
            sendCurrentScreen();
        } else if (command.startsWith("/")) {
            sendMessage("Available command: /screenshot");
        }
    }

    private void sendCurrentScreen() throws Exception {
        File image = screenshotProvider.createScreenshot();
        if (image == null) {
            sendMessage("The screen is not ready yet. Wait a moment and try again.");
            return;
        }
        try {
            sendPhoto(image);
        } finally {
            if (!image.delete()) Log.w(TAG, "Could not delete temporary screenshot");
        }
    }

    private void sendMessage(String text) throws Exception {
        String body = "chat_id=" + URLEncoder.encode(allowedChatId, "UTF-8")
                + "&text=" + URLEncoder.encode(text, "UTF-8");
        requestJson("POST", "sendMessage", "application/x-www-form-urlencoded; charset=UTF-8",
                body.getBytes(StandardCharsets.UTF_8));
    }

    private void sendPhoto(File image) throws Exception {
        String boundary = "ScreenGrabBoundary" + System.nanoTime();
        HttpURLConnection connection = openConnection("sendPhoto");
        activeConnection = connection;
        try {
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(30000);
            connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
            try (OutputStream output = connection.getOutputStream()) {
                writeFormPart(output, boundary, "chat_id", allowedChatId);
                writeAscii(output, "--" + boundary + "\r\n"
                        + "Content-Disposition: form-data; name=\"photo\"; filename=\"screen.jpg\"\r\n"
                        + "Content-Type: image/jpeg\r\n\r\n");
                try (InputStream input = new FileInputStream(image)) {
                    byte[] buffer = new byte[8192];
                    int count;
                    while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                }
                writeAscii(output, "\r\n--" + boundary + "--\r\n");
            }
            ensureOk(readResponse(connection));
        } finally {
            activeConnection = null;
            connection.disconnect();
        }
    }

    private JSONObject requestJson(
            String method, String path, String contentType, byte[] body) throws Exception {
        HttpURLConnection connection = openConnection(path);
        activeConnection = connection;
        try {
            connection.setRequestMethod(method);
            connection.setConnectTimeout(10000);
            connection.setReadTimeout(25000);
            if (body != null) {
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", contentType);
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(body);
                }
            }
            return ensureOk(readResponse(connection));
        } finally {
            activeConnection = null;
            connection.disconnect();
        }
    }

    private HttpURLConnection openConnection(String path) throws Exception {
        return (HttpURLConnection) new URL(
                "https://api.telegram.org/bot" + token + "/" + path).openConnection();
    }

    private JSONObject readResponse(HttpURLConnection connection) throws Exception {
        int responseCode = connection.getResponseCode();
        InputStream stream = responseCode >= 200 && responseCode < 300
                ? connection.getInputStream() : connection.getErrorStream();
        if (stream == null) throw new IllegalStateException("Telegram returned HTTP " + responseCode);
        try (InputStream input = stream; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            return ensureOk(new JSONObject(output.toString(StandardCharsets.UTF_8.name())));
        }
    }

    private JSONObject ensureOk(JSONObject response) throws Exception {
        if (!response.optBoolean("ok")) {
            throw new IllegalStateException("Telegram API rejected the request");
        }
        return response;
    }

    private void retryAfterFailure() {
        try {
            Thread.sleep(5000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void writeFormPart(OutputStream output, String boundary, String name, String value)
            throws Exception {
        writeAscii(output, "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n"
                + value + "\r\n");
    }

    private void writeAscii(OutputStream output, String value) throws Exception {
        output.write(value.getBytes(StandardCharsets.UTF_8));
    }
}
