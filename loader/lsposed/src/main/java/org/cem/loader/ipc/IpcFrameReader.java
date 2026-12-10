// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ipc;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Reads framed messages from a stream transport (tests, local sockets) and
 * hands complete frames to an {@link IpcPeer}.
 *
 * <p>The reader validates the header before allocating the payload, so a
 * corrupted length cannot reserve arbitrary memory. A truncated frame is a
 * connection failure: the peer fails all pending requests and the stream is
 * closed.
 */
public final class IpcFrameReader implements Runnable {

    private final InputStream input;
    private final IpcPeer peer;
    private final String label;

    public IpcFrameReader(InputStream input, IpcPeer peer, String label) {
        this.input = input;
        this.peer = peer;
        this.label = label == null ? "stream" : label;
    }

    @Override
    public void run() {
        DataInputStream in = new DataInputStream(input);
        byte[] header = new byte[Wire.HEADER_SIZE];
        try {
            while (true) {
                int first = in.read();
                if (first < 0) {
                    peer.onTransportClosed(label + " closed");
                    return;
                }
                header[0] = (byte) first;
                in.readFully(header, 1, header.length - 1);
                ByteBuffer buffer = ByteBuffer.wrap(header);
                buffer.order(ByteOrder.BIG_ENDIAN);
                int magic = buffer.getInt();
                int version = buffer.get() & 0xFF;
                int type = buffer.get() & 0xFF;
                int flags = buffer.get() & 0xFF;
                int reserved = buffer.get() & 0xFF;
                long requestId = buffer.getLong();
                int payloadLength = buffer.getInt();
                if (magic != Wire.MAGIC || version != Wire.PROTOCOL_VERSION
                        || !Wire.Type.known(type) || flags != 0 || reserved != 0
                        || payloadLength < 0 || payloadLength > Wire.MAX_PAYLOAD) {
                    peer.onTransportClosed(label + " protocol error in header");
                    return;
                }
                byte[] frame = new byte[Wire.HEADER_SIZE + payloadLength];
                System.arraycopy(header, 0, frame, 0, header.length);
                in.readFully(frame, header.length, payloadLength);
                // decode() repeats the validation; keeping a single
                // implementation of the rules is worth the second pass.
                Wire.decode(frame);
                peer.receive(frame);
            }
        } catch (EOFException e) {
            peer.onTransportClosed(label + " truncated frame");
        } catch (IpcException e) {
            peer.onTransportClosed(label + " protocol error: " + e.getMessage());
        } catch (IOException e) {
            peer.onTransportClosed(label + " I/O error: " + e.getMessage());
        }
    }
}