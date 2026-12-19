// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.capability;

import org.cem.loader.ipc.Json;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Complete identity of the host artifact an attachment is bound to.
 *
 * <p>The point of this class is that an incomplete identity can never be
 * treated as a valid binding. A manifest or session that knows only the
 * package and version — but not the process ABI, the signer, the APK digests
 * and the running native build id — is a description of "some build of
 * Chrome", not of this process. {@link #complete()} and {@link #matches}
 * return false until every field that identifies the artifact is present.
 *
 * <p>Version name is not identity: Chrome 158 official and a fork at the same
 * version have different signers, APK digests and ELF build ids (measured and
 * recorded in artifacts.lock). Comparing only the version is how an engine
 * for one binary gets loaded into another.
 */
public final class HostIdentity {

    public static final int SCHEMA_VERSION = 1;

    private final String packageName;
    private final String versionName;
    private final long versionCode;
    /** ABI the process actually runs, not Build.SUPPORTED_ABIS[0]. */
    private final String processAbi;
    private final String signerSha256;
    private final String baseApkSha256;
    private final Map<String, String> splitApkSha256;
    private final String nativeBuildId;
    private final int providerSchemaVersion;
    private final int resolverVersion;
    /** Fields that could not be read; any entry makes the identity incomplete. */
    private final List<String> identityErrors;

    private HostIdentity(Builder b) {
        this.packageName = b.packageName;
        this.versionName = b.versionName;
        this.versionCode = b.versionCode;
        this.processAbi = b.processAbi;
        this.signerSha256 = b.signerSha256;
        this.baseApkSha256 = b.baseApkSha256;
        this.splitApkSha256 = Collections.unmodifiableMap(
                new LinkedHashMap<>(b.splitApkSha256));
        this.nativeBuildId = b.nativeBuildId;
        this.providerSchemaVersion = b.providerSchemaVersion;
        this.resolverVersion = b.resolverVersion;
        this.identityErrors = Collections.unmodifiableList(
                new ArrayList<>(b.identityErrors));
    }

    public String packageName() { return packageName; }
    public String versionName() { return versionName; }
    public long versionCode() { return versionCode; }
    public String processAbi() { return processAbi; }
    public String signerSha256() { return signerSha256; }
    public String baseApkSha256() { return baseApkSha256; }
    public Map<String, String> splitApkSha256() { return splitApkSha256; }
    public String nativeBuildId() { return nativeBuildId; }
    public int providerSchemaVersion() { return providerSchemaVersion; }
    public int resolverVersion() { return resolverVersion; }

    /** Fields that are absent/empty, in a stable order. */
    public List<String> missingFields() {
        List<String> missing = new ArrayList<>();
        if (isEmpty(packageName)) missing.add("package_name");
        if (isEmpty(versionName)) missing.add("version_name");
        if (versionCode <= 0) missing.add("version_code");
        if (isEmpty(processAbi)) missing.add("process_abi");
        if (isEmpty(signerSha256)) missing.add("signer_sha256");
        if (isEmpty(baseApkSha256)) missing.add("base_apk_sha256");
        if (isEmpty(nativeBuildId)) missing.add("native_build_id");
        if (providerSchemaVersion <= 0) missing.add("provider_schema_version");
        if (resolverVersion <= 0) missing.add("resolver_version");
        for (Map.Entry<String, String> e : splitApkSha256.entrySet()) {
            if (isEmpty(e.getKey()) || isEmpty(e.getValue())) {
                missing.add("split_apk_sha256[" + e.getKey() + "]");
            }
        }
        for (String error : identityErrors) {
            missing.add("error: " + error);
        }
        return missing;
    }

    public List<String> identityErrors() {
        return identityErrors;
    }

    /** True only when every artifact-identifying field is present. */
    public boolean complete() {
        return missingFields().isEmpty();
    }

    /**
     * True when both identities describe the same, complete artifact.
     *
     * <p>An incomplete identity on either side returns false: "unknown build
     * id" is not a wildcard. The split map must match exactly, including
     * split names, so a repackaged split set invalidates the binding.
     */
    public boolean matches(HostIdentity other) {
        if (other == null || !complete() || !other.complete()) {
            return false;
        }
        if (!packageName.equals(other.packageName)
                || !versionName.equals(other.versionName)
                || versionCode != other.versionCode
                || !processAbi.equals(other.processAbi)
                || !signerSha256.equals(other.signerSha256)
                || !baseApkSha256.equals(other.baseApkSha256)
                || !nativeBuildId.equals(other.nativeBuildId)
                || providerSchemaVersion != other.providerSchemaVersion
                || resolverVersion != other.resolverVersion) {
            return false;
        }
        return splitApkSha256.equals(other.splitApkSha256);
    }

    public Map<String, Object> toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("schema", Long.valueOf(SCHEMA_VERSION));
        m.put("package", packageName);
        m.put("version", versionName);
        m.put("version_code", Long.valueOf(versionCode));
        m.put("process_abi", processAbi);
        m.put("signer_sha256", signerSha256);
        m.put("base_apk_sha256", baseApkSha256);
        m.put("split_apk_sha256", new LinkedHashMap<String, Object>(splitApkSha256));
        m.put("native_build_id", nativeBuildId);
        m.put("provider_schema_version", Long.valueOf(providerSchemaVersion));
        m.put("resolver_version", Long.valueOf(resolverVersion));
        m.put("complete", Boolean.valueOf(complete()));
        m.put("missing", new ArrayList<Object>(missingFields()));
        m.put("errors", new ArrayList<Object>(identityErrors));
        return m;
    }

    public String toJsonString() {
        return Json.write(toJson());
    }

    @Override
    public String toString() {
        return "HostIdentity{" + packageName + " " + versionName + " (" + versionCode
                + ") abi=" + processAbi + " build=" + nativeBuildId
                + " complete=" + complete() + "}";
    }

    private static boolean isEmpty(String s) {
        return s == null || s.isEmpty();
    }

    public static Builder builder(String packageName, String versionName, long versionCode) {
        return new Builder(packageName, versionName, versionCode);
    }

    public static final class Builder {
        private final String packageName;
        private final String versionName;
        private final long versionCode;
        private String processAbi = "";
        private String signerSha256 = "";
        private String baseApkSha256 = "";
        private final Map<String, String> splitApkSha256 = new LinkedHashMap<>();
        private String nativeBuildId = "";
        private int providerSchemaVersion = SCHEMA_VERSION;
        private int resolverVersion = 1;
        private final List<String> identityErrors = new ArrayList<>();

        private Builder(String packageName, String versionName, long versionCode) {
            this.packageName = packageName;
            this.versionName = versionName;
            this.versionCode = versionCode;
        }

        public Builder processAbi(String abi) {
            this.processAbi = abi == null ? "" : abi;
            return this;
        }

        public Builder signer(String sha256) {
            this.signerSha256 = sha256 == null ? "" : sha256;
            return this;
        }

        public Builder baseApk(String sha256) {
            this.baseApkSha256 = sha256 == null ? "" : sha256;
            return this;
        }

        public Builder splitApk(String name, String sha256) {
            if (splitApkSha256.containsKey(name) || "base.apk".equals(name)) {
                return error("ambiguous split APK");
            }
            this.splitApkSha256.put(name == null ? "" : name,
                    sha256 == null ? "" : sha256);
            return this;
        }

        public Builder nativeBuildId(String buildId) {
            this.nativeBuildId = buildId == null ? "" : buildId;
            return this;
        }

        public Builder providerSchemaVersion(int version) {
            this.providerSchemaVersion = version;
            return this;
        }

        public Builder resolverVersion(int version) {
            this.resolverVersion = version;
            return this;
        }

        /** Records an unreadable field; the identity cannot become complete. */
        public Builder error(String reason) {
            if (reason != null && !reason.isEmpty()) {
                this.identityErrors.add(reason);
            }
            return this;
        }

        public HostIdentity build() {
            return new HostIdentity(this);
        }
    }
}
