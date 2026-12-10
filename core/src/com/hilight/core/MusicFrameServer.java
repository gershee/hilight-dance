package com.hilight.core;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;

/**
 * Loopback stream of music frames from the app into a file-bridge renderer (adb or root helper).
 *
 * The file bridge is polled every 100 ms and rewrites a JSON document per change, which is far too
 * slow and too heavy for 30 frames a second. This listens on 127.0.0.1 only, on an ephemeral port,
 * and accepts a client only after it presents a random per-process token. The port and token are
 * published through the helper status file, which lives in the app's private external directory.
 *
 * Wire format (big-endian, java.io.Data*):
 * <pre>
 *   client hello : int MAGIC, int VERSION, UTF token
 *   server reply : byte 1 (accepted) or 0 (rejected, then closed)
 *   frame        : int n (1..MAX_LEDS), n x int ARGB
 *   end          : int 0 (client is stopping; the renderer goes dark once the stream is stale)
 * </pre>
 *
 * At most one client is served; a newly authenticated client replaces the previous one.
 */
public final class MusicFrameServer {

    public static final int MAGIC = 0x484C4D46; // "HLMF"
    public static final int VERSION = 1;
    public static final int MAX_LEDS = 64;
    static final int HANDSHAKE_TIMEOUT_MS = 3_000;
    /** A connected client that sends nothing for this long is dropped. */
    static final int IDLE_TIMEOUT_MS = 30_000;

    /** Receives every frame from the authenticated client. Called on the connection thread. */
    public interface Sink {
        void onFrame(int[] colors);
    }

    private final Sink sink;
    private final String token;
    private final Object lock = new Object();
    private ServerSocket server;
    private Socket current;
    private volatile boolean running;
    private volatile long framesAccepted;
    private volatile long rejectedClients;

    public MusicFrameServer(Sink sink, String token) {
        if (sink == null) throw new IllegalArgumentException("sink");
        if (token == null || token.length() < 16) throw new IllegalArgumentException("token");
        this.sink = sink;
        this.token = token;
    }

    /** Binds 127.0.0.1 on an ephemeral port and starts accepting. Returns the port. */
    public int start() throws IOException {
        synchronized (lock) {
            if (running) return server.getLocalPort();
            ServerSocket s = new ServerSocket();
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 2);
            server = s;
            running = true;
            Thread accept = new Thread(this::acceptLoop, "hilight-music-accept");
            accept.setDaemon(true);
            accept.start();
            Log.i("music stream listening on 127.0.0.1:" + s.getLocalPort());
            return s.getLocalPort();
        }
    }

    public int port() {
        synchronized (lock) {
            return server == null ? -1 : server.getLocalPort();
        }
    }

    public String token() { return token; }

    public long framesAccepted() { return framesAccepted; }

    public long rejectedClients() { return rejectedClients; }

    public void stop() {
        synchronized (lock) {
            running = false;
            closeQuietly(current);
            current = null;
            closeQuietly(server);
        }
    }

    private void acceptLoop() {
        while (running) {
            Socket client;
            try {
                ServerSocket s;
                synchronized (lock) {
                    s = server;
                }
                if (s == null) return;
                client = s.accept();
            } catch (IOException e) {
                if (running) Log.w("music stream accept failed: " + e);
                return;
            }
            Thread t = new Thread(() -> serve(client), "hilight-music-client");
            t.setDaemon(true);
            t.start();
        }
    }

    private void serve(Socket client) {
        try {
            client.setTcpNoDelay(true);
            client.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
            DataInputStream in = new DataInputStream(
                    new BufferedInputStream(client.getInputStream()));
            DataOutputStream out = new DataOutputStream(client.getOutputStream());
            if (!authenticate(in)) {
                rejectedClients++;
                Log.w("music stream: rejected a client with a bad hello");
                out.writeByte(0);
                out.flush();
                closeQuietly(client);
                return;
            }
            out.writeByte(1);
            out.flush();
            synchronized (lock) {
                if (!running) {
                    closeQuietly(client);
                    return;
                }
                closeQuietly(current);
                current = client;
            }
            client.setSoTimeout(IDLE_TIMEOUT_MS);
            Log.i("music stream client connected");
            int[] frame;
            while ((frame = readFrame(in)) != null) {
                framesAccepted++;
                sink.onFrame(frame);
            }
            Log.i("music stream client ended the stream");
        } catch (IOException e) {
            if (running) Log.i("music stream client gone: " + e.getClass().getSimpleName());
        } catch (RuntimeException e) {
            Log.w("music stream client failed: " + e);
        } finally {
            synchronized (lock) {
                if (current == client) current = null;
            }
            closeQuietly(client);
        }
    }

    private boolean authenticate(DataInputStream in) throws IOException {
        if (in.readInt() != MAGIC) return false;
        if (in.readInt() != VERSION) return false;
        String presented = in.readUTF();
        return MessageDigest.isEqual(
                presented.getBytes(StandardCharsets.UTF_8),
                token.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Reads one frame, or null for the explicit end marker. A length outside 0..MAX_LEDS is a
     * protocol violation and ends the connection.
     */
    static int[] readFrame(DataInputStream in) throws IOException {
        int n = in.readInt();
        if (n == 0) return null;
        if (n < 0 || n > MAX_LEDS) throw new IOException("bad frame length " + n);
        int[] colors = new int[n];
        for (int i = 0; i < n; i++) colors[i] = in.readInt();
        return colors;
    }

    /** Random 128-bit hex token. */
    public static String newToken() {
        byte[] b = new byte[16];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder(32);
        for (byte x : b) sb.append(String.format("%02x", x & 0xFF));
        return sb.toString();
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (IOException ignored) {
            // nothing useful to do
        }
    }

    /**
     * App-side client. Not thread-safe; the app drives it from a single music thread. Every method
     * reports failure by returning false rather than throwing, so a dead helper never takes the
     * audio loop down with it.
     */
    public static final class Client implements java.io.Closeable {
        private final Socket socket;
        private final DataOutputStream out;

        private Client(Socket socket, DataOutputStream out) {
            this.socket = socket;
            this.out = out;
        }

        /** Connects and authenticates; returns null on any failure. */
        public static Client connect(int port, String token, int timeoutMs) {
            if (port <= 0 || port > 65535 || token == null || token.isEmpty()) return null;
            Socket s = new Socket();
            try {
                s.setTcpNoDelay(true);
                s.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), timeoutMs);
                s.setSoTimeout(timeoutMs);
                DataOutputStream out = new DataOutputStream(
                        new BufferedOutputStream(s.getOutputStream()));
                out.writeInt(MAGIC);
                out.writeInt(VERSION);
                out.writeUTF(token);
                out.flush();
                InputStream in = s.getInputStream();
                int reply = in.read();
                if (reply != 1) {
                    closeQuietly(s);
                    return null;
                }
                return new Client(s, out);
            } catch (IOException | RuntimeException e) {
                closeQuietly(s);
                return null;
            }
        }

        public boolean send(int[] colors) {
            if (colors == null || colors.length == 0 || colors.length > MAX_LEDS) return false;
            try {
                out.writeInt(colors.length);
                for (int c : colors) out.writeInt(c);
                out.flush();
                return true;
            } catch (IOException e) {
                return false;
            }
        }

        public boolean isConnected() {
            return socket.isConnected() && !socket.isClosed();
        }

        /** Sends the end marker (best effort) and closes. */
        @Override
        public void close() {
            try {
                out.writeInt(0);
                out.flush();
            } catch (IOException ignored) {
                // closing anyway
            }
            closeQuietly(socket);
        }
    }
}
