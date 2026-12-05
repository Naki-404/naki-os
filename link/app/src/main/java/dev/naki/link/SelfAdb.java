package dev.naki.link;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.RSAKeyGenParameterSpec;

/**
 * Naki Link's own way to the TV's shell: the TV's ADB daemon, over the loopback (127.0.0.1:5555, open while the
 * TV's network debugging is on). Android 14 lets no app close other apps; the shell can (`am kill`), so this is how
 * Naki Link frees memory.
 *
 * <p>Safety: the key is an RSA key in the Android Keystore (it never leaves the TV's secure storage, not even to
 * Naki Link); the TV accepts it only after the owner says yes on its own screen once («Разрешить отладку?»); the
 * commands are fixed in Naki Link's code and never come from the cloud. Taking it back: Settings → Developer
 * options → Revoke USB debugging authorizations.
 *
 * <p>The protocol is ADB's plain one (protocol.txt in AOSP's adb): CNXN, AUTH with the key, then OPEN "shell:…",
 * WRTE/OKAY until CLSE.
 */
final class SelfAdb {
    static final String HOST = "127.0.0.1";
    static final int PORT = 5555;
    private static final String ALIAS = "naki-link-adb";
    private static final String TAG = "NakiAdb";
    private static final String PREFS = "self_adb", OK_KEY = "approved", REOPENED_KEY = "reopened_boot";

    private static final int A_CNXN = 0x4e584e43, A_AUTH = 0x48545541, A_OPEN = 0x4e45504f, A_OKAY = 0x59414b4f,
            A_CLSE = 0x45534c43, A_WRTE = 0x45545257;
    private static final int VERSION = 0x01000001, MAX_PAYLOAD = 256 * 1024;
    private static final int AUTH_TOKEN = 1, AUTH_SIGNATURE = 2, AUTH_RSAPUBLICKEY = 3;
    private static final int MAX_OUTPUT = 1024 * 1024;
    /** SHA-1's DigestInfo: adbd checks the token signature as an RSA PKCS#1 v1.5 signature of a SHA-1 digest. */
    private static final byte[] SHA1_INFO = {0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05,
            0x00, 0x04, 0x14};

    /** Why a shell command did not run. */
    static final class Failure extends IOException {
        enum Kind { PORT_CLOSED, NOT_APPROVED, DECLINED, BROKEN }

        final Kind kind;

        Failure(Kind kind, String message) {
            super(message);
            this.kind = kind;
        }
    }

    private SelfAdb() {}

    /** True once the TV has accepted Naki Link's key (the owner said «Разрешить» on the screen). */
    static boolean approved(Context c) {
        return prefs(c).getBoolean(OK_KEY, false);
    }

    /**
     * Runs one shell command and returns what it printed. mayAsk: the TV may show its «Разрешить отладку?» question
     * (only when the owner asked for something just now, never from a timer); askWaitMs: how long to wait for the
     * owner's answer.
     */
    static synchronized String shell(Context c, String command, boolean mayAsk, int askWaitMs) throws Failure {
        Socket s = open(c);
        try {
            android.util.Log.i(TAG, "connected to " + HOST + ":" + PORT);
            s.setSoTimeout(6000);
            s.setTcpNoDelay(true);
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
            OutputStream out = new BufferedOutputStream(s.getOutputStream());
            connect(c, s, in, out, mayAsk, askWaitMs);
            return run(s, in, out, command);
        } catch (Failure f) {
            android.util.Log.i(TAG, "shell: " + f.kind + " " + f.getMessage());
            throw f;
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            android.util.Log.w(TAG, "shell", e);
            throw new Failure(Failure.Kind.BROKEN, String.valueOf(e));
        } finally {
            try {
                s.close();
            } catch (IOException ignored) {
                // closed
            }
        }
    }

    /** A socket to the TV's adbd; after a reboot (TCL closes the port then) switches debugging back on once. */
    private static Socket open(Context c) throws Failure {
        Socket s = tryConnect();
        if (s != null) return s;
        int boot = android.provider.Settings.Global.getInt(c.getContentResolver(), "boot_count", -1);
        SharedPreferences p = prefs(c);
        if (!approved(c) || boot < 0 || p.getInt(REOPENED_KEY, -1) == boot
                || c.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") != PackageManager.PERMISSION_GRANTED) {
            throw new Failure(Failure.Kind.PORT_CLOSED, "network debugging is off");
        }
        p.edit().putInt(REOPENED_KEY, boot).apply();   // once per boot: never fight an owner who switched it off
        if (reopenPort(c) && (s = tryConnect()) != null) {
            LinkService.journal("[память] после перезагрузки включила отладку по сети");
            return s;
        }
        throw new Failure(Failure.Kind.PORT_CLOSED, "network debugging is off, switching it on did not help");
    }

    private static Socket tryConnect() {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(HOST, PORT), 1500);
            return s;
        } catch (IOException e) {
            try {
                s.close();
            } catch (IOException ignored) {
                // closed
            }
            return null;
        }
    }

    /**
     * TCL's firmware opens port 5555 when «Отладка по USB» (adb_enabled) is switched on and closes it at boot:
     * switch it off and on again (WRITE_SECURE_SETTINGS, granted once over ADB) and wait for the port.
     */
    private static boolean reopenPort(Context c) {
        android.content.ContentResolver cr = c.getContentResolver();
        try {
            if (android.provider.Settings.Global.getInt(cr, android.provider.Settings.Global.ADB_ENABLED, 0) == 1) {
                android.provider.Settings.Global.putInt(cr, android.provider.Settings.Global.ADB_ENABLED, 0);
                Thread.sleep(1500);
            }
            android.provider.Settings.Global.putInt(cr, android.provider.Settings.Global.ADB_ENABLED, 1);
            for (int i = 0; i < 30; i++) {
                Thread.sleep(500);
                Socket probe = tryConnect();
                if (probe != null) {
                    probe.close();
                    return true;
                }
            }
        } catch (SecurityException | IOException e) {
            android.util.Log.w(TAG, "reopen", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return false;
    }

    private static void connect(Context c, Socket s, DataInputStream in, OutputStream out, boolean mayAsk,
                                int askWaitMs) throws IOException, GeneralSecurityException {
        send(out, A_CNXN, VERSION, MAX_PAYLOAD, "host::\0".getBytes(StandardCharsets.US_ASCII));
        boolean signed = false, offered = false;
        while (true) {
            Message m;
            try {
                m = read(in);
            } catch (SocketTimeoutException e) {
                if (offered) throw new Failure(Failure.Kind.NOT_APPROVED, "no answer on the TV's screen");
                throw e;
            }
            if (m.command == A_CNXN) {
                if (!approved(c)) prefs(c).edit().putBoolean(OK_KEY, true).apply();
                s.setSoTimeout(15000);
                return;
            }
            if (m.command != A_AUTH || m.arg0 != AUTH_TOKEN) throw new IOException("unexpected " + Integer.toHexString(m.command));
            android.util.Log.i(TAG, "auth token, signed=" + signed + " offered=" + offered);
            if (!signed) {   // first token: sign it; the TV knows the key if it was allowed before
                send(out, A_AUTH, AUTH_SIGNATURE, 0, sign(m.data));
                signed = true;
            } else if (!offered) {   // second token: the key is unknown here
                if (approved(c)) prefs(c).edit().putBoolean(OK_KEY, false).apply();   // allowed once, revoked since
                if (!mayAsk) throw new Failure(Failure.Kind.NOT_APPROVED, "the TV does not know Naki Link's key");
                send(out, A_AUTH, AUTH_RSAPUBLICKEY, 0, publicKey());
                offered = true;
                s.setSoTimeout(Math.max(5000, askWaitMs));   // the owner answers on the TV's screen
            } else {
                throw new Failure(Failure.Kind.DECLINED, "the TV declined Naki Link's key");
            }
        }
    }

    private static String run(Socket s, DataInputStream in, OutputStream out, String command) throws IOException {
        final int local = 1;
        send(out, A_OPEN, local, 0, ("shell:" + command + "\0").getBytes(StandardCharsets.UTF_8));
        ByteArrayOutputStream text = new ByteArrayOutputStream();
        int remote = 0;
        while (true) {
            Message m = read(in);
            if (m.command == A_OKAY) {
                remote = m.arg0;
            } else if (m.command == A_WRTE) {
                remote = m.arg0;
                if (text.size() < MAX_OUTPUT) text.write(m.data, 0, Math.min(m.data.length, MAX_OUTPUT - text.size()));
                send(out, A_OKAY, local, remote, new byte[0]);
            } else if (m.command == A_CLSE) {
                if (remote != 0) send(out, A_CLSE, local, remote, new byte[0]);
                return text.toString(StandardCharsets.UTF_8.name());
            } else if (m.command != A_CNXN) {   // a repeated CNXN is harmless
                throw new IOException("unexpected " + Integer.toHexString(m.command));
            }
        }
    }

    // ---- messages ------------------------------------------------------------------------------------------

    private static final class Message {
        int command, arg0, arg1;
        byte[] data;
    }

    private static void send(OutputStream out, int command, int arg0, int arg1, byte[] data) throws IOException {
        ByteBuffer h = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
        int sum = 0;
        for (byte b : data) sum += b & 0xff;
        h.putInt(command).putInt(arg0).putInt(arg1).putInt(data.length).putInt(sum).putInt(~command);
        out.write(h.array());
        out.write(data);
        out.flush();
    }

    private static Message read(DataInputStream in) throws IOException {
        byte[] head = new byte[24];
        in.readFully(head);
        ByteBuffer h = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
        Message m = new Message();
        m.command = h.getInt();
        m.arg0 = h.getInt();
        m.arg1 = h.getInt();
        int length = h.getInt();
        h.getInt();   // checksum: not used since protocol 0x01000001
        if (h.getInt() != ~m.command) throw new IOException("bad message");
        if (length < 0 || length > MAX_PAYLOAD) throw new IOException("message too long: " + length);
        m.data = new byte[length];
        in.readFully(m.data);
        return m;
    }

    // ---- the key -------------------------------------------------------------------------------------------

    private static byte[] sign(byte[] token) throws GeneralSecurityException, IOException {
        Signature sig = Signature.getInstance("NONEwithRSA");
        sig.initSign(privateKey());
        sig.update(SHA1_INFO);
        sig.update(token);
        return sig.sign();
    }

    private static PrivateKey privateKey() throws GeneralSecurityException, IOException {
        KeyStore ks = keyStore();
        if (!ks.containsAlias(ALIAS)) {
            KeyPairGenerator g = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore");
            g.initialize(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(new RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F4))
                    .setDigests(KeyProperties.DIGEST_NONE)
                    .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                    .build());
            g.generateKeyPair();
        }
        return (PrivateKey) ks.getKey(ALIAS, null);
    }

    /** The public key the way adbd stores it: android_pubkey_encode, base64, then the key's name. */
    private static byte[] publicKey() throws GeneralSecurityException, IOException {
        privateKey();   // made if missing
        RSAPublicKey pub = (RSAPublicKey) keyStore().getCertificate(ALIAS).getPublicKey();
        return (Base64.encodeToString(encode(pub.getModulus(), pub.getPublicExponent().intValue()), Base64.NO_WRAP)
                + " naki-link@tv\0").getBytes(StandardCharsets.US_ASCII);
    }

    /** struct RSAPublicKey { u32 len; u32 n0inv; u8 n[256]; u8 rr[256]; u32 exponent; }, little-endian. */
    static byte[] encode(BigInteger n, int exponent) {
        int bytes = 256, words = bytes / 4;
        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0inv = r32.subtract(n.mod(r32).modInverse(r32));
        BigInteger rr = BigInteger.ONE.shiftLeft(bytes * 8 * 2).mod(n);
        ByteBuffer b = ByteBuffer.allocate(4 + 4 + bytes + bytes + 4).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(words).putInt(n0inv.intValue()).put(littleEndian(n, bytes)).put(littleEndian(rr, bytes)).putInt(exponent);
        return b.array();
    }

    private static byte[] littleEndian(BigInteger v, int size) {
        byte[] big = v.toByteArray();
        byte[] out = new byte[size];
        for (int i = 0; i < size && i < big.length; i++) out[i] = big[big.length - 1 - i];
        return out;
    }

    private static KeyStore keyStore() throws GeneralSecurityException, IOException {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        return ks;
    }

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
