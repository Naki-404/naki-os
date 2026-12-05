package dev.naki.link;

import android.util.Base64;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * One outgoing WebSocket (RFC 6455) to naki-cloud, kept open for good: reconnects with a growing pause (at once
 * when the server closes with 1012 "service restart"), answers the server's pings (every 15 s), sends its own every
 * 30 s (Heroku drops a connection after 55 s of silence). Text frames only. TLS with the system's certificates and
 * host name check. About 200 lines instead of a Node runtime.
 */
final class CloudSocket {
    interface Listener {
        void onOpen(CloudSocket s);
        void onText(String text);
        void onDown(String why);
    }

    private static final String TAG = "NakiCloud";
    private static final long[] BACKOFF_S = {1, 2, 5, 10, 30, 60};
    private static final int MAX_MESSAGE = 256 * 1024;
    /** Close code the server sends when it restarts (deploy, Heroku's daily restart): come back without a pause. */
    private static final int CLOSE_RESTART = 1012;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final URI uri;
    private final Listener listener;
    private final Object writeLock = new Object();
    private volatile Socket socket;
    private volatile OutputStream out;
    private volatile boolean running;
    private volatile int attempt;
    private volatile boolean restarting;
    private Thread reader, pinger;

    CloudSocket(String url, Listener listener) {
        this.uri = URI.create(url);
        this.listener = listener;
    }

    void start() {
        if (running) return;
        running = true;
        reader = new Thread(this::loop, "naki-cloud");
        reader.start();
        pinger = new Thread(this::pings, "naki-cloud-ping");
        pinger.start();
    }

    void stop() {
        running = false;
        drop();
        if (reader != null) reader.interrupt();
        if (pinger != null) pinger.interrupt();
    }

    /** The network came back: try again right away instead of waiting out the pause. */
    void reconnectNow() {
        attempt = 0;
        if (out == null && reader != null) reader.interrupt();   // wakes it from the pause
    }

    boolean isOpen() {
        return out != null;
    }

    /** Sends one text message; false if the connection is down (the caller may drop it: state is resent on open). */
    boolean send(String text) {
        return frame(0x1, text.getBytes(StandardCharsets.UTF_8));
    }

    // ---- connection loop ----------------------------------------------------------------------------

    private void loop() {
        while (running) {
            String why = "closed";
            try {
                InputStream in = connect();
                attempt = 0;
                listener.onOpen(this);
                read(in);
            } catch (IOException e) {
                why = e.getClass().getSimpleName() + ": " + e.getMessage();
            } catch (RuntimeException e) {
                why = "error: " + e;
                Log.w(TAG, "cloud loop", e);
            }
            drop();
            if (!running) break;
            listener.onDown(why);
            if (restarting) {
                // the server is restarting: the new one takes connections at once; if not, the usual pauses follow
                restarting = false;
                attempt = 0;
                continue;
            }
            long pause = BACKOFF_S[Math.min(attempt++, BACKOFF_S.length - 1)];
            try {
                Thread.sleep(pause * 1000);
            } catch (InterruptedException ignored) {
                // reconnectNow() or stop()
            }
        }
    }

    private InputStream connect() throws IOException {
        boolean tls = "wss".equalsIgnoreCase(uri.getScheme());
        String host = uri.getHost();
        int port = uri.getPort() > 0 ? uri.getPort() : tls ? 443 : 80;
        Socket raw = new Socket();
        raw.connect(new InetSocketAddress(host, port), 10_000);
        raw.setTcpNoDelay(true);
        raw.setKeepAlive(true);
        raw.setSoTimeout(15_000);
        Socket s = raw;
        if (tls) {
            SSLSocket ssl = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(raw, host, port, true);
            ssl.startHandshake();
            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.getSession())) {
                ssl.close();
                throw new IOException("certificate does not match " + host);
            }
            s = ssl;
        }
        socket = s;
        InputStream in = new BufferedInputStream(s.getInputStream(), 8192);
        OutputStream o = s.getOutputStream();

        byte[] nonce = new byte[16];
        RANDOM.nextBytes(nonce);
        String key = Base64.encodeToString(nonce, Base64.NO_WRAP);
        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        if (uri.getRawQuery() != null) path += "?" + uri.getRawQuery();
        String req = "GET " + path + " HTTP/1.1\r\n"
                + "Host: " + host + (uri.getPort() > 0 ? ":" + port : "") + "\r\n"
                + "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\nSec-WebSocket-Version: 13\r\n"
                + "User-Agent: NakiLink\r\n\r\n";
        o.write(req.getBytes(StandardCharsets.US_ASCII));
        o.flush();

        String status = line(in);
        if (!status.startsWith("HTTP/1.1 101")) throw new IOException("handshake: " + status);
        String accept = null;
        for (String h; !(h = line(in)).isEmpty(); ) {
            int c = h.indexOf(':');
            if (c > 0 && h.substring(0, c).trim().equalsIgnoreCase("Sec-WebSocket-Accept")) accept = h.substring(c + 1).trim();
        }
        if (!expectedAccept(key).equals(accept)) throw new IOException("handshake: bad accept");
        // The server pings every 15 s (older servers: 45 s) and answers ours every 30 s: 75 s of silence means the
        // line is dead.
        s.setSoTimeout(75_000);
        out = o;
        return in;
    }

    private static String expectedAccept(String key) throws IOException {
        try {
            byte[] d = MessageDigest.getInstance("SHA-1")
                    .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII));
            return Base64.encodeToString(d, Base64.NO_WRAP);
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        for (int c; (c = in.read()) != -1; ) {
            if (c == '\n') return b.toString().trim();
            if (b.length() > 4096) throw new IOException("header too long");
            b.append((char) c);
        }
        throw new EOFException();
    }

    // ---- frames -------------------------------------------------------------------------------------

    private void read(InputStream in) throws IOException {
        ByteArrayOutputStream message = new ByteArrayOutputStream();
        while (running) {
            int b0 = in.read(), b1 = in.read();
            if (b0 < 0 || b1 < 0) throw new EOFException();
            boolean fin = (b0 & 0x80) != 0;
            int op = b0 & 0x0F;
            long len = b1 & 0x7F;
            if (len == 126) len = (readByte(in) << 8) | readByte(in);
            else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) len = (len << 8) | readByte(in);
            }
            if (len > MAX_MESSAGE) throw new IOException("message too big");
            byte[] mask = null;
            if ((b1 & 0x80) != 0) {
                mask = new byte[4];
                readFully(in, mask);
            }
            byte[] payload = new byte[(int) len];
            readFully(in, payload);
            if (mask != null) for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];

            switch (op) {
                case 0x0: case 0x1:
                    message.write(payload);
                    if (message.size() > MAX_MESSAGE) throw new IOException("message too big");
                    if (fin) {
                        String text = new String(message.toByteArray(), StandardCharsets.UTF_8);
                        message.reset();
                        listener.onText(text);
                    }
                    break;
                case 0x8: {
                    int code = payload.length >= 2 ? ((payload[0] & 0xFF) << 8) | (payload[1] & 0xFF) : 0;
                    if (code == CLOSE_RESTART) restarting = true;
                    frame(0x8, payload.length >= 2 ? new byte[]{payload[0], payload[1]} : new byte[0]);
                    throw new EOFException("closed by server" + (code > 0 ? " (" + code + ")" : ""));
                }
                case 0x9:
                    frame(0xA, payload);
                    break;
                default:
                    break;   // pong, binary: nothing to do
            }
        }
    }

    /** Client frames are always masked (RFC 6455 §5.3). */
    private boolean frame(int op, byte[] payload) {
        OutputStream o = out;
        if (o == null) return false;
        byte[] mask = new byte[4];
        RANDOM.nextBytes(mask);
        int len = payload.length;
        ByteArrayOutputStream f = new ByteArrayOutputStream(len + 14);
        f.write(0x80 | op);
        if (len < 126) f.write(0x80 | len);
        else if (len < 65536) {
            f.write(0x80 | 126);
            f.write(len >> 8);
            f.write(len);
        } else {
            f.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) f.write((int) ((long) len >> (8 * i)));
        }
        f.write(mask, 0, 4);
        for (int i = 0; i < len; i++) f.write(payload[i] ^ mask[i & 3]);
        try {
            synchronized (writeLock) {
                f.writeTo(o);
                o.flush();
            }
            return true;
        } catch (IOException e) {
            Log.w(TAG, "send failed: " + e.getMessage());
            drop();
            return false;
        }
    }

    private void pings() {
        while (running) {
            try {
                Thread.sleep(30_000);
            } catch (InterruptedException e) {
                if (!running) return;
                continue;
            }
            if (out != null) frame(0x9, "n".getBytes(StandardCharsets.US_ASCII));
        }
    }

    private void drop() {
        out = null;
        Socket s = socket;
        socket = null;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
                // already closed
            }
        }
    }

    private static int readByte(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) throw new EOFException();
        return b;
    }

    private static void readFully(InputStream in, byte[] buf) throws IOException {
        for (int off = 0; off < buf.length; ) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) throw new EOFException();
            off += n;
        }
    }

    @Override
    public String toString() {
        return String.format(Locale.ROOT, "CloudSocket(%s, open=%s)", uri.getHost(), isOpen());
    }
}
