// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.capability;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Static description of a capability: what the engine may ask for, and under
 * which conditions a provider is allowed to answer.
 *
 * <p>The descriptor is data, not a claim. Its mutable status lives in
 * {@link CapabilityRegistry} and is derived from {@link CapabilityEvidence};
 * describing a capability never makes it available.
 *
 * <p>Stable capability ids are the only names extension code is allowed to
 * use. They must not embed a host class name, a switch number or an offset:
 * those belong in a provider's resolution evidence, which can be invalidated
 * when the artifact changes.
 */
public final class CapabilityDescriptor {

    private final String id;
    private final String contract;
    private final List<String> runtimeConditions;
    private final ProviderType primaryProviderType;
    private final String interfaceSource;
    private final String threadRequirement;
    private final String permissionRequirement;
    private final String lifecycleRequirement;
    private final String coverage;
    private final Map<String, String> metadata;

    private CapabilityDescriptor(Builder b) {
        this.id = b.id;
        this.contract = b.contract;
        this.runtimeConditions = Collections.unmodifiableList(new ArrayList<>(b.runtimeConditions));
        this.primaryProviderType = b.primaryProviderType;
        this.interfaceSource = b.interfaceSource;
        this.threadRequirement = b.threadRequirement;
        this.permissionRequirement = b.permissionRequirement;
        this.lifecycleRequirement = b.lifecycleRequirement;
        this.coverage = b.coverage;
        this.metadata = Collections.unmodifiableMap(new LinkedHashMap<>(b.metadata));
    }

    public String id() { return id; }
    public String contract() { return contract; }
    public List<String> runtimeConditions() { return runtimeConditions; }
    public ProviderType primaryProviderType() { return primaryProviderType; }
    public String interfaceSource() { return interfaceSource; }
    public String threadRequirement() { return threadRequirement; }
    public String permissionRequirement() { return permissionRequirement; }
    public String lifecycleRequirement() { return lifecycleRequirement; }
    public String coverage() { return coverage; }
    public Map<String, String> metadata() { return metadata; }

    public static Builder builder(String id, String contract) {
        return new Builder(id, contract);
    }

    public static final class Builder {
        private final String id;
        private final String contract;
        private final List<String> runtimeConditions = new ArrayList<>();
        private final Map<String, String> metadata = new LinkedHashMap<>();
        private ProviderType primaryProviderType = ProviderType.TEST;
        private String interfaceSource = "";
        private String threadRequirement = "any";
        private String permissionRequirement = "none";
        private String lifecycleRequirement = "host session ready";
        private String coverage = "complete";

        private Builder(String id, String contract) {
            if (id == null || id.isEmpty()) {
                throw new IllegalArgumentException("capability id is empty");
            }
            if (contract == null || contract.isEmpty()) {
                throw new IllegalArgumentException("capability contract is empty");
            }
            this.id = id;
            this.contract = contract;
        }

        public Builder provider(ProviderType type) {
            this.primaryProviderType = type;
            return this;
        }

        public Builder source(String source) {
            this.interfaceSource = source;
            return this;
        }

        public Builder thread(String requirement) {
            this.threadRequirement = requirement;
            return this;
        }

        public Builder permission(String requirement) {
            this.permissionRequirement = requirement;
            return this;
        }

        public Builder lifecycle(String requirement) {
            this.lifecycleRequirement = requirement;
            return this;
        }

        public Builder coverage(String coverage) {
            this.coverage = coverage;
            return this;
        }

        public Builder condition(String condition) {
            this.runtimeConditions.add(condition);
            return this;
        }

        public Builder meta(String key, String value) {
            this.metadata.put(key, value);
            return this;
        }

        public CapabilityDescriptor build() {
            return new CapabilityDescriptor(this);
        }
    }
}