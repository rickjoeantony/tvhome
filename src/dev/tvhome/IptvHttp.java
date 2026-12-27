package dev.tvhome;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipInputStream;

/**
 * HTTP GET for IPTV playlists, panels and portals. HttpURLConnection alone is not enough: it won't
 * follow a redirect between http and https, sends a Dalvik User-Agent that some panels block, and
 * IPTV servers send wrong Content-Type and charset headers. This follows redirects itself, always
 * sends a User-Agent, unpacks gzip or zip by their magic bytes and decodes UTF-8 with a
 * windows-1252 fallback while streaming, so a 50k-entry playlist is parsed as it downloads.
 */
final class IptvHttp {

    static final int MAX_BYTES = 64 << 20;
    /** Unpacked size limit; a 64 MB gzip of text could otherwise grow without bound. */
    private static final int MAX_UNPACKED = 256 << 20;
    private static final int MAX_HOPS = 10;
    private static final int CONNECT_MS = 10000;
    private static final int SNIFF_BYTES = 64 << 10;

    /** windows-1252 for bytes that are not valid UTF-8; its five unassigned bytes stay Latin-1. */
    private static final char[] CP1252 = new char[256];

    static {
        byte[] all = new byte[256];
        for (int i = 0; i < 256; i++) {
            all[i] = (byte) i;
        }
        String decoded;
        try {
            decoded = new String(all, Charset.forName("windows-1252"));
        } catch (RuntimeException e) {
            decoded = new String(all, StandardCharsets.ISO_8859_1);
        }
        for (int i = 0; i < 256; i++) {
            char ch = decoded.length() == 256 ? decoded.charAt(i) : (char) i;
            CP1252[i] = ch == '�' ? (char) i : ch;
        }
    }

    private IptvHttp() {
    }

    /** An HTTP status of 400 or more, with a message short enough to show. */
    static final class HttpError extends IOException {
        final int code;

        HttpError(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    /** A response with its body still unread; close it when done. */
    static final class Response implements Closeable {
        final int code;
        /** The URL after redirects; relative playlist entries resolve against it. */
        final String url;
        private final HttpURLConnection connection;
        private InputStream body;

        Response(HttpURLConnection connection, int code, String url) {
            this.connection = connection;
            this.code = code;
            this.url = url;
        }

        /** The body, size-capped and unpacked when it is gzip or zip. */
        InputStream stream() throws IOException {
            if (body == null) {
                InputStream raw = code >= 400 ? connection.getErrorStream() : connection.getInputStream();
                body = unpack(new Capped(raw == null ? new ByteArrayInputStream(new byte[0]) : raw, MAX_BYTES,
                        "Download is larger than 64 MB"));
            }
            return body;
        }

        /** The body as text: BOM stripped, UTF-8 or windows-1252 whatever Content-Type says. */
        Reader reader() throws IOException {
            return decode(stream());
        }

        String text(int maxChars) throws IOException {
            return readAll(reader(), maxChars);
        }

        @Override
        public void close() {
            try {
                if (body != null) {
                    body.close();
                }
            } catch (IOException ignored) {
                // Nothing to do; the connection goes back to the pool or is dropped.
            }
            connection.disconnect();
        }
    }

    /** Follows redirects across http and https; the response may be an error (code >= 400). */
    static Response open(String url, Map<String, String> headers, int readTimeoutMs) throws IOException {
        Map<String, String> send = new LinkedHashMap<>(headers == null ? Collections.emptyMap() : headers);
        URL current = new URL(url);
        for (int hop = 0; ; hop++) {
            String scheme = current.getProtocol().toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) {
                throw new IOException("Unsupported address type " + scheme);
            }
            HttpURLConnection c = (HttpURLConnection) current.openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(CONNECT_MS);
            c.setReadTimeout(readTimeoutMs);
            c.setUseCaches(false);
            boolean ua = false;
            for (Map.Entry<String, String> h : send.entrySet()) {
                c.setRequestProperty(h.getKey(), h.getValue());
                ua |= h.getKey().equalsIgnoreCase("User-Agent");
            }
            if (!ua) {
                c.setRequestProperty("User-Agent", UserAgents.forTemplate(UserAgents.DEFAULT, null));
            }
            int code;
            try {
                code = c.getResponseCode();
            } catch (IOException e) {
                c.disconnect();
                throw e;
            }
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String location = c.getHeaderField("Location");
                c.disconnect();
                if (location == null || location.isEmpty()) {
                    throw new IOException("Server redirected nowhere (HTTP " + code + ")");
                }
                if (hop >= MAX_HOPS) {
                    throw new IOException("Too many redirects");
                }
                URL next = new URL(current, location.trim());
                if (!next.getHost().equalsIgnoreCase(current.getHost())) {
                    // Credentials never follow a redirect to another host, even if it sends us back.
                    removeHeader(send, "Cookie");
                    removeHeader(send, "Authorization");
                }
                current = next;
                continue;
            }
            return new Response(c, code, current.toString());
        }
    }

    /** Like open() but a status of 400 or more throws HttpError. */
    static Response get(String url, Map<String, String> headers, int readTimeoutMs) throws IOException {
        Response r = open(url, headers, readTimeoutMs);
        if (r.code >= 400) {
            r.close();
            throw new HttpError(r.code, statusText(r.code));
        }
        return r;
    }

    /** The whole body of a small answer (a login, a portal call). */
    static String text(String url, Map<String, String> headers, int readTimeoutMs, int maxChars)
            throws IOException {
        try (Response r = get(url, headers, readTimeoutMs)) {
            return r.text(maxChars);
        }
    }

    static String statusText(int code) {
        if (code == 401 || code == 403) {
            return "Server refused access (HTTP " + code + ")";
        }
        if (code == 404) {
            return "Not found on the server (HTTP 404)";
        }
        if (code == 429) {
            return "Server limit reached, try again later (HTTP 429)";
        }
        return code >= 500 ? "Server error (HTTP " + code + ")" : "Server answered HTTP " + code;
    }

    // --- Headers ---------------------------------------------------------------------------------

    /**
     * Sets a header, replacing one with the same name in any case. Known names get their usual
     * spelling (useragent, referrer and cookies too); blank values, names with spaces and the
     * request-shaping headers a player must set itself are dropped.
     */
    static void putHeader(Map<String, String> headers, String name, String value) {
        if (name == null || value == null) {
            return;
        }
        String canonical = canonical(name.trim());
        String v = value.replace('\r', ' ').replace('\n', ' ').trim();
        if (canonical == null || v.isEmpty()) {
            return;
        }
        if (!headers.containsKey(canonical)) {
            removeHeader(headers, canonical);
        }
        headers.put(canonical, v);
    }

    static void putHeaders(Map<String, String> into, Map<String, String> from) {
        if (from != null) {
            for (Map.Entry<String, String> h : from.entrySet()) {
                putHeader(into, h.getKey(), h.getValue());
            }
        }
    }

    static String header(Map<String, String> headers, String name) {
        for (Map.Entry<String, String> h : headers.entrySet()) {
            if (h.getKey().equalsIgnoreCase(name)) {
                return h.getValue();
            }
        }
        return null;
    }

    private static void removeHeader(Map<String, String> headers, String name) {
        for (Iterator<String> it = headers.keySet().iterator(); it.hasNext(); ) {
            if (it.next().equalsIgnoreCase(name)) {
                it.remove();
            }
        }
    }

    private static String canonical(String name) {
        if (name.isEmpty()) {
            return null;
        }
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            if (ch <= ' ' || ch >= 127 || ch == ':' || ch == '"' || ch == '(' || ch == ')' || ch == ','
                    || ch == '/' || ch == ';' || ch == '<' || ch == '>' || ch == '=' || ch == '?' || ch == '@'
                    || ch == '[' || ch == ']' || ch == '\\' || ch == '{' || ch == '}') {
                return null;
            }
        }
        switch (name.toLowerCase(Locale.ROOT)) {
            case "user-agent":
            case "useragent":
                return "User-Agent";
            case "referer":
            case "referrer":
                return "Referer";
            case "origin":
                return "Origin";
            case "cookie":
            case "cookies":
                return "Cookie";
            case "authorization":
                return "Authorization";
            case "host":
            case "connection":
            case "content-length":
            case "transfer-encoding":
            case "range":
                return null;
            default:
                return name;
        }
    }

    // --- Bodies ----------------------------------------------------------------------------------

    /** Unpacks gzip and zip by their first bytes; servers rarely label them. */
    static InputStream unpack(InputStream in) throws IOException {
        BufferedInputStream b = new BufferedInputStream(in, 65536);
        b.mark(8);
        byte[] magic = new byte[6];
        int n = readUpTo(b, magic, magic.length);
        b.reset();
        if (n >= 2 && (magic[0] & 0xFF) == 0x1F && (magic[1] & 0xFF) == 0x8B) {
            return new BufferedInputStream(new Capped(new GZIPInputStream(b, 65536), MAX_UNPACKED,
                    "Unpacked playlist is too large"), 65536);
        }
        if (n >= 4 && magic[0] == 'P' && magic[1] == 'K' && magic[2] == 3 && magic[3] == 4) {
            ZipInputStream zip = new ZipInputStream(b);
            if (zip.getNextEntry() == null) {
                return new ByteArrayInputStream(new byte[0]);
            }
            return new BufferedInputStream(new Capped(zip, MAX_UNPACKED, "Unpacked playlist is too large"), 65536);
        }
        if (n >= 6 && (magic[0] & 0xFF) == 0xFD && magic[1] == '7' && magic[2] == 'z' && magic[3] == 'X'
                && magic[4] == 'Z' && magic[5] == 0) {
            throw new IOException("The file is xz-compressed, which TV Home can't unpack");
        }
        return b;
    }

    /**
     * Text from bytes as VLC reads playlists: a BOM decides, else UTF-8 when the first 64 KB are
     * valid UTF-8, else windows-1252. In UTF-8 mode a stray invalid byte later on still decodes as
     * windows-1252 instead of failing the whole file.
     */
    static Reader decode(InputStream in) throws IOException {
        BufferedInputStream b = in instanceof BufferedInputStream ? (BufferedInputStream) in
                : new BufferedInputStream(in, 65536);
        b.mark(SNIFF_BYTES + 8);
        byte[] head = new byte[SNIFF_BYTES];
        int n = readUpTo(b, head, head.length);
        b.reset();
        if (n >= 3 && (head[0] & 0xFF) == 0xEF && (head[1] & 0xFF) == 0xBB && (head[2] & 0xFF) == 0xBF) {
            skipFully(b, 3);
            return new TextReader(b, false);
        }
        if (n >= 2 && (head[0] & 0xFF) == 0xFF && (head[1] & 0xFF) == 0xFE) {
            skipFully(b, 2);
            return new InputStreamReader(b, StandardCharsets.UTF_16LE);
        }
        if (n >= 2 && (head[0] & 0xFF) == 0xFE && (head[1] & 0xFF) == 0xFF) {
            skipFully(b, 2);
            return new InputStreamReader(b, StandardCharsets.UTF_16BE);
        }
        return new TextReader(b, !looksUtf8(head, n));
    }

    /**
     * Whether the bytes read as UTF-8: more valid multi-byte characters than invalid bytes, so one
     * stray byte in a Tamil playlist doesn't turn the whole file into windows-1252.
     */
    static boolean looksUtf8(byte[] head, int n) {
        int multi = 0;
        int bad = 0;
        for (int i = 0; i < n; ) {
            int b = head[i] & 0xFF;
            int len = b < 0x80 ? 1 : b >= 0xC2 && b <= 0xDF ? 2 : b >= 0xE0 && b <= 0xEF ? 3
                    : b >= 0xF0 && b <= 0xF4 ? 4 : 0;
            if (len == 0) {
                bad++;
                i++;
                continue;
            }
            if (i + len > n) {
                break;
            }
            boolean ok = true;
            for (int k = 1; k < len; k++) {
                ok &= (head[i + k] & 0xC0) == 0x80;
            }
            if (ok) {
                multi += len > 1 ? 1 : 0;
                i += len;
            } else {
                bad++;
                i++;
            }
        }
        return bad <= multi;
    }

    static String readAll(Reader in, int maxChars) throws IOException {
        StringBuilder sb = new StringBuilder();
        char[] buf = new char[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            if (sb.length() + n > maxChars) {
                throw new IOException("Server answer is too large");
            }
            sb.append(buf, 0, n);
        }
        return sb.toString();
    }

    /**
     * Calls each with every object in the first JSON array of the text, one at a time, so a panel's
     * 20k-row answer never sits in memory whole. Rows that don't parse are skipped. Returns how many
     * rows parsed; head, when given, gets the first characters, for plain-text errors.
     */
    static int eachRow(Reader in, Consumer<JSONObject> each, StringBuilder head) throws IOException {
        int depth = 0;
        int arrayDepth = -1;
        int rows = 0;
        boolean inString = false;
        boolean escape = false;
        StringBuilder row = null;
        char[] buf = new char[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            for (int i = 0; i < n; i++) {
                char ch = buf[i];
                if (head != null && head.length() < 256) {
                    head.append(ch);
                }
                if (row != null) {
                    row.append(ch);
                }
                if (inString) {
                    if (escape) {
                        escape = false;
                    } else if (ch == '\\') {
                        escape = true;
                    } else if (ch == '"') {
                        inString = false;
                    }
                    continue;
                }
                switch (ch) {
                    case '"':
                        inString = true;
                        break;
                    case '[':
                        if (arrayDepth < 0) {
                            arrayDepth = depth + 1;
                        }
                        depth++;
                        break;
                    case '{':
                        if (row == null && arrayDepth >= 0 && depth == arrayDepth) {
                            row = new StringBuilder(1024).append('{');
                        }
                        depth++;
                        break;
                    case '}':
                        depth--;
                        if (row != null && depth == arrayDepth) {
                            try {
                                each.accept(new JSONObject(row.toString()));
                                rows++;
                            } catch (JSONException ignored) {
                                // A broken row; the rest of the list is still good.
                            }
                            row = null;
                        }
                        break;
                    case ']':
                        depth--;
                        if (arrayDepth >= 0 && depth < arrayDepth) {
                            return rows;
                        }
                        break;
                    default:
                        break;
                }
            }
        }
        return rows;
    }

    private static int readUpTo(InputStream in, byte[] buf, int len) throws IOException {
        int total = 0;
        while (total < len) {
            int n = in.read(buf, total, len - total);
            if (n < 0) {
                break;
            }
            total += n;
        }
        return total;
    }

    private static void skipFully(InputStream in, int count) throws IOException {
        for (int i = 0; i < count; i++) {
            if (in.read() < 0) {
                return;
            }
        }
    }

    /** Fails once more than limit bytes have been read. */
    private static final class Capped extends FilterInputStream {
        private final long limit;
        private final String message;
        private long count;

        Capped(InputStream in, long limit, String message) {
            super(in);
            this.limit = limit;
            this.message = message;
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0 && ++count > limit) {
                throw new IOException(message);
            }
            return b;
        }

        @Override
        public int read(byte[] buf, int off, int len) throws IOException {
            int n = super.read(buf, off, len);
            if (n > 0 && (count += n) > limit) {
                throw new IOException(message);
            }
            return n;
        }

        @Override
        public boolean markSupported() {
            return false;
        }
    }

    /** UTF-8 that falls back to windows-1252 byte by byte, or windows-1252 throughout. */
    private static final class TextReader extends Reader {
        private final InputStream in;
        private final boolean latin;
        private final CharsetDecoder utf8 = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
        private final ByteBuffer bytes = ByteBuffer.allocate(16384);
        private boolean eof;

        TextReader(InputStream in, boolean latin) {
            this.in = in;
            this.latin = latin;
            bytes.flip();
        }

        @Override
        public int read(char[] cbuf, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            CharBuffer out = CharBuffer.wrap(cbuf, off, len);
            int start = out.position();
            while (out.position() == start) {
                if (latin) {
                    if (!bytes.hasRemaining() && !fill()) {
                        return -1;
                    }
                    while (bytes.hasRemaining() && out.hasRemaining()) {
                        out.put(CP1252[bytes.get() & 0xFF]);
                    }
                    continue;
                }
                CoderResult r = utf8.decode(bytes, out, eof);
                if (r.isError()) {
                    for (int i = r.length(); i > 0 && out.hasRemaining(); i--) {
                        out.put(CP1252[bytes.get() & 0xFF]);
                    }
                } else if (r.isOverflow()) {
                    break;
                } else if (eof) {
                    return out.position() == start ? -1 : out.position() - start;
                } else {
                    fill();
                }
            }
            return out.position() - start;
        }

        private boolean fill() throws IOException {
            bytes.compact();
            int n = in.read(bytes.array(), bytes.position(), bytes.remaining());
            if (n > 0) {
                bytes.position(bytes.position() + n);
            } else if (n < 0) {
                eof = true;
            }
            bytes.flip();
            return n > 0;
        }

        @Override
        public void close() throws IOException {
            in.close();
        }
    }
}
