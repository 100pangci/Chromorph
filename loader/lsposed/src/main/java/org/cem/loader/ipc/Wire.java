// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ipc;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Fixed 20-byte frame header and the frame type vocabulary.
 *
 * <p>Layout (big-endian):
 *
 * <pre>
 *   0..3   magic "CEMI" (0x43454D49)
 *   4      protocol version
 *   5      frame type
 *   6      flags (reserved, must be 0)
 *   7      reserved (must be 0)
 *   8..15  request/response correlation id (0 when unused)
 *   16..19 payload length in bytes
 * </pre>
 *
 * <p>The payload is UTF-8 JSON. The size is bounded here, before any listener
 * sees it, so a peer cannot allocate its way into the host process. Unknown
 * frame types and a non-zero reserved byte are protocol errors, not silently
 * ignored extensions.
 */
public final class Wire {

    public static final int MAGIC = 0x43454D49;
    public static final int PROTOCOL_VERSION = 1;
    public static final int HEADER_SIZE = 20;
    // Binder's per-process transaction buffer is 1 MiB on modern Android; the
    // header, parcel overhead and a concurrent transaction share it. 256 KiB
    // keeps one frame comfortably inside the budget. Larger transfers must use
    // a future chunked API rather than raising this number.
    public static final int MAX_PAYLOAD = 256 * 1024;
    // These bounds apply to staged file transfers, never a single message.
    public static final int CRX_CHUNK = 96 * 1024;
    public static final int CRX_LEGACY_LIMIT = 32 * 1024 * 1024;
    public static final int CRX_MENU_LIMIT = 64 * 1024 * 1024;

    public static boolean fitsCrxStaging(long bytes, long available, boolean menu) {
        if (bytes <= 0 || bytes > (menu ? CRX_MENU_LIMIT : CRX_LEGACY_LIMIT)) return false;
        // Keep space for both private staging files and a full extra copy.
        return bytes <= CRX_LEGACY_LIMIT || available >= 3L * CRX_MENU_LIMIT;
    }

    private Wire() {}

    public static final class Type {
        public static final int HELLO = 1;
        public static final int HELLO_ACK = 2;
        public static final int CAPABILITIES = 3;
        public static final int REQUEST = 4;
        public static final int RESPONSE = 5;
        public static final int EVENT = 6;
        public static final int SUBSCRIBE = 7;
        public static final int UNSUBSCRIBE = 8;
        public static final int CANCEL = 9;
        public static final int PING = 10;
        public static final int PONG = 11;
        public static final int ERROR = 12;
        public static final int CLOSE = 13;
        public static final int RESUME = 14;

        private Type() {}

        public static boolean known(int type) {
            return type >= HELLO && type <= RESUME;
        }

        public static String name(int type) {
            switch (type) {
                case HELLO: return "HELLO";
                case HELLO_ACK: return "HELLO_ACK";
                case CAPABILITIES: return "CAPABILITIES";
                case REQUEST: return "REQUEST";
                case RESPONSE: return "RESPONSE";
                case EVENT: return "EVENT";
                case SUBSCRIBE: return "SUBSCRIBE";
                case UNSUBSCRIBE: return "UNSUBSCRIBE";
                case CANCEL: return "CANCEL";
                case PING: return "PING";
                case PONG: return "PONG";
                case ERROR: return "ERROR";
                case CLOSE: return "CLOSE";
                case RESUME: return "RESUME";
                default: return "UNKNOWN(" + type + ")";
            }
        }
    }

    public static final class Frame {
        public final int protocolVersion;
        public final int type;
        public final long requestId;
        public final byte[] payload;

        Frame(int protocolVersion, int type, long requestId, byte[] payload) {
            this.protocolVersion = protocolVersion;
            this.type = type;
            this.requestId = requestId;
            this.payload = payload;
        }

        public String payloadText() {
            return new String(payload, java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    public static byte[] encode(int type, long requestId, byte[] payload) {
        if (!Type.known(type)) {
            throw new IllegalArgumentException("unknown frame type " + type);
        }
        if (payload == null) {
            payload = new byte[0];
        }
        if (payload.length > MAX_PAYLOAD) {
            throw new IllegalArgumentException("payload exceeds " + MAX_PAYLOAD + " bytes");
        }
        ByteBuffer out = ByteBuffer.allocate(HEADER_SIZE + payload.length);
        out.order(ByteOrder.BIG_ENDIAN);
        out.putInt(MAGIC);
        out.put((byte) PROTOCOL_VERSION);
        out.put((byte) type);
        out.put((byte) 0);
        out.put((byte) 0);
        out.putLong(requestId);
        out.putInt(payload.length);
        out.put(payload);
        return out.array();
    }

    public static byte[] encodeJson(int type, long requestId, Object value) {
        String text = value == null ? "null" : Json.write(value);
        return encode(type, requestId,
                text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** Decodes and validates one complete frame. */
    public static Frame decode(byte[] bytes) throws IpcException {
        if (bytes == null || bytes.length < HEADER_SIZE) {
            throw new IpcException(IpcException.Code.PROTOCOL_MISMATCH,
                    "frame shorter than header: "
                            + (bytes == null ? "null" : bytes.length));
        }
        ByteBuffer in = ByteBuffer.wrap(bytes);
        in.order(ByteOrder.BIG_ENDIAN);
        int magic = in.getInt();
        if (magic != MAGIC) {
            throw new IpcException(IpcException.Code.PROTOCOL_MISMATCH,
                    "bad magic 0x" + Integer.toHexString(magic));
        }
        int version = in.get() & 0xFF;
        int type = in.get() & 0xFF;
        int flags = in.get() & 0xFF;
        int reserved = in.get() & 0xFF;
        long requestId = in.getLong();
        int payloadLength = in.getInt();
        if (version != PROTOCOL_VERSION) {
            throw new IpcException(IpcException.Code.VERSION_MISMATCH,
                    "wire version " + version + " != " + PROTOCOL_VERSION);
        }
        if (!Type.known(type)) {
            throw new IpcException(IpcException.Code.PROTOCOL_MISMATCH,
                    "unknown frame type " + type);
        }
        if (flags != 0 || reserved != 0) {
            throw new IpcException(IpcException.Code.PROTOCOL_MISMATCH,
                    "reserved header bytes are non-zero");
        }
        if (payloadLength < 0 || payloadLength > MAX_PAYLOAD
                || bytes.length != HEADER_SIZE + payloadLength) {
            throw new IpcException(IpcException.Code.PROTOCOL_MISMATCH,
                    "payload length " + payloadLength + " does not match frame "
                            + bytes.length);
        }
        byte[] payload = new byte[payloadLength];
        in.get(payload);
        return new Frame(version, type, requestId, payload);
    }
}
