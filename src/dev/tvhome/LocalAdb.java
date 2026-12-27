package dev.tvhome;

import android.content.Context;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

import javax.crypto.Cipher;

/**
 * Shell access through the box's own adbd at 127.0.0.1:5555, so the assistant can press keys,
 * start apps and read the screen with the shell user's rights, as adb from a laptop would.
 *
 * Speaks the legacy TCP protocol (no TLS) with an RSA key made on first use. The TV then asks
 * "Allow USB debugging?" once; "Always allow" must be ticked, as every call opens a new
 * connection. adbd only listens while service.adb.tcp.port is set, which a reboot may clear.
 * Everything here blocks: call it off the main thread. Calls run in parallel (adbd takes many
 * connections), and interrupting the calling thread ends a call within a quarter second.
 */
final class LocalAdb {

    static final class Result {
        final String output;
        /** The command's exit status; -1 if unknown (output cut short, or the shell exited early). */
        final int exitCode;
        /** The command was still running at the timeout; output is what it printed until then. */
        final boolean stopped;

        Result(String output, int exitCode) {
            this(output, exitCode, false);
        }

        Result(String output, int exitCode, boolean stopped) {
            this.output = output;
            this.exitCode = exitCode;
            this.stopped = stopped;
        }
    }

    private static final String HOST = "127.0.0.1";
    private static final int PORT = 5555;
    /** For available() and status(): plenty for a local handshake, short enough for a settings page. */
    private static final int PROBE_MS = 3000;
    /** A positive available() is trusted this long, so a run of key presses skips a handshake each. */
    private static final long AVAILABLE_MS = 10000;
    private static volatile long availableUntil;

    private static KeyPair key;

    private LocalAdb() {
    }

    /**
     * Runs command with sh -c as the shell user, stdin empty; stderr is mixed into the output. A
     * command still running at the timeout returns what it printed so far, exit code -1.
     */
    static Result shell(Context c, String command, int timeoutMs) throws IOException {
        try {
            return Wire.shell(key(c), HOST, PORT, command, timeoutMs);
        } catch (ConnectException e) {
            availableUntil = 0; // adbd went away, e.g. its port was reset
            throw e;
        }
    }

    /** The screen as PNG bytes; secure video comes out black. */
    static byte[] screencap(Context c, int timeoutMs) throws IOException {
        return Wire.screencap(key(c), HOST, PORT, timeoutMs);
    }

    /**
     * True if adbd answers and already allows our key; never shows the TV's prompt. Takes up to
     * PROBE_MS, longer on first use while the key is made: call it from a background thread only.
     */
    static boolean available(Context c) {
        if (System.nanoTime() / 1000000 < availableUntil) {
            return true;
        }
        try {
            new Wire(key(c), HOST, PORT, PROBE_MS, false).close();
            availableUntil = System.nanoTime() / 1000000 + AVAILABLE_MS;
            return true;
        } catch (IOException | RuntimeException e) {
            availableUntil = 0;
            return false;
        }
    }

    /**
     * "ok", "no adbd on 127.0.0.1:5555", "waiting for the TV to allow debugging" or an error.
     * Offers our key, so the TV shows its prompt if it doesn't know the key yet. Background
     * threads only, like available().
     */
    static String status(Context c) {
        if (Wire.waiting) {
            return Wire.WAITING; // another call has the prompt up already
        }
        try {
            new Wire(key(c), HOST, PORT, PROBE_MS, true).close();
            return "ok";
        } catch (IOException | RuntimeException e) {
            return e.getMessage() != null ? e.getMessage() : e.toString();
        }
    }

    private static synchronized KeyPair key(Context c) throws IOException {
        if (key == null) {
            key = Wire.loadKey(c.getFilesDir());
        }
        return key;
    }

    /**
     * One connection to adbd, logged in and used for a single stream. No Android classes in here,
     * so a desktop JVM can test it against a real device.
     */
    static final class Wire implements Closeable {

        static final String WAITING = "waiting for the TV to allow debugging";
        /** True while a connection has offered our key and adbd waits for the user's answer. */
        static volatile boolean waiting;

        private static final int CNXN = 0x4e584e43, AUTH = 0x48545541, OPEN = 0x4e45504f,
                OKAY = 0x59414b4f, WRTE = 0x45545257, CLSE = 0x45534c43;
        private static final int TOKEN = 1, SIGNATURE = 2, RSA_PUBLIC_KEY = 3;
        private static final int VERSION = 0x01000001;
        private static final int MAX_DATA = 256 * 1024;
        /** adbd's own payload limit; a longer packet means whatever is on the port isn't adbd. */
        private static final int MAX_PACKET = 1024 * 1024;
        private static final int LOCAL_ID = 1;
        /** DER DigestInfo prefix for SHA-1: adbd checks the token as if it were a SHA-1 digest. */
        private static final byte[] SHA1_PREFIX = {0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
                0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14};
        private static final String RC = "__rc=";
        private static final int MAX_OUTPUT = 1 << 20;
        private static final int MAX_PNG = 16 << 20;
        /** How often a blocked read wakes to check for a cancel. */
        private static final int SLICE_MS = 250;

        private final Socket socket = new Socket();
        private final int timeoutMs;
        private final long deadline;
        private DataInputStream in;
        private OutputStream out;
        private int maxData = MAX_DATA;
        /** stream() stopped at the deadline with the stream still open. */
        private boolean timedOut;
        // The last packet read.
        private int command, arg0, arg1;
        private byte[] data;

        /** Connects and logs in with key; with offerKey false, fails rather than show the TV's prompt. */
        Wire(KeyPair key, String host, int port, int timeoutMs, boolean offerKey) throws IOException {
            this.timeoutMs = Math.max(1, timeoutMs);
            deadline = now() + this.timeoutMs;
            try {
                try {
                    socket.connect(new InetSocketAddress(host, port), this.timeoutMs);
                } catch (IOException e) {
                    throw new ConnectException("no adbd on " + host + ":" + port);
                }
                socket.setTcpNoDelay(true);
                in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
                out = socket.getOutputStream();
                login(key, offerKey);
            } catch (IOException | RuntimeException e) {
                close();
                throw e;
            }
        }

        /** The whole of command's output, with its exit status from a marker echoed after it. */
        static Result shell(KeyPair key, String host, int port, String command, int timeoutMs)
                throws IOException {
            byte[] bytes;
            boolean stopped;
            try (Wire wire = new Wire(key, host, port, timeoutMs, true)) {
                // stdin is adbd's socket, which never closes: a command reading it would wait for
                // the deadline. Newlines, not ";", so a command ending in "&" or a "# comment" works.
                bytes = wire.stream("shell:exec </dev/null\n" + command + "\necho " + RC + "$?", MAX_OUTPUT);
                stopped = wire.timedOut;
            }
            if (stopped) {
                return new Result(new String(bytes, StandardCharsets.UTF_8) + "\n[stopped after "
                        + Math.max(1, timeoutMs / 1000) + " s, still running]", -1, true);
            }
            if (bytes.length > MAX_OUTPUT) {
                String head = new String(bytes, 0, MAX_OUTPUT, StandardCharsets.UTF_8);
                return new Result(head + "\n[output cut at 1 MB]", -1);
            }
            String text = new String(bytes, StandardCharsets.UTF_8);
            int at = text.lastIndexOf(RC);
            if (at >= 0 && text.endsWith("\n")) {
                try {
                    int code = Integer.parseInt(text.substring(at + RC.length(), text.length() - 1));
                    return new Result(text.substring(0, at), code);
                } catch (NumberFormatException e) {
                    // The command printed the marker itself and ours never came: status unknown.
                }
            }
            return new Result(text, -1);
        }

        static byte[] screencap(KeyPair key, String host, int port, int timeoutMs) throws IOException {
            byte[] png;
            try (Wire wire = new Wire(key, host, port, timeoutMs, true)) {
                png = wire.stream("exec:screencap -p", MAX_PNG);
                if (wire.timedOut) {
                    throw new SocketTimeoutException("screencap timed out");
                }
            }
            if (png.length > MAX_PNG) {
                throw new IOException("screencap over 16 MB");
            }
            if (png.length < 8 || png[0] != (byte) 0x89 || png[1] != 'P' || png[2] != 'N' || png[3] != 'G') {
                // Not a PNG: screencap printed why instead.
                String why = new String(png, 0, Math.min(png.length, 200), StandardCharsets.UTF_8);
                throw new IOException("screencap failed: " + why.trim());
            }
            return png;
        }

        /** Our key pair from dir (PKCS#8 adbkey, X.509 adbkey.pub), made on first use. */
        static KeyPair loadKey(File dir) throws IOException {
            File privateFile = new File(dir, "adbkey");
            File publicFile = new File(dir, "adbkey.pub");
            try {
                if (privateFile.isFile() && publicFile.isFile()) {
                    KeyFactory rsa = KeyFactory.getInstance("RSA");
                    try {
                        RSAPublicKey publicKey = (RSAPublicKey) rsa.generatePublic(
                                new X509EncodedKeySpec(Files.readAllBytes(publicFile.toPath())));
                        RSAPrivateKey privateKey = (RSAPrivateKey) rsa.generatePrivate(
                                new PKCS8EncodedKeySpec(Files.readAllBytes(privateFile.toPath())));
                        if (publicKey.getModulus().equals(privateKey.getModulus())) {
                            return new KeyPair(publicKey, privateKey);
                        }
                    } catch (InvalidKeySpecException e) {
                        // Damaged, e.g. cut short by a crash: a new key, which the TV must allow again.
                    }
                }
                KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
                generator.initialize(2048);
                KeyPair pair = generator.generateKeyPair();
                Files.write(privateFile.toPath(), pair.getPrivate().getEncoded());
                Files.write(publicFile.toPath(), pair.getPublic().getEncoded());
                return pair;
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e); // every Android has RSA
            }
        }

        /** key as adb_keys holds it: base64 of Android's RSAPublicKey struct (libcrypto_utils). */
        static String publicKey(RSAPublicKey key) {
            BigInteger n = key.getModulus();
            BigInteger word = BigInteger.ONE.shiftLeft(32);
            ByteBuffer struct = ByteBuffer.allocate(4 + 4 + 256 + 256 + 4).order(ByteOrder.LITTLE_ENDIAN);
            struct.putInt(64); // modulus length in 32-bit words
            struct.putInt(n.mod(word).modInverse(word).negate().intValue()); // n0inv = -1/n mod 2^32
            struct.put(littleEndian(n));
            struct.put(littleEndian(BigInteger.ONE.shiftLeft(4096).mod(n))); // rr = (2^2048)^2 mod n
            struct.putInt(key.getPublicExponent().intValue());
            return Base64.getEncoder().encodeToString(struct.array());
        }

        /**
         * Opens service, e.g. "shell:ls", and returns everything it writes until it closes; stops
         * reading once past maxBytes, so a longer result means it was cut short. At the deadline
         * it returns what came so far and sets timedOut.
         */
        byte[] stream(String service, int maxBytes) throws IOException {
            byte[] name = (service + "\0").getBytes(StandardCharsets.UTF_8);
            if (name.length > maxData) {
                throw new IOException("command too long for adbd: " + name.length + " bytes");
            }
            send(OPEN, LOCAL_ID, 0, name);
            ByteArrayOutputStream result = new ByteArrayOutputStream();
            boolean opened = false;
            while (result.size() <= maxBytes) {
                try {
                    read();
                } catch (SocketTimeoutException e) {
                    if (!opened) {
                        throw e;
                    }
                    timedOut = true;
                    break;
                }
                if (command == OKAY) {
                    opened = true;
                } else if (command == WRTE) {
                    result.write(data, 0, data.length);
                    send(OKAY, LOCAL_ID, arg0, new byte[0]);
                } else if (command == CLSE) {
                    if (!opened) {
                        throw new IOException("adbd refused " + service.substring(0, service.indexOf(':') + 1));
                    }
                    break;
                }
            }
            return result.toByteArray();
        }

        @Override
        public void close() {
            try {
                socket.close();
            } catch (IOException e) {
                // Closed either way.
            }
        }

        private void login(KeyPair key, boolean offerKey) throws IOException {
            send(CNXN, VERSION, MAX_DATA, "host::\0".getBytes(StandardCharsets.US_ASCII));
            read();
            if (command == AUTH && arg0 == TOKEN) {
                send(AUTH, SIGNATURE, 0, sign(key.getPrivate(), data));
                read();
            }
            if (command == AUTH && arg0 == TOKEN) {
                // adbd doesn't know our key: offering it makes the TV ask the user.
                if (!offerKey) {
                    throw new IOException("debugging not allowed for TV Home yet");
                }
                if (waiting) {
                    throw new IOException(WAITING); // one prompt at a time
                }
                String offer = publicKey((RSAPublicKey) key.getPublic()) + " tvhome@tv\0";
                send(AUTH, RSA_PUBLIC_KEY, 0, offer.getBytes(StandardCharsets.US_ASCII));
                waiting = true;
                try {
                    read();
                } catch (SocketTimeoutException e) {
                    throw new IOException(WAITING);
                } finally {
                    waiting = false;
                }
            }
            if (command != CNXN) {
                throw new IOException(command == AUTH ? "the TV did not allow debugging"
                        : "unexpected adb packet 0x" + Integer.toHexString(command));
            }
            maxData = arg1;
        }

        /** Signs the token the way adbd checks it: PKCS#1 v1.5 over a SHA-1 DigestInfo. */
        private static byte[] sign(PrivateKey key, byte[] token) throws IOException {
            try {
                // RSA "encryption" with the private key and PKCS#1 padding is a raw signature.
                Cipher rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding");
                rsa.init(Cipher.ENCRYPT_MODE, key);
                rsa.update(SHA1_PREFIX);
                return rsa.doFinal(token);
            } catch (GeneralSecurityException e) {
                throw new IOException("cannot sign the adb token", e);
            }
        }

        /** Sends a packet: six little-endian u32 (command, arg0, arg1, length, sum, magic), then data. */
        private void send(int command, int arg0, int arg1, byte[] payload) throws IOException {
            int sum = 0;
            for (byte b : payload) {
                sum += b & 0xff;
            }
            ByteBuffer packet = ByteBuffer.allocate(24 + payload.length).order(ByteOrder.LITTLE_ENDIAN);
            packet.putInt(command).putInt(arg0).putInt(arg1).putInt(payload.length).putInt(sum)
                    .putInt(~command).put(payload);
            out.write(packet.array());
        }

        /** Reads the next packet into command, arg0, arg1 and data. */
        private void read() throws IOException {
            byte[] header = new byte[24];
            try {
                readFully(header);
                ByteBuffer fields = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
                command = fields.getInt();
                arg0 = fields.getInt();
                arg1 = fields.getInt();
                int length = fields.getInt();
                fields.getInt(); // data sum, which adbd 0x01000001 and later neither checks nor needs
                if (fields.getInt() != ~command || length < 0 || length > MAX_PACKET) {
                    throw new IOException("not adbd: bad packet header");
                }
                data = new byte[length];
                readFully(data);
            } catch (SocketTimeoutException e) {
                throw new SocketTimeoutException("adb timed out after " + timeoutMs + " ms");
            } catch (EOFException e) {
                throw new IOException("adbd closed the connection");
            }
        }

        /** Fills buffer before the deadline; socket reads ignore interrupts, so it polls for one. */
        private void readFully(byte[] buffer) throws IOException {
            for (int off = 0; off < buffer.length; ) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedIOException("cancelled");
                }
                long left = deadline - now();
                if (left <= 0) {
                    throw new SocketTimeoutException();
                }
                socket.setSoTimeout((int) Math.min(left, SLICE_MS));
                try {
                    int n = in.read(buffer, off, buffer.length - off);
                    if (n < 0) {
                        throw new EOFException();
                    }
                    off += n;
                } catch (SocketTimeoutException e) {
                    // A slice passed: check the deadline and for a cancel, then read on.
                }
            }
        }

        /** The low 256 bytes of value, least significant first. */
        private static byte[] littleEndian(BigInteger value) {
            byte[] big = value.toByteArray();
            byte[] little = new byte[256];
            for (int i = 0; i < little.length && i < big.length; i++) {
                little[i] = big[big.length - 1 - i];
            }
            return little;
        }

        private static long now() {
            return System.nanoTime() / 1000000;
        }
    }
}
