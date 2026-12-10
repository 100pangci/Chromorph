// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.capability;

/**
 * A typed provider failure.
 *
 * <p>The code is part of the IPC error vocabulary so the engine can decide
 * whether to retry, degrade or report unsupported without parsing a message.
 */
public final class ProviderException extends Exception {

    public enum Code {
        INVALID_ARGUMENT,
        NOT_AVAILABLE,
        STALE_BINDING,
        TIMEOUT,
        CANCELLED,
        BACKPRESSURE,
        UNSUPPORTED,
        AUTH_DENIED,
        TRANSPORT_FAILURE,
        INTERNAL
    }

    public final Code code;
    public final boolean retryable;

    public ProviderException(Code code, String message, boolean retryable) {
        super(message == null ? code.name() : message);
        this.code = code;
        this.retryable = retryable;
    }

    public ProviderException(Code code, String message, boolean retryable, Throwable cause) {
        super(message == null ? code.name() : message, cause);
        this.code = code;
        this.retryable = retryable;
    }
}