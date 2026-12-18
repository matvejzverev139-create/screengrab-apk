package com.example.screengrab;

import android.util.Log;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class RemoteHostServer implements Closeable {
    static final int PORT = 43827;
    private static final String TAG = "RemoteHostServer";
    private static final int MAX_FRAME_SIZE = 8 * 1024 * 1024;

    interface Listener {
        void onClientConnected(String address);

        void onClientDisconnected();

        void onTap(float x, float y);

        void onError(String message);
    }

    private final String accessCode;
    private final Listener listener;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Object outputLock = new Object();
    private volatile boolean closed;
    private volatile ServerSocket serverSocket;
    private volatile Socket clientSocket;
    private volatile DataOutputStream clientOutput;
    private int failedAttempts;
    private long blockedUntil;

    RemoteHostServer(String accessCode, Listener listener) {
        this.accessCode = accessCode;
        this.listener = listener;
    }

    void start() {
        executor.execute(this::acceptConnections);
    }

    boolean hasClient() {
        return clientOutput != null;
    }

    void sendFrame(byte[] frame) {
        DataOutputStream output = clientOutput;
        if (output == null || frame.length > MAX_FRAME_SIZE) {
            return;
        }

        try {
            synchronized (outputLock) {
                if (clientOutput != output) {
                    return;
                }
                output.writeInt(frame.length);
                output.write(frame);
                output.flush();
            }
        } catch (IOException e) {
            Log.w(TAG, "Could not send screen frame", e);
            closeClient();
        }
    }

    private void acceptConnections() {
        try (ServerSocket listenerSocket = new ServerSocket(PORT)) {
            serverSocket = listenerSocket;
            while (!closed) {
                long remainingBlockMillis = blockedUntil - System.currentTimeMillis();
                if (remainingBlockMillis > 0) {
                    try {
                        Thread.sleep(remainingBlockMillis);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                Socket socket = listenerSocket.accept();
                if (!isTailscaleAddress(socket.getInetAddress())) {
                    socket.close();
                    continue;
                }
                handleClient(socket);
            }
        } catch (IOException e) {
            if (!closed) {
                Log.e(TAG, "Remote host server stopped unexpectedly", e);
                listener.onError("Could not listen for Tailscale connections");
            }
        } finally {
            serverSocket = null;
        }
    }

    private void handleClient(Socket socket) {
        boolean authenticated = false;
        boolean reserved = false;
        try (Socket client = socket;
             DataInputStream input = new DataInputStream(client.getInputStream());
             DataOutputStream output = new DataOutputStream(client.getOutputStream())) {
            client.setSoTimeout(15_000);
            synchronized (outputLock) {
                if (closed || clientSocket != null) {
                    output.writeUTF("BUSY");
                    output.flush();
                    return;
                }
                clientSocket = client;
                reserved = true;
            }

            String submittedCode = input.readUTF();
            if (!matchesCode(submittedCode)) {
                output.writeUTF("DENIED");
                output.flush();
                failedAttempts++;
                if (failedAttempts >= 5) {
                    failedAttempts = 0;
                    blockedUntil = System.currentTimeMillis() + 30_000;
                }
                return;
            }
            failedAttempts = 0;

            synchronized (outputLock) {
                if (closed || clientSocket != client) {
                    return;
                }
                output.writeUTF("OK");
                output.flush();
                clientOutput = output;
                authenticated = true;
            }

            listener.onClientConnected(client.getInetAddress().getHostAddress());
            client.setSoTimeout(0);
            while (!closed && !client.isClosed()) {
                int messageType = input.readUnsignedByte();
                if (messageType == 1) {
                    float x = input.readFloat();
                    float y = input.readFloat();
                    if (Float.isFinite(x) && Float.isFinite(y)
                            && x >= 0f && x <= 1f && y >= 0f && y <= 1f) {
                        listener.onTap(x, y);
                    }
                } else if (messageType == 2) {
                    break;
                } else {
                    throw new IOException("Unknown client message");
                }
            }
        } catch (EOFException ignored) {
            // The client closed the connection.
        } catch (IOException e) {
            if (!closed) {
                Log.i(TAG, "Client connection ended", e);
            }
        } finally {
            if (reserved) {
                synchronized (outputLock) {
                    if (clientSocket == socket) {
                        clientOutput = null;
                        clientSocket = null;
                    }
                }
            }
            if (authenticated) {
                listener.onClientDisconnected();
            }
        }
    }

    private boolean matchesCode(String submittedCode) {
        return MessageDigest.isEqual(
                accessCode.getBytes(StandardCharsets.US_ASCII),
                submittedCode.getBytes(StandardCharsets.US_ASCII)
        );
    }

    static boolean isTailscaleAddress(InetAddress address) {
        if (!(address instanceof Inet4Address)) {
            return false;
        }
        byte[] bytes = address.getAddress();
        int secondOctet = bytes[1] & 0xff;
        return (bytes[0] & 0xff) == 100 && secondOctet >= 64 && secondOctet <= 127;
    }

    static boolean isTailscaleIpv4(String value) {
        String normalized = value.trim();
        if (!normalized.matches("\\d{1,3}(\\.\\d{1,3}){3}")) {
            return false;
        }
        String[] octets = normalized.split("\\.", -1);
        if (octets.length != 4) {
            return false;
        }
        try {
            for (String octet : octets) {
                if (octet.length() > 1 && octet.charAt(0) == '0') {
                    return false;
                }
            }
            int first = Integer.parseInt(octets[0]);
            int second = Integer.parseInt(octets[1]);
            int third = Integer.parseInt(octets[2]);
            int fourth = Integer.parseInt(octets[3]);
            return first == 100 && second >= 64 && second <= 127
                    && third >= 0 && third <= 255 && fourth >= 0 && fourth <= 255;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private void closeClient() {
        Socket current = clientSocket;
        if (current != null) {
            try {
                current.close();
            } catch (IOException e) {
                Log.w(TAG, "Could not close client socket", e);
            }
        }
    }

    @Override
    public void close() {
        closed = true;
        closeClient();
        ServerSocket currentServer = serverSocket;
        if (currentServer != null) {
            try {
                currentServer.close();
            } catch (IOException e) {
                Log.w(TAG, "Could not close server socket", e);
            }
        }
        executor.shutdownNow();
    }
}
