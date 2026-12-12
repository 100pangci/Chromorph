// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.enginehost;

import android.os.Parcelable;
import android.view.Surface;

import org.cem.loader.ipc.IpcException;
import org.cem.loader.ipc.IpcPeer;

import java.util.List;
import java.util.Map;

/**
 * The seam between the IPC service and the native extension runtime.
 *
 * <p>The service itself owns only transport, authentication and request
 * routing. Everything answered about extensions originates here, from the
 * engine's real state. The current implementation is
 * {@link AbsentEngineRuntime}; when a build embeds the engine, this interface
 * is implemented over its JNI bridge without touching the service or the wire
 * protocol.
 *
 * <p>Contract:
 *
 * <ul>
 *   <li>{@link #capabilities()} is the only source of the HELLO_ACK capability
 *       map. It must report what the engine can actually do now, not what the
 *       build someday intends to support;
 *   <li>{@link #health()} reports host/transport liveness and runtime state
 *       separately, so "the service answered" is never confused with "the
 *       extension runtime is ready";
 *   <li>{@link #invoke} receives the full engine method namespace and must
 *       throw {@code UNSUPPORTED} when the runtime cannot serve it. The handler
 *       never fabricates a result.
 * </ul>
 */
public interface EngineRuntime {

    /** Transport and runtime health; never throws for a known-absent runtime. */
    Map<String, Object> health();

    /** Runtime state (state ladder) as JSON-encodable data. */
    Map<String, Object> state();

    /**
     * Capability rows for HELLO_ACK:
     * {@code [{id, status, detail}, ...]} with engine capability ids and
     * status names from the loader's capability framework.
     */
    List<Map<String, Object>> capabilities();

    /** Handles an engine.* method not served directly by the service. */
    Map<String, Object> invoke(String method, Map<String, Object> params,
                               IpcPeer.CancelToken token) throws IpcException;

    /**
     * Transfers the host popup window's output Surface to the runtime.
     *
     * <p>Called on an engine transport thread and authenticated by the
     * transport before it reaches here. {@code surface == null} detaches. A
     * runtime that does not host popups keeps the default refusal.
     *
     * @return whether the runtime accepted the surface
     */
    default boolean attachPopupSurface(String popupId, Surface surface,
                                       int width, int height) {
        return false;
    }

    /**
     * Delivers one input event forwarded from the host popup window.
     *
     * <p>Called on an engine transport thread. Ownership of the event passes
     * to the runtime, which injects and recycles it on its UI thread. A
     * runtime that does not host popups keeps the default refusal.
     *
     * @param kind 1 = touch, 2 = key, 3 = generic motion
     * @return whether the runtime accepted the event
     */
    default boolean popupInput(String popupId, int kind, Parcelable event) {
        return false;
    }

    /** Releases runtime resources; the service calls this once on destroy. */
    void shutdown();
}