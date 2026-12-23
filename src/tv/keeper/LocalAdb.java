package tv.keeper;

import android.content.Context;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;

import javax.crypto.Cipher;

/**
 * Minimal ADB client that talks to the TV's own adbd on 127.0.0.1:5555 to run one shell command.
 * The first connection makes the TV show "Allow USB debugging?" once for this app's key.
 */
final class LocalAdb {
    private static final int CNXN = 0x4e584e43, AUTH = 0x48545541, OPEN = 0x4e45504f,
            OKAY = 0x59414b4f, CLSE = 0x45534c43, WRTE = 0x45545257;
    private static final int AUTH_TOKEN = 1, AUTH_SIGNATURE = 2, AUTH_RSAPUBLICKEY = 3;
    private static final byte[] SHA1_PREFIX = {
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14};

    private final KeyPair keys;
    private final RSAPublicKey pub;

    LocalAdb(Context ctx) throws Exception {
        keys = loadOrCreateKeys(ctx);
        pub = (RSAPublicKey) keys.getPublic();
    }

    /** Runs a shell command and returns its output. Waits up to authTimeoutMs for the user to allow the key. */
    String shell(String cmd, int authTimeoutMs) throws Exception {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", 5555), 3000);
            s.setSoTimeout(authTimeoutMs);
            DataInputStream in = new DataInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();

            handshake(in, out);

            s.setSoTimeout(30000);
            send(out, OPEN, 1, 0, ("shell:" + cmd + "\0").getBytes("UTF-8"));
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            int remote = 0;
            while (true) {
                Msg m = read(in);
                if (m.cmd == OKAY) { remote = m.arg0; continue; }
                if (m.cmd == WRTE) {
                    result.write(m.data);
                    send(out, OKAY, 1, m.arg0, new byte[0]);
                    continue;
                }
                if (m.cmd == CLSE) {
                    send(out, CLSE, 1, remote, new byte[0]);
                    break;
                }
            }
            return result.toString("UTF-8");
        }
    }

    /**
     * Installs (updates) an APK the way "adb install" does: streams the file into "cmd package install -r -S size".
     * The TV's own adbd does the install, so no prompt appears. Returns pm's output ("Success" or the error).
     */
    String install(File apk, int authTimeoutMs) throws Exception {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", 5555), 3000);
            s.setSoTimeout(authTimeoutMs);
            DataInputStream in = new DataInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();
            handshake(in, out);
            s.setSoTimeout(120000);
            send(out, OPEN, 1, 0, ("exec:cmd package install -r -S " + apk.length() + "\0").getBytes("UTF-8"));
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            Msg m = read(in);
            if (m.cmd != OKAY) throw new IOException("adb refused the install stream");
            int remote = m.arg0;
            byte[] buf = new byte[4096]; // within the max payload we announced
            try (FileInputStream fi = new FileInputStream(apk)) {
                int n;
                while ((n = fi.read(buf)) > 0) {
                    send(out, WRTE, 1, remote, java.util.Arrays.copyOf(buf, n));
                    while (true) { // wait for the OKAY (flow control); collect any early output
                        Msg r = read(in);
                        if (r.cmd == OKAY) break;
                        if (r.cmd == WRTE) { result.write(r.data); send(out, OKAY, 1, remote, new byte[0]); }
                        if (r.cmd == CLSE) return result.toString("UTF-8");
                    }
                }
            }
            while (true) {
                Msg r = read(in);
                if (r.cmd == WRTE) { result.write(r.data); send(out, OKAY, 1, remote, new byte[0]); continue; }
                if (r.cmd == CLSE) { send(out, CLSE, 1, remote, new byte[0]); break; }
            }
            return result.toString("UTF-8");
        }
    }

    private void handshake(DataInputStream in, OutputStream out) throws Exception {
        send(out, CNXN, 0x01000000, 4096, "host::\0".getBytes("UTF-8"));
        boolean sentSignature = false;
        while (true) {
            Msg m = read(in);
            if (m.cmd == CNXN) return;
            if (m.cmd != AUTH || m.arg0 != AUTH_TOKEN) throw new IOException("unexpected adb reply");
            if (!sentSignature) {
                send(out, AUTH, AUTH_SIGNATURE, 0, sign(m.data));
                sentSignature = true;
            } else {
                // Key not yet trusted: offer the public key; the TV shows the "Allow" prompt.
                send(out, AUTH, AUTH_RSAPUBLICKEY, 0, publicKeyBlob());
            }
        }
    }

    // ---- protocol helpers ----

    private static final class Msg { int cmd, arg0, arg1; byte[] data; }

    private static void send(OutputStream out, int cmd, int a0, int a1, byte[] data) throws IOException {
        int sum = 0;
        for (byte b : data) sum += (b & 0xff);
        ByteBuffer h = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
        h.putInt(cmd).putInt(a0).putInt(a1).putInt(data.length).putInt(sum).putInt(~cmd);
        out.write(h.array());
        out.write(data);
        out.flush();
    }

    private static Msg read(DataInputStream in) throws IOException {
        byte[] hb = new byte[24];
        in.readFully(hb);
        ByteBuffer h = ByteBuffer.wrap(hb).order(ByteOrder.LITTLE_ENDIAN);
        Msg m = new Msg();
        m.cmd = h.getInt(); m.arg0 = h.getInt(); m.arg1 = h.getInt();
        int len = h.getInt();
        m.data = new byte[len];
        in.readFully(m.data);
        return m;
    }

    private byte[] sign(byte[] token) throws Exception {
        Cipher c = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        c.init(Cipher.ENCRYPT_MODE, keys.getPrivate());
        c.update(SHA1_PREFIX);
        c.update(token);
        return c.doFinal();
    }

    /** Android's adb public key format: base64(struct RSAPublicKey) + " name\0". */
    private byte[] publicKeyBlob() throws Exception {
        BigInteger n = pub.getModulus();
        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        int n0inv = r32.subtract(n.mod(r32).modInverse(r32)).intValue();
        BigInteger rr = BigInteger.ONE.shiftLeft(4096).mod(n);
        ByteBuffer b = ByteBuffer.allocate(4 + 4 + 256 + 256 + 4).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(64).putInt(n0inv).put(le256(n)).put(le256(rr)).putInt(pub.getPublicExponent().intValue());
        String s = Base64.encodeToString(b.array(), Base64.NO_WRAP) + " tvkeeper@tv\0";
        return s.getBytes("UTF-8");
    }

    private static byte[] le256(BigInteger v) {
        byte[] be = v.toByteArray(), le = new byte[256];
        for (int i = 0; i < 256 && i < be.length; i++) le[i] = be[be.length - 1 - i];
        return le;
    }

    private static KeyPair loadOrCreateKeys(Context ctx) throws Exception {
        File priv = new File(ctx.getFilesDir(), "adbkey"), pubf = new File(ctx.getFilesDir(), "adbkey.pub");
        KeyFactory kf = KeyFactory.getInstance("RSA");
        if (priv.exists() && pubf.exists()) {
            return new KeyPair(kf.generatePublic(new X509EncodedKeySpec(readAll(pubf))),
                    kf.generatePrivate(new PKCS8EncodedKeySpec(readAll(priv))));
        }
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        KeyPair kp = g.generateKeyPair();
        writeAll(priv, kp.getPrivate().getEncoded());
        writeAll(pubf, kp.getPublic().getEncoded());
        return kp;
    }

    private static byte[] readAll(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[(int) f.length()];
            new DataInputStream(in).readFully(b);
            return b;
        }
    }

    private static void writeAll(File f, byte[] b) throws IOException {
        try (FileOutputStream o = new FileOutputStream(f)) { o.write(b); }
    }
}
