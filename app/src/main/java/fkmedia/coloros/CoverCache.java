package fkmedia.coloros;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.AtomicFile;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** One binding owns the loopback endpoint. File I/O and bind never run on the receiver thread. */
final class CoverCache {
    private static final int MEMORY = 6, DISK = 24, CLIENTS = 2;
    private static final Object DISK_LOCK = new Object();
    private static final long MAX_DISK_BYTES = DISK * (long) Transport.MAX_ART;
    private final Context context;
    private final Handler callbacks = new Handler(Looper.getMainLooper());
    private final Map<String, byte[]> images = new LinkedHashMap<>(8, .75f, true);
    private final Map<Socket, Long> clients = new HashMap<>();
    // Only the latest pending cover matters. Neither pool keeps idle threads alive.
    private final ThreadPoolExecutor io = new ThreadPoolExecutor(0, 1, 3, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1), r -> daemon(r, "fkmedia-art"),
            new ThreadPoolExecutor.DiscardOldestPolicy());
    private final ThreadPoolExecutor http = new ThreadPoolExecutor(0, CLIENTS, 3, TimeUnit.SECONDS,
            new SynchronousQueue<>(), r -> daemon(r, "fkmedia-http-client"));
    private volatile boolean closed;
    private ServerSocket server;

    CoverCache(Context context) { this.context = context; }

    private static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    static boolean valid(byte[] data) {
        return data != null && data.length >= 4 && data.length <= Transport.MAX_ART
                && data[0] == (byte) 0xff && data[1] == (byte) 0xd8;
    }

    void load(String cover, byte[] jpeg, Consumer<String> ready) {
        if (closed) return;
        try { io.execute(() -> loadNow(cover, jpeg, ready)); } catch (java.util.concurrent.RejectedExecutionException closing) {
            // A binding may close between the volatile check and task submission.
        }
    }

    /** Direct path: encode the bitmap on the io thread, then serve it like any JPEG. */
    void loadBitmap(String cover, android.graphics.Bitmap bm, Consumer<String> ready) {
        if (closed) return;
        try { io.execute(() -> {
            byte[] jpeg = null;
            try {
                if (bm != null) {
                    java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                    if (bm.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, bo) && bo.size() >= 4) {
                        jpeg = bo.toByteArray();
                    }
                }
            } catch (Throwable t) { jpeg = null; }
            loadNow(cover, jpeg, ready);
        }); } catch (java.util.concurrent.RejectedExecutionException closing) { }
    }

    private void loadNow(String cover, byte[] jpeg, Consumer<String> ready) {
            String url = null;
            try {
                String key = md5(cover);
                byte[] bytes;
                synchronized (this) { bytes = images.get(key); }
                if (bytes == null) {
                    bytes = valid(jpeg) ? jpeg : null;
                    synchronized (DISK_LOCK) {
                        if (closed) return;
                        try {
                            File file = coverFileFor(key);
                            if (bytes != null) {
                                write(file, bytes);
                                try { remember(key); }
                                catch (Exception evictError) {
                                    // Keep serving the fresh in-memory image if disk indexing fails.
                                    Logs.d("FKMedia", "art index unavailable");
                                }
                            } else {
                                long n = file.length();
                                if (n >= 4 && n <= Transport.MAX_ART) {
                                    byte[] saved = new byte[(int) n];
                                    try (DataInputStream in = new DataInputStream(new FileInputStream(file))) {
                                        in.readFully(saved);
                                    }
                                    if (valid(saved)) bytes = saved;
                                }
                            }
                        } catch (Exception ignored) { /* disk failure must not suppress fresh art */ }
                    }
                }
                if (bytes != null) url = publish(key, bytes);
            } catch (Exception e) {
                Logs.d("FKMedia", "neg cover unavailable: " + e);
            }
            final String result = url;
            synchronized (this) {
                if (!closed) callbacks.post(() -> { if (!closed) ready.accept(result); });
            }
    }

    private static String md5(String text) throws Exception {
        byte[] hash = MessageDigest.getInstance("MD5").digest(text.getBytes(StandardCharsets.UTF_8));
        StringBuilder s = new StringBuilder(32);
        for (byte b : hash) s.append(Character.forDigit((b >>> 4) & 15, 16))
                .append(Character.forDigit(b & 15, 16));
        return s.toString();
    }

    // Legacy coverFileFor: files/image/md5(md5(original fkmedia:// URL) + ".tmp") + ".tmp".
    private File coverFileFor(String key) throws Exception {
        return new File(new File(context.getFilesDir(), "image"), md5(key + ".tmp") + ".tmp");
    }

    private static void write(File file, byte[] bytes) throws Exception {
        AtomicFile out = new AtomicFile(file);
        FileOutputStream stream = out.startWrite();
        try {
            stream.write(bytes);
            out.finishWrite(stream);
        } catch (Exception e) {
            out.failWrite(stream);
            throw e;
        }
    }

    // Only index our writes; never enumerate or trim the host's shared image directory.
    // Index is read from disk once per process, then kept in memory (guarded by DISK_LOCK).
    private static LinkedHashSet<String> indexKeys;

    private void remember(String key) throws Exception {
        File index = new File(context.getFilesDir(), "fkmedia-art-v1.idx");
        if (indexKeys == null) {
            LinkedHashSet<String> loaded = new LinkedHashSet<>();
            long length = index.length();
            if (length > 0 && length <= DISK * 32 && length % 32 == 0) {
                try (DataInputStream in = new DataInputStream(new FileInputStream(index))) {
                    byte[] buf = new byte[32];
                    for (int i = 0; i < length; i += 32) {
                        in.readFully(buf);
                        String id = new String(buf, StandardCharsets.US_ASCII);
                        if (id.matches("[a-f0-9]{32}")) loaded.add(id);
                    }
                }
            }
            indexKeys = loaded;
        }
        LinkedHashSet<String> keys = indexKeys;
        keys.remove(key);
        keys.add(key);
        while (keys.size() > DISK) {
            String oldest = keys.iterator().next();
            File file = coverFileFor(oldest);
            if (file.exists() && !file.delete()) {
                keys.remove(oldest); // do not loop on an undeletable entry
            } else keys.remove(oldest);
        }
        StringBuilder out = new StringBuilder();
        for (String id : keys) out.append(id);
        write(index, out.toString().getBytes(StandardCharsets.US_ASCII));
    }

    private synchronized String publish(String key, byte[] bytes) throws Exception {
        if (closed) return null;
        if (server == null || server.isClosed()) {
            InetAddress host = InetAddress.getByName("127.0.0.1");
            ServerSocket listener;
            try { listener = new ServerSocket(48765, 4, host); }
            catch (java.io.IOException busy) { listener = new ServerSocket(0, 4, host); }
            final ServerSocket ss = listener;
            try {
                daemon(() -> accept(ss), "fkmedia-cover-http").start();
                server = ss;
            } catch (Throwable t) {
                closeQuietly(ss);
                throw t;
            }
        }
        images.put(key, bytes);
        if (images.size() > MEMORY) images.remove(images.keySet().iterator().next());
        return "http://127.0.0.1:" + server.getLocalPort() + "/" + key + ".jpg";
    }

    private void accept(ServerSocket ss) {
        try {
            while (!closed) {
                // Idle listener sleeps until an actual connection or close(), without polling.
                synchronized (this) { ss.setSoTimeout(clients.isEmpty() ? 0 : 1000); }
                Socket next = null;
                try { next = ss.accept(); } catch (SocketTimeoutException ignored) { }
                final Socket socket = next;
                synchronized (this) {
                    long now = SystemClock.elapsedRealtime();
                    // Also bounds blocking writes and slow clients that trickle request bytes.
                    Iterator<Map.Entry<Socket, Long>> it = clients.entrySet().iterator();
                    while (it.hasNext()) {
                        Map.Entry<Socket, Long> entry = it.next();
                        if (now >= entry.getValue()) { closeQuietly(entry.getKey()); it.remove(); }
                    }
                    if (socket == null) continue;
                    if (closed || clients.size() >= CLIENTS) { closeQuietly(socket); continue; }
                    clients.put(socket, now + 4000);
                    try { http.execute(() -> serve(socket)); }
                    catch (RuntimeException busy) { clients.remove(socket); closeQuietly(socket); }
                }
            }
        } catch (Exception e) {
            if (!closed) Logs.d("FKMedia", "neg cover accept stopped: " + e);
        } finally { closeQuietly(ss); }
    }

    private void serve(Socket socket) {
        try {
            socket.setSoTimeout(1500);
            InputStream in = new BufferedInputStream(socket.getInputStream());
            StringBuilder line = new StringBuilder();
            for (;;) {
                int ch = in.read();
                if (ch == -1 || line.length() >= 128) return;
                if (ch == '\n') break;
                line.append((char) ch);
            }
            if (!line.toString().matches("GET /[a-f0-9]{32}\\.jpg HTTP/1\\.[01]\\r?")) return;
            // Drain only bounded headers; no path supplied over HTTP ever reaches the filesystem.
            boolean empty = true;
            for (int i = 0; ; i++) {
                if (i >= 8192) return;
                int ch = in.read();
                if (ch < 0) return;
                if (ch == '\n' && empty) break;
                if (ch != '\r') empty = ch == '\n';
            }
            byte[] body;
            synchronized (this) { body = images.get(line.substring(5, 37)); }
            String head = body == null ? "404 Not Found\r\nContent-Length: 0"
                    : "200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: " + body.length;
            OutputStream out = socket.getOutputStream();
            out.write(("HTTP/1.1 " + head + "\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            if (body != null) out.write(body);
            out.flush();
        } catch (Exception ignored) {
        } finally {
            closeQuietly(socket);
            synchronized (this) { clients.remove(socket); }
        }
    }

    private static void closeQuietly(java.io.Closeable resource) {
        try { if (resource != null) resource.close(); } catch (Exception ignored) { }
    }

    synchronized void close() {
        closed = true;
        closeQuietly(server);
        server = null;
        for (Socket socket : clients.keySet()) closeQuietly(socket);
        clients.clear();
        images.clear();
        callbacks.removeCallbacksAndMessages(null);
        io.shutdownNow();
        http.shutdownNow();
    }
}
