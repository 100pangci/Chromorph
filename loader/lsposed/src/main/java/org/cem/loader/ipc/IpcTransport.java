// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ipc;

import java.io.IOException;

/**
 * Byte transport for {@link IpcPeer}.
 *
 * <p>Production uses a Binder-backed transport (the engine host exports a
 * bound service). Tests use an in-memory pair. The protocol layer does not
 * know which one it has, but authentication is deliberately NOT part of this
 * interface: the transport that can name its peer (Binder calling UID) supplies
 * a {@link IpcPeer.Authenticator}; a transport that cannot must refuse to run
 * as a server.
 */
public interface IpcTransport {

    /** Sends one complete frame. Must be thread-safe. */
    void send(byte[] frame) throws IOException;

    /** Closes the transport; later sends fail. Idempotent. */
    void close();

    /** Short description for logs; must not contain user data. */
    String describe();
}