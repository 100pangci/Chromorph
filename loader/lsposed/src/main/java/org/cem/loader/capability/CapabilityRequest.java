// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.capability;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** One typed capability call: stable id, parameters, deadline and caller context. */
public final class CapabilityRequest {

    public final String capabilityId;
    public final Map<String, Object> params;
    public final long deadlineMs;
    public final String callingContext;

    public CapabilityRequest(String capabilityId, Map<String, Object> params,
                             long deadlineMs, String callingContext) {
        if (capabilityId == null || capabilityId.isEmpty()) {
            throw new IllegalArgumentException("capability id is empty");
        }
        this.capabilityId = capabilityId;
        this.params = Collections.unmodifiableMap(new LinkedHashMap<>(
                params == null ? Collections.<String, Object>emptyMap() : params));
        this.deadlineMs = deadlineMs;
        this.callingContext = callingContext == null ? "" : callingContext;
    }

    public String stringParam(String key) {
        Object value = params.get(key);
        return value instanceof String ? (String) value : null;
    }

    public long longParam(String key, long fallback) {
        Object value = params.get(key);
        return value instanceof Number ? ((Number) value).longValue() : fallback;
    }
}