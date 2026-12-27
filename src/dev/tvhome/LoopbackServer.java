package dev.tvhome;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.MalformedURLException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A tiny HTTP server on 127.0.0.1 for what other players can't get from TV Home directly. Kodi and
 * VLC can't read TV Home's files, so generated .strm (KODIPROP) and .m3u (EXTVLCOPT) bodies are
 * served from memory; and MediaPlayer only treats a URL as HLS when it contains "m3u8", so a
 * playlist at another URL is fetched with the source's headers and served as /h/token/index.m3u8,
 * its URIs made absolute so segments still come straight from the server. Every path carries a
 * random token that expires; nothing is read from disk. Starts on first use, stops when idle.
 */
final class LoopbackServer {

    /** .strm and .m3u bodies: Kodi may take a while to start before it asks. */
    private static final long TEXT_TTL_MS = 5 * 60 * 1000;
    /** An HLS wrapper lives while MediaPlayer keeps reloading it, then this long. */
    private static final long HLS_TTL_MS = 2 * 60 * 1000;
    private static final int ACCEPT_TIMEOUT_MS = 30 * 1000;
    private static final int CONNECT_TIMEOUT_MS = 6000;
    private static final int READ_TIMEOUT_MS = 8000;
    private static final int MAX_PLAYLIST = 4 << 20;
    private static final int MAX_REDIRECTS = 5;
    private static final Pattern URI_ATTRIBUTE = Pattern.compile("URI=\"([^\"]*)\"");
    private static final SecureRandom RANDOM = new SecureRandom();

    /** A served path: a fixed body, or an upstream playlist fetched on every request. */
    private static final class Entry {
        final byte[] body;
        final String type;
        final IptvStream stream;
        volatile long expires;

        Entry(byte[] body, String type, IptvStream stream, long ttl) {
            this.body = body;
            this.type = type;
            this.stream = stream;
            this.expires = now() + ttl;
        }
    }

    /** The result of fetch(): status, the URL after redirects and up to limit bytes of body. */
    static final class Fetched {
        final int code;
        final URL url;
        final byte[] body;

        Fetched(int code, URL url, byte[] body) {
            this.code = code;
            this.url = url;
            this.body = body;
        }

        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    private static final Map<String, Entry> ENTRIES = new ConcurrentHashMap<>();
    private static ServerSocket server;

    private LoopbackServer() {
    }

    /** Serves body at a new http://127.0.0.1 URL ending in extension (".strm", ".m3u"); null if it can't listen. */
    static String serveText(String prefix, String extension, String body) {
        return add("/" + prefix + "/" + token() + extension,
                new Entry(body.getBytes(StandardCharsets.UTF_8), "audio/x-mpegurl; charset=utf-8", null,
                        TEXT_TTL_MS));
    }

    /** stream's HLS playlist at a URL MediaPlayer recognises as HLS; null if it can't listen. */
    static String wrapHls(IptvStream stream) {
        return add("/h/" + token() + "/index.m3u8",
                new Entry(null, "application/vnd.apple.mpegurl", stream, HLS_TTL_MS));
    }

    /** Stops serving url (from serveText or wrapHls) at once. */
    static void revoke(String url) {
        if (url == null) {
            return;
        }
        int path = url.indexOf('/', "http://127.0.0.1:".length());
        if (path > 0) {
            ENTRIES.remove(url.substring(path));
        }
    }

    private static synchronized String add(String path, Entry entry) {
        try {
            if (server == null || server.isClosed()) {
                ServerSocket socket = new ServerSocket(0, 16, InetAddress.getByAddress(new byte[]{127, 0, 0, 1}));
                socket.setSoTimeout(ACCEPT_TIMEOUT_MS);
                server = socket;
                Thread thread = new Thread(() -> accept(socket), "loopback");
                thread.setDaemon(true);
                thread.start();
            }
            ENTRIES.put(path, entry);
            return "http://127.0.0.1:" + server.getLocalPort() + path;
        } catch (IOException e) {
            return null;
        }
    }

    private static void accept(ServerSocket socket) {
        while (true) {
            try {
                Socket client = socket.accept();
                Thread thread = new Thread(() -> handle(client), "loopback-request");
                thread.setDaemon(true);
                thread.start();
            } catch (SocketTimeoutException e) {
                if (stopIfIdle(socket)) {
                    return;
                }
            } catch (IOException e) {
                stopIfIdle(socket);
                return;
            }
        }
    }

    /** Drops expired tokens; with none left, closes the socket so the next add() opens a new one. */
    private static synchronized boolean stopIfIdle(ServerSocket socket) {
        long now = now();
        for (Iterator<Entry> it = ENTRIES.values().iterator(); it.hasNext(); ) {
            if (it.next().expires < now) {
                it.remove();
            }
        }
        if (!ENTRIES.isEmpty() && !socket.isClosed()) {
            return false;
        }
        try {
            socket.close();
        } catch (IOException e) {
            // closing anyway
        }
        if (server == socket) {
            server = null;
        }
        return true;
    }

    // --- Requests --------------------------------------------------------------------------------

    private static void handle(Socket client) {
        try (Socket socket = client) {
            socket.setSoTimeout(READ_TIMEOUT_MS);
            InputStream in = new BufferedInputStream(socket.getInputStream());
            String request = readLine(in);
            while (!readLine(in).isEmpty()) {
                // request headers: nothing in them changes the answer
            }
            OutputStream out = socket.getOutputStream();
            String[] parts = request.split(" ");
            if (parts.length < 2) {
                respond(out, 400, "Bad Request", "text/plain", new byte[0], false);
                return;
            }
            boolean head = parts[0].equals("HEAD");
            if (!head && !parts[0].equals("GET")) {
                respond(out, 405, "Method Not Allowed", "text/plain", new byte[0], false);
                return;
            }
            String path = parts[1];
            int query = path.indexOf('?');
            Entry entry = ENTRIES.get(query < 0 ? path : path.substring(0, query));
            if (entry == null || entry.expires < now()) {
                respond(out, 404, "Not Found", "text/plain", new byte[0], head);
                return;
            }
            if (entry.stream == null) {
                respond(out, 200, "OK", entry.type, entry.body, head);
                return;
            }
            entry.expires = now() + HLS_TTL_MS;
            Fetched fetched;
            try {
                fetched = fetch(entry.stream.url, entry.stream.headers, MAX_PLAYLIST);
            } catch (IOException e) {
                respond(out, 502, "Bad Gateway", "text/plain", new byte[0], head);
                return;
            }
            if (fetched.code != 200) {
                // Passed on, so the player fails with the server's answer instead of waiting.
                respond(out, fetched.code, "Upstream", "text/plain", new byte[0], head);
                return;
            }
            String text = fetched.text();
            if (!text.trim().startsWith("#EXTM3U") && !text.startsWith("﻿#EXTM3U")) {
                respond(out, 502, "Bad Gateway", "text/plain", new byte[0], head);
                return;
            }
            respond(out, 200, "OK", entry.type,
                    absolute(text, fetched.url).getBytes(StandardCharsets.UTF_8), head);
        } catch (IOException | RuntimeException e) {
            // The player hung up or sent nonsense: nothing to answer.
        }
    }

    private static void respond(OutputStream out, int code, String reason, String type, byte[] body,
            boolean head) throws IOException {
        String headers = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Connection: close\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.ISO_8859_1));
        if (!head) {
            out.write(body);
        }
        out.flush();
    }

    /** One CRLF- or LF-terminated line of at most 8 KB; "" at the end of the stream. */
    private static String readLine(InputStream in) throws IOException {
        StringBuilder line = new StringBuilder();
        for (int b; (b = in.read()) != -1 && b != '\n'; ) {
            if (line.length() > 8192) {
                throw new IOException("Line too long");
            }
            if (b != '\r') {
                line.append((char) b);
            }
        }
        return line.toString();
    }

    /** The playlist with every segment, variant, key and media URI resolved against base. */
    static String absolute(String playlist, URL base) {
        StringBuilder out = new StringBuilder(playlist.length() + 1024);
        for (String line : playlist.split("\r?\n", -1)) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                out.append(line);
            } else if (trimmed.startsWith("#")) {
                Matcher matcher = URI_ATTRIBUTE.matcher(line);
                StringBuffer tag = new StringBuffer();
                while (matcher.find()) {
                    matcher.appendReplacement(tag,
                            Matcher.quoteReplacement("URI=\"" + resolve(base, matcher.group(1)) + "\""));
                }
                matcher.appendTail(tag);
                out.append(tag);
            } else {
                out.append(resolve(base, trimmed));
            }
            out.append('\n');
        }
        return out.toString();
    }

    private static String resolve(URL base, String uri) {
        try {
            return new URL(base, uri).toString();
        } catch (MalformedURLException e) {
            return uri;
        }
    }

    // --- Upstream --------------------------------------------------------------------------------

    /**
     * GETs url with headers, following up to five redirects (http to https too, which
     * HttpURLConnection won't), and reads up to limit bytes of the body (an error page's too).
     */
    static Fetched fetch(String url, Map<String, String> headers, int limit) throws IOException {
        URL current = new URL(url);
        for (int hop = 0; ; hop++) {
            HttpURLConnection connection = (HttpURLConnection) current.openConnection();
            try {
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
                connection.setReadTimeout(READ_TIMEOUT_MS);
                for (Map.Entry<String, String> header : headers.entrySet()) {
                    String name = header.getKey();
                    // Credentials stay with the host they were given for.
                    if (hop > 0 && name.equalsIgnoreCase("Authorization")) {
                        continue;
                    }
                    connection.setRequestProperty(name, header.getValue());
                }
                connection.setRequestProperty("Accept-Encoding", "identity");
                int code = connection.getResponseCode();
                String location = connection.getHeaderField("Location");
                if (code >= 300 && code < 400 && location != null && hop < MAX_REDIRECTS) {
                    current = new URL(current, location);
                    continue;
                }
                InputStream in = code >= 400 ? connection.getErrorStream() : connection.getInputStream();
                return new Fetched(code, connection.getURL(), read(in, limit));
            } finally {
                connection.disconnect();
            }
        }
    }

    private static byte[] read(InputStream in, int limit) throws IOException {
        if (in == null) {
            return new byte[0];
        }
        try (InputStream body = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(16 * 1024);
            byte[] buffer = new byte[8192];
            for (int n; out.size() < limit && (n = body.read(buffer, 0, Math.min(buffer.length,
                    limit - out.size()))) != -1; ) {
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static String token() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        StringBuilder hex = new StringBuilder(32);
        for (byte b : bytes) {
            hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
        }
        return hex.toString();
    }

    private static long now() {
        return System.currentTimeMillis();
    }
}
