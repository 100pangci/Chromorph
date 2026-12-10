// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ipc;

/**
 * Typed IPC failure.
 *
 * <p>The code travels on the wire; the message is for logs and must not contain
 * page content, cookies or account data.
 */
public final class IpcException extends Exception {

    public enum Code {
        PROTOCOL_MISMATCH(1, false),
        VERSION_MISMATCH(2, false),
        BUILD_MISMATCH(3, false),
        AUTH_DENIED(4, false),
        NOT_HANDSHAKEN(5, false),
        UNKNOWN_METHOD(6, false),
        INVALID_ARGUMENT(7, false),
        NOT_AVAILABLE(8, true),
        TIMEOUT(9, true),
        CANCELLED(10, false),
        BACKPRESSURE(11, true),
        RATE_LIMITED(12, true),
        MESSAGE_TOO_LARGE(13, false),
        SESSION_INVALID(14, false),
        PEER_DIED(15, true),
        TRANSPORT_FAILURE(16, true),
        INTERNAL(17, false);

        public final int wireCode;
        public final boolean retryable;

        Code(int wireCode, boolean retryable) {
            this.wireCode = wireCode;
            this.retryable = retryable;
        }

        public static Code fromWire(int code) {
            for (Code c : values()) {
                if (c.wireCode == code) {
                    return c;
                }
            }
            return INTERNAL;
        }
    }

    public final Code code;

    public IpcException(Code code, String message) {
        super(message == null ? code.name() : message);
        this.code = code;
    }

    public IpcException(Code code, String message, Throwable cause) {
        super(message == null ? code.name() : message, cause);
        this.code = code;
    }

    public boolean retryable() {
        return code.retryable;
    }
}