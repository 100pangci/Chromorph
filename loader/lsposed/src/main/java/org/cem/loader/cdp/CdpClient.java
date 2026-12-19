// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.cdp;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.util.Log;

import org.cem.loader.ipc.Json;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A process-internal CDP client for the official Chrome browser process.
 *
 * <p>Official Chrome starts a DevTools server on the Android abstract socket
 * {@code chrome_devtools_remote} when the user has allowed remote debugging.
 * The module runs inside that very process (same uid, same SELinux domain), so
 * it connects to the socket directly: first a plain HTTP {@code /json/version}
 * to confirm the browser identity and protocol, then an RFC 6455 WebSocket on
 * {@code /devtools/browser} for CDP itself.
 *
 * <p>This is a transport, not an extension seam. It performs the handshake and
 * framing the platform already defines; policy decisions stay elsewhere (the
 * DNR engine decides, the Fetch executor applies).
 *
 * <p>Threading: one reader thread per connection. Calls block up to a bounded
 * timeout and are safe from any non-UI thread; host UI-thread code must not
 * call {@link #call} because it waits for the reader.
 */
public final class CdpClient implements Closeable {

    private static final String TAG = "CEM";
    private static final String SOCKET_NAME = "chrome_devtools_remote";
    private static final String WS_PATH = "/devtools/browser";
    private static final int READ_TIMEOUT_MS = 15000;

    /** Receives CDP events (messages without an id). */
    public interface EventListener {
        void onEvent(String method, Map<String, Object> params, String sessionId);
    }

    private static final class Pending {
        final CountDownLatch latch = new CountDownLatch(1);
        Map<String, Object> result;
        String error;
    }

    private final LocalSocket socket;
    private final InputStream in;
    private final OutputStream out;
    private final Object writeLock = new Object();
    private final AtomicInteger nextId = new AtomicInteger(1);
    private final Map<Integer, Pending> pending = new HashMap<>();
    private final List<EventListener> listeners = new ArrayList<>();
    private final Thread reader;
    private final SecureRandom random = new SecureRandom();
    private volatile boolean closed;

    private CdpClient(LocalSocket socket, InputStream in, OutputStream out,
                      String httpVersionBody) throws IOException {
        this.socket = socket;
        this.in = in;
        this.out = out;
        this.versionBody = httpVersionBody;
        this.reader = new Thread(new Runnable() {
            @Override
            public void run() {
                readLoop();
            }
        }, "cem-cdp-reader");
        this.reader.setDaemon(true);
        this.reader.start();
    }

    private final String versionBody;

    /** The raw {@code /json/version} JSON, kept as connection evidence. */
    public String versionJson() {
        return versionBody;
    }

    /** Connects to the host's own DevTools server and upgrades to WebSocket. */
    public static CdpClient connect() throws IOException {
        String version = readVersion();
        if (version == null || !version.contains("Browser")) {
            throw new IOException("DevTools /json/version did not answer");
        }
        LocalSocket socket = new LocalSocket();
        socket.connect(new LocalSocketAddress(SOCKET_NAME,
                LocalSocketAddress.Namespace.ABSTRACT));
        // No read timeout on the long-lived WebSocket: an idle CDP connection
        // is normal, and per-call deadlines are enforced by the latch.
        socket.setSoTimeout(0);
        InputStream in = socket.getInputStream();
        OutputStream out = socket.getOutputStream();
        try {
            // Connect to the browser endpoint the server itself advertised:
            // newer Chrome returns /devtools/browser/<uuid>, older ones the
            // /devtools/browser alias. Both are valid; the advertised path is
            // the one that cannot be guessed wrong.
            String path = websocketPath(version);
            String key = websocketKey();
            String request = "GET " + path + " HTTP/1.1\r\n"
                    + "Host: localhost\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + key + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\n\r\n";
            out.write(request.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            String headers = readHeaders(in);
            if (headers == null || !headers.startsWith("HTTP/1.1 101")) {
                throw new IOException("WebSocket upgrade refused: "
                        + (headers == null ? "no response" : firstLine(headers)));
            }
            String expected = websocketAccept(key);
            if (!headers.toLowerCase(Locale.ROOT)
                    .contains("sec-websocket-accept: " + expected.toLowerCase(Locale.ROOT))) {
                throw new IOException("WebSocket accept key mismatch");
            }
            Log.i(TAG, "CEM CDP WebSocket established on @" + SOCKET_NAME
                    + " " + path);
            return new CdpClient(socket, in, out, version);
        } catch (IOException e) {
            closeQuietly(socket);
            throw e;
        }
    }

    /** Sends one command and waits for its response. */
    public Map<String, Object> call(String method, Map<String, Object> params)
            throws IOException {
        return callOnSession(null, method, params, READ_TIMEOUT_MS);
    }

    /** Sends one command in a flattened target session. */
    public Map<String, Object> callOnSession(String sessionId, String method,
                                             Map<String, Object> params)
            throws IOException {
        return callOnSession(sessionId, method, params, READ_TIMEOUT_MS);
    }

    public Map<String, Object> callOnSession(String sessionId, String method,
                                             Map<String, Object> params,
                                             int timeoutMs) throws IOException {
        if (timeoutMs <= 0 || timeoutMs > READ_TIMEOUT_MS) throw new IOException("CDP deadline");
        if (closed) {
            throw new IOException("CDP connection is closed");
        }
        int id = nextId.getAndIncrement();
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("id", id);
        message.put("method", method);
        if (params != null) {
            message.put("params", params);
        }
        if (sessionId != null) {
            message.put("sessionId", sessionId);
        }
        Pending entry = new Pending();
        synchronized (pending) {
            pending.put(id, entry);
        }
        try {
            writeText(Json.write(message));
            if (!entry.latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                throw new IOException("CDP timeout: " + method);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted waiting for " + method);
        } finally {
            synchronized (pending) {
                pending.remove(id);
            }
        }
        if (entry.error != null) {
            throw new IOException("CDP " + method + ": " + entry.error);
        }
        return entry.result == null ? new LinkedHashMap<String, Object>() : entry.result;
    }

    /** Release a pause unchanged without waiting for a reply on the reader.
     * No pending entry is needed. This is the only operation used when the
     * policy queue is full, or a request is outside its verified scope. */
    public void resumeRequest(String sessionId, String requestId) throws IOException {
        if (closed || sessionId == null || requestId == null) throw new IOException();
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("id", nextId.getAndIncrement());
        message.put("sessionId", sessionId);
        message.put("method", "Fetch.continueRequest");
        message.put("params", java.util.Collections.singletonMap("requestId", requestId));
        writeText(Json.write(message));
    }

    public void addListener(EventListener listener) {
        synchronized (listeners) {
            listeners.add(listener);
        }
    }

    public void removeListener(EventListener listener) {
        synchronized (listeners) {
            listeners.remove(listener);
        }
    }

    // ------------------------------------------------------------------
    // Framing
    // ------------------------------------------------------------------

    private void writeText(String text) throws IOException {
        sendFrame(0x1, text.getBytes(StandardCharsets.UTF_8));
    }

    private void sendFrame(int opcode, byte[] payload) throws IOException {
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write(0x80 | opcode);
        int length = payload.length;
        if (length <= 125) {
            frame.write(0x80 | length);
        } else if (length <= 0xFFFF) {
            frame.write(0x80 | 126);
            frame.write((length >> 8) & 0xFF);
            frame.write(length & 0xFF);
        } else {
            frame.write(0x80 | 127);
            for (int shift = 56; shift >= 0; shift -= 8) {
                frame.write((int) (((long) length >> shift) & 0xFF));
            }
        }
        byte[] mask = new byte[4];
        random.nextBytes(mask);
        frame.write(mask, 0, mask.length);
        for (int i = 0; i < payload.length; i++) {
            frame.write(payload[i] ^ mask[i & 3]);
        }
        synchronized (writeLock) {
            out.write(frame.toByteArray());
            out.flush();
        }
    }

    private void readLoop() {
        try {
            while (!closed) {
                int b0 = in.read();
                if (b0 < 0) {
                    break;
                }
                int b1 = in.read();
                if (b1 < 0) {
                    break;
                }
                boolean fin = (b0 & 0x80) != 0;
                int opcode = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long length = b1 & 0x7F;
                if (length == 126) {
                    length = ((long) readByte() << 8) | readByte();
                } else if (length == 127) {
                    length = 0;
                    for (int i = 0; i < 8; i++) {
                        length = (length << 8) | readByte();
                    }
                }
                byte[] mask = null;
                if (masked) {
                    mask = readBytes(4);
                }
                byte[] payload = readBytes((int) length);
                if (mask != null) {
                    for (int i = 0; i < payload.length; i++) {
                        payload[i] ^= mask[i & 3];
                    }
                }
                if (opcode == 0x9) {
                    sendFrame(0xA, payload);
                    continue;
                }
                if (opcode == 0xA) {
                    continue;
                }
                if (opcode == 0x8) {
                    break;
                }
                if (opcode == 0x1 || opcode == 0x2) {
                    StringBuilder text = new StringBuilder(
                            new String(payload, StandardCharsets.UTF_8));
                    // Continuation frames are uncommon for CDP but legal.
                    while (!fin) {
                        int c0 = in.read();
                        int c1 = in.read();
                        if (c0 < 0 || c1 < 0) {
                            break;
                        }
                        int cOpcode = c0 & 0x0F;
                        long cLength = c1 & 0x7F;
                        boolean cMasked = (c1 & 0x80) != 0;
                        if (cLength == 126) {
                            cLength = ((long) readByte() << 8) | readByte();
                        } else if (cLength == 127) {
                            cLength = 0;
                            for (int i = 0; i < 8; i++) {
                                cLength = (cLength << 8) | readByte();
                            }
                        }
                        byte[] cMask = cMasked ? readBytes(4) : null;
                        byte[] part = readBytes((int) cLength);
                        if (cMask != null) {
                            for (int i = 0; i < part.length; i++) {
                                part[i] ^= cMask[i & 3];
                            }
                        }
                        if (cOpcode == 0x0) {
                            text.append(new String(part, StandardCharsets.UTF_8));
                        }
                        fin = (c0 & 0x80) != 0;
                    }
                    try {
                        dispatch(text.toString());
                    } catch (Throwable t) {
                        Log.w(TAG, "CEM CDP message failed to parse", t);
                    }
                }
            }
        } catch (IOException e) {
            if (!closed) {
                Log.w(TAG, "CEM CDP reader stopped: " + e);
            }
        } finally {
            closed = true;
            synchronized (pending) {
                for (Pending entry : pending.values()) {
                    entry.error = "connection closed";
                    entry.latch.countDown();
                }
                pending.clear();
            }
        }
    }

    private void dispatch(String text) {
        Object parsed = Json.parse(text);
        if (!(parsed instanceof Map)) {
            return;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> message = (Map<String, Object>) parsed;
        Object rawId = message.get("id");
        if (rawId instanceof Number) {
            Pending entry;
            synchronized (pending) {
                entry = pending.get(((Number) rawId).intValue());
            }
            if (entry != null) {
                if (message.get("error") instanceof Map) {
                    entry.error = Json.write(message.get("error"));
                } else if (message.get("result") instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> result =
                            (Map<String, Object>) message.get("result");
                    entry.result = result;
                }
                entry.latch.countDown();
            }
            return;
        }
        Object method = message.get("method");
        Object params = message.get("params");
        Object sessionId = message.get("sessionId");
        if (method instanceof String) {
            @SuppressWarnings("unchecked")
            Map<String, Object> map = params instanceof Map
                    ? (Map<String, Object>) params
                    : new LinkedHashMap<String, Object>();
            List<EventListener> copy;
            synchronized (listeners) {
                copy = new ArrayList<>(listeners);
            }
            for (EventListener listener : copy) {
                try {
                    listener.onEvent((String) method, map,
                            sessionId instanceof String ? (String) sessionId : null);
                } catch (Throwable t) {
                    Log.w(TAG, "CEM CDP event listener failed", t);
                }
            }
        }
    }

    private int readByte() throws IOException {
        int value = in.read();
        if (value < 0) {
            throw new IOException("CDP stream ended");
        }
        return value;
    }

    private byte[] readBytes(int count) throws IOException {
        byte[] out = new byte[Math.max(0, count)];
        int offset = 0;
        while (offset < out.length) {
            int read = in.read(out, offset, out.length - offset);
            if (read < 0) {
                throw new IOException("CDP stream ended");
            }
            offset += read;
        }
        return out;
    }

    @Override
    public void close() {
        closed = true;
        closeQuietly(socket);
    }

    private static void closeQuietly(Closeable closeable) {
        try {
            closeable.close();
        } catch (IOException ignored) {
            // closing a diagnostic channel must never throw
        }
    }

    // ------------------------------------------------------------------
    // HTTP and WebSocket handshake
    // ------------------------------------------------------------------

    private static String readVersion() throws IOException {
        LocalSocket socket = new LocalSocket();
        try {
            socket.connect(new LocalSocketAddress(SOCKET_NAME,
                    LocalSocketAddress.Namespace.ABSTRACT));
            socket.setSoTimeout(READ_TIMEOUT_MS);
            OutputStream out = socket.getOutputStream();
            String request = "GET /json/version HTTP/1.1\r\n"
                    + "Host: localhost\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(request.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            InputStream in = socket.getInputStream();
            String headers = readHeaders(in);
            if (headers == null || !headers.startsWith("HTTP/1.1 200")) {
                return null;
            }
            int length = headerInt(headers, "content-length");
            if (length <= 0) {
                return null;
            }
            return new String(readFully(in, length), StandardCharsets.UTF_8);
        } finally {
            closeQuietly(socket);
        }
    }

    private static String readHeaders(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int matched = 0;
        while (buffer.size() < 64 * 1024) {
            int value = in.read();
            if (value < 0) {
                return null;
            }
            buffer.write(value);
            switch (matched) {
                case 0: matched = value == '\r' ? 1 : 0; break;
                case 1: matched = value == '\n' ? 2 : 0; break;
                case 2: matched = value == '\r' ? 3 : 0; break;
                case 3:
                    if (value == '\n') {
                        return buffer.toString("US-ASCII");
                    }
                    matched = 0;
                    break;
                default: matched = 0;
            }
        }
        return null;
    }

    private static byte[] readFully(InputStream in, int length) throws IOException {
        byte[] out = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = in.read(out, offset, length - offset);
            if (read < 0) {
                throw new IOException("HTTP body ended early");
            }
            offset += read;
        }
        return out;
    }

    private static int headerInt(String headers, String name) {
        String lower = headers.toLowerCase(Locale.ROOT);
        int index = lower.indexOf(name.toLowerCase(Locale.ROOT) + ":");
        if (index < 0) {
            return -1;
        }
        int start = index + name.length() + 1;
        int end = headers.indexOf('\r', start);
        if (end < 0) {
            return -1;
        }
        try {
            return Integer.parseInt(headers.substring(start, end).trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String firstLine(String headers) {
        int end = headers.indexOf('\r');
        return end < 0 ? headers : headers.substring(0, end);
    }

    /** Path of the browser WebSocket the server advertised in /json/version. */
    private static String websocketPath(String versionJson) {
        try {
            Map<String, Object> version = Json.parseObject(versionJson);
            Object url = version.get("webSocketDebuggerUrl");
            if (url instanceof String) {
                String value = (String) url;
                int scheme = value.indexOf("://");
                int start = scheme >= 0
                        ? value.indexOf('/', scheme + 3)
                        : (value.startsWith("/") ? 0 : -1);
                if (start >= 0) {
                    return value.substring(start);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "CEM CDP could not read webSocketDebuggerUrl", t);
        }
        return WS_PATH;
    }

    private static String websocketKey() {
        byte[] nonce = new byte[16];
        new SecureRandom().nextBytes(nonce);
        return Base64.getEncoder().encodeToString(nonce);
    }

    private static String websocketAccept(String key) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            byte[] digest = sha1.digest((key
                    + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
                    .getBytes(StandardCharsets.US_ASCII));
            return Base64.getEncoder().encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-1 unavailable", e);
        }
    }
}
