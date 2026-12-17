package bot.paradox.downloader;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Lets the person's other devices read this phone's files. Read only: there is deliberately no way
 * to change, upload or delete anything. Plain Java, so it is tested against the desktop program.
 */
final class LinkServer {
    /** What the server needs to know about the phone. */
    interface Host {
        String id();

        String name();

        /** The places that may be read; nothing outside them is served. */
        List<Place> places();

        JSONArray peers() throws JSONException;

        /** Another device used the right key from this address. */
        void seen(String ip);

        /** Called with +1 and -1 around every transfer, to keep the phone awake meanwhile. */
        void busy(int change);
    }

    static final class Place {
        final String name;
        final File dir;

        Place(String name, File dir) {
            this.name = name;
            this.dir = dir;
        }
    }

    private static final int BUF = 128 * 1024;
    private final Host host;
    private final ServerSocket socket;
    private final ExecutorService pool =
            new ThreadPoolExecutor(0, 64, 30, TimeUnit.SECONDS, new SynchronousQueue<>());
    private final Set<Socket> open = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    LinkServer(Host host, String ip) throws IOException {
        this.host = host;
        socket = new ServerSocket();
        try {
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(InetAddress.getByName(ip), Link.PORT), 64);
        } catch (IOException e) {
            socket.close();
            throw e;
        }
        Thread t = new Thread(this::accept, "link-server");
        t.setDaemon(true);
        t.start();
    }

    boolean running() {
        return !closed;
    }

    void close() {
        closed = true;
        quietly(socket);
        for (Socket s : open) quietly(s);
        pool.shutdownNow();
    }

    private static void quietly(java.io.Closeable c) {
        try {
            c.close();
        } catch (IOException ignored) {
            // Already gone.
        }
    }

    private void accept() {
        while (!closed) {
            Socket s;
            try {
                s = socket.accept();
            } catch (IOException e) {
                close(); // the address went away; the service starts a new server
                return;
            }
            open.add(s);
            try {
                pool.execute(() -> talk(s));
            } catch (java.util.concurrent.RejectedExecutionException e) {
                open.remove(s);
                quietly(s);
            }
        }
    }

    private static final class Request {
        String method, uri, path;
        final Map<String, String> headers = new HashMap<>();
        final Map<String, String> query = new HashMap<>();
    }

    private void talk(Socket s) {
        try {
            s.setSoTimeout(30000);
            s.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(s.getInputStream(), 8192);
            OutputStream out = new BufferedOutputStream(s.getOutputStream(), BUF);
            while (!closed) {
                Request r = read(in);
                if (r == null) return;
                boolean keep = answer(s, r, out);
                out.flush();
                if (!keep || "close".equalsIgnoreCase(r.headers.get("connection"))) return;
            }
        } catch (Exception ignored) {
            // The other side left, or sent nonsense: drop the connection.
        } finally {
            open.remove(s);
            quietly(s);
        }
    }

    private static Request read(InputStream in) throws IOException {
        int[] budget = {32 * 1024};
        String line = line(in, budget);
        if (line == null) return null;
        String[] p = line.split(" ");
        if (p.length != 3 || !p[1].startsWith("/")) throw new IOException("Bad request");
        Request r = new Request();
        r.method = p[0];
        r.uri = p[1];
        int q = p[1].indexOf('?');
        r.path = q < 0 ? p[1] : p[1].substring(0, q);
        if (q >= 0) {
            for (String kv : p[1].substring(q + 1).split("&")) {
                int eq = kv.indexOf('=');
                if (eq > 0) r.query.put(kv.substring(0, eq), Http.percentDecode(kv.substring(eq + 1), "UTF-8"));
            }
        }
        while ((line = line(in, budget)) != null && !line.isEmpty()) {
            int c = line.indexOf(':');
            if (c > 0) r.headers.put(line.substring(0, c).trim().toLowerCase(Locale.ROOT), line.substring(c + 1).trim());
        }
        if (line == null) throw new IOException("Cut off");
        return r;
    }

    private static String line(InputStream in, int[] budget) throws IOException {
        StringBuilder s = new StringBuilder();
        int b;
        while ((b = in.read()) != -1) {
            if (--budget[0] < 0) throw new IOException("Too long");
            if (b == '\n') {
                int n = s.length();
                return n > 0 && s.charAt(n - 1) == '\r' ? s.substring(0, n - 1) : s.toString();
            }
            s.append((char) b);
        }
        return null;
    }

    // ---- answers ---------------------------------------------------------------------------

    /** Returns false when the connection must be closed afterwards. */
    private boolean answer(Socket s, Request r, OutputStream out) throws Exception {
        boolean head = "HEAD".equals(r.method);
        if (!head && !"GET".equals(r.method)) {
            fail(out, false, 405, "Read only");
            return false; // it may have a body
        }
        String local = Link.host(s.getLocalAddress().getHostAddress());
        String key = Link.key;
        if (key == null) return false;
        if ("/v1/ping".equals(r.path)) {
            String c = r.query.get("c");
            if (c == null || !c.matches("[0-9a-fA-F]{16,64}")) {
                fail(out, head, 400, "Bad request");
                return true;
            }
            long now = System.currentTimeMillis() / 1000;
            json(out, head, 200, new JSONObject().put("app", "downloader-ultra").put("v", 1).put("id", host.id())
                    .put("name", host.name()).put("os", "android").put("now", now)
                    .put("proof", Link.proof(key, local, c, host.id(), now)));
            return true;
        }
        if (!allowed(r, key, local)) {
            fail(out, head, 401, "Wrong device key");
            return true;
        }
        host.seen(s.getInetAddress().getHostAddress());
        switch (r.path) {
            case "/v1/peers":
                json(out, head, 200, new JSONObject().put("peers", host.peers()).put("candidates", new JSONArray()));
                return true;
            case "/v1/roots": {
                JSONArray a = new JSONArray();
                for (Place p : host.places()) {
                    a.put(new JSONObject().put("name", p.name).put("path", p.dir.getPath()).put("kind", "folder"));
                }
                json(out, head, 200, new JSONObject().put("places", a));
                return true;
            }
            case "/v1/list":
            case "/v1/file":
            case "/v1/zip":
                break;
            default:
                fail(out, head, 404, "Not found");
                return true;
        }
        File f = inside(r.query.get("path"));
        if (f == null) {
            fail(out, head, 403, "That folder isn't shared");
            return true;
        }
        if (!f.exists()) {
            fail(out, head, 404, "That file or folder is no longer there");
            return true;
        }
        host.busy(1);
        try {
            if ("/v1/list".equals(r.path)) return list(out, head, f);
            return "/v1/file".equals(r.path) ? file(out, head, r, f) : zip(out, head, f);
        } finally {
            host.busy(-1);
        }
    }

    private static boolean allowed(Request r, String key, String local) {
        String ts = r.headers.get("x-ultra-time");
        long t = Http.number(ts);
        if (t < 0 || Math.abs(System.currentTimeMillis() / 1000 - t) > Link.MAX_SKEW_S) return false;
        return Link.same(Link.signature(key, r.method, local, r.uri, ts), r.headers.get("x-ultra-sign"));
    }

    /** The real file for a path, or null when it is (or links to) somewhere outside the shared places. */
    private File inside(String path) throws IOException {
        if (path == null || !path.startsWith("/") || path.indexOf('\0') >= 0) return null;
        File f = new File(path).getCanonicalFile();
        for (Place p : host.places()) {
            String root = p.dir.getCanonicalPath();
            if (f.getPath().equals(root) || f.getPath().startsWith(root.endsWith("/") ? root : root + "/")) return f;
        }
        return null;
    }

    private static boolean list(OutputStream out, boolean head, File dir) throws Exception {
        File[] items = dir.listFiles();
        if (items == null) {
            fail(out, head, 403, "The phone doesn't allow reading that");
            return true;
        }
        JSONArray a = new JSONArray();
        for (File f : items) {
            boolean d = f.isDirectory();
            if (!d && !f.isFile()) continue;
            JSONObject o = new JSONObject().put("n", f.getName()).put("p", f.getPath()).put("s", d ? 0 : f.length())
                    .put("m", f.lastModified());
            if (d) o.put("d", true);
            a.put(o);
        }
        json(out, head, 200, new JSONObject().put("path", dir.getPath()).put("entries", a));
        return true;
    }

    private static boolean file(OutputStream out, boolean head, Request r, File f) throws Exception {
        if (!f.isFile()) {
            fail(out, head, 400, "That isn't a file");
            return true;
        }
        // The link carries the version that was listed, so pieces of two versions are never mixed.
        String m = r.query.get("m");
        if (m != null && !m.equals(String.valueOf(f.lastModified()))) {
            fail(out, head, 409, "The file has changed since it was listed. Open the folder again");
            return true;
        }
        RandomAccessFile raf;
        try {
            raf = new RandomAccessFile(f, "r");
        } catch (IOException e) {
            fail(out, head, 403, "The phone doesn't allow reading that");
            return true;
        }
        try {
            long size = raf.length(), from = 0, to = size - 1;
            boolean part = false;
            String range = r.headers.get("range");
            if (range != null && size > 0) {
                java.util.regex.Matcher x = java.util.regex.Pattern.compile("bytes=(\\d{0,18})-(\\d{0,18})").matcher(range);
                if (x.matches() && !(x.group(1).isEmpty() && x.group(2).isEmpty())) { // several ranges: send it all
                    if (x.group(1).isEmpty()) from = Math.max(0, size - Long.parseLong(x.group(2)));
                    else {
                        from = Long.parseLong(x.group(1));
                        if (!x.group(2).isEmpty()) to = Math.min(to, Long.parseLong(x.group(2)));
                    }
                    if (from > to) {
                        header(out, 416, "Content-Range: bytes */" + size, "Content-Length: 0");
                        return true;
                    }
                    part = true;
                }
            }
            header(out, part ? 206 : 200, "Content-Type: application/octet-stream", "Accept-Ranges: bytes",
                    "Content-Length: " + (to - from + 1), attachment(f.getName()),
                    part ? "Content-Range: bytes " + from + "-" + to + "/" + size : null);
            if (head) return true;
            raf.seek(from);
            byte[] buf = new byte[BUF];
            long left = to - from + 1;
            while (left > 0) {
                int n = raf.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) return false; // it shrank: cut the connection so the gap is noticed
                out.write(buf, 0, n);
                left -= n;
            }
            return true;
        } finally {
            raf.close();
        }
    }

    /** Streams a folder as a zip, uncompressed: photos and videos are compressed already. */
    private static boolean zip(OutputStream out, boolean head, File dir) throws Exception {
        if (dir.listFiles() == null) {
            fail(out, head, 400, "That folder can't be read");
            return true;
        }
        String base = "0".equals(dir.getName()) ? "Phone storage" : dir.getName();
        header(out, 200, "Content-Type: application/zip", "Transfer-Encoding: chunked", attachment(base + ".zip"));
        if (head) return true;
        Chunked body = new Chunked(out);
        ZipOutputStream z = new ZipOutputStream(body, StandardCharsets.UTF_8);
        z.setLevel(Deflater.NO_COMPRESSION);
        add(z, dir, base, new byte[BUF]);
        z.finish();
        body.end(); // an error above skips this, so a broken zip is never taken for a whole one
        return true;
    }

    private static void add(ZipOutputStream z, File dir, String name, byte[] buf) throws IOException {
        File[] items = dir.listFiles();
        if (items == null) return; // unreadable: leave it out
        for (File f : items) {
            String n = name + "/" + f.getName();
            if (!f.getCanonicalPath().equals(new File(dir.getCanonicalFile(), f.getName()).getPath())) continue; // a link
            ZipEntry e = new ZipEntry(f.isDirectory() ? n + "/" : n);
            e.setTime(f.lastModified());
            if (f.isDirectory()) {
                z.putNextEntry(e);
                z.closeEntry();
                add(z, f, n, buf);
            } else if (f.isFile()) {
                InputStream in;
                try {
                    in = new FileInputStream(f);
                } catch (IOException x) {
                    continue;
                }
                try {
                    z.putNextEntry(e);
                    int k;
                    while ((k = in.read(buf)) != -1) z.write(buf, 0, k);
                    z.closeEntry();
                } finally {
                    in.close();
                }
            }
        }
    }

    // ---- writing ---------------------------------------------------------------------------

    private static void header(OutputStream out, int code, String... lines) throws IOException {
        StringBuilder s = new StringBuilder("HTTP/1.1 ").append(code).append(code < 300 ? " OK" : " Error").append("\r\n");
        for (String l : lines) if (l != null) s.append(l).append("\r\n");
        s.append("Cache-Control: no-store\r\n\r\n");
        out.write(s.toString().getBytes(StandardCharsets.ISO_8859_1));
    }

    private static String attachment(String name) {
        StringBuilder ascii = new StringBuilder();
        for (char c : name.toCharArray()) ascii.append(c < 32 || c > 126 || c == '"' || c == '\\' ? '_' : c);
        return "Content-Disposition: attachment; filename=\"" + ascii + "\"; filename*=UTF-8''" + Link.encode(name);
    }

    private static void json(OutputStream out, boolean head, int code, JSONObject o) throws IOException {
        byte[] b = o.toString().getBytes(StandardCharsets.UTF_8);
        header(out, code, "Content-Type: application/json; charset=utf-8", "Content-Length: " + b.length);
        if (!head) out.write(b);
    }

    private static void fail(OutputStream out, boolean head, int code, String msg) throws Exception {
        json(out, head, code, new JSONObject().put("error", msg));
    }

    private static final class Chunked extends OutputStream {
        private final OutputStream out;
        private final byte[] buf = new byte[BUF];
        private int n;

        Chunked(OutputStream out) {
            this.out = out;
        }

        @Override
        public void write(int b) throws IOException {
            if (n == buf.length) send();
            buf[n++] = (byte) b;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            while (len > 0) {
                if (n == buf.length) send();
                int k = Math.min(len, buf.length - n);
                System.arraycopy(b, off, buf, n, k);
                n += k;
                off += k;
                len -= k;
            }
        }

        private void send() throws IOException {
            if (n == 0) return;
            out.write((Integer.toHexString(n) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            out.write(buf, 0, n);
            out.write('\r');
            out.write('\n');
            n = 0;
        }

        void end() throws IOException {
            send();
            out.write("0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        }
    }
}
