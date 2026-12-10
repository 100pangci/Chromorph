// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import org.cem.loader.annotations.NonNull;
import org.cem.loader.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The resolved host interface map for one installed host build.
 *
 * <p>A manifest is a measured fact, not a declaration: every entry records the
 * switch number read from the host's own bytecode, and the digests of the APKs
 * it was read from. Its purpose is to make the binding auditable and to make
 * staleness detectable:
 *
 * <ul>
 *   <li>{@link #matches} answers "does this manifest describe the running
 *       install?" by comparing package, version, version code, ABI, and every
 *       APK digest that was recorded;
 *   <li>{@link #switchFor} refuses to answer for an unresolved interface, so
 *       a caller cannot accidentally use -1;
 *   <li>{@link #describe} is the line written to logcat and the capability
 *       report, so the numbers a run used are visible after the fact.
 * </ul>
 *
 * <p>No entry here is a default or a guess. There is deliberately no
 * "last known good" constant: a host that cannot be resolved must stop using
 * the mux surface, not fall back to a number from a previous release.
 */
public final class HostInterfaceManifest {

    public final String packageName;
    public final String versionName;
    public final long versionCode;
    public final String primaryAbi;
    /** APK file name -> SHA-256, for every dex-bearing APK. */
    public final Map<String, String> apkDigests;
    /** Absolute paths the dexes were read from (host-owned). */
    public final List<String> dexSources;
    /** Native library build id, when one could be read. */
    @Nullable public final String buildId;
    /** Number of APKs the install consists of (base + splits). */
    public final int apkCount;
    /** APKs whose digest could not be read; any entry makes the identity incomplete. */
    public final List<String> digestFailures;
    private final Map<String, HostInterfaceResolver.Resolved> interfaces;

    HostInterfaceManifest(@NonNull String packageName,
                          @NonNull String versionName,
                          long versionCode,
                          @NonNull String primaryAbi,
                          @NonNull Map<String, String> apkDigests,
                          int apkCount,
                          @NonNull List<String> digestFailures,
                          @NonNull List<String> dexSources,
                          @NonNull Map<String, HostInterfaceResolver.Resolved> interfaces,
                          @Nullable String buildId) {
        this.packageName = packageName;
        this.versionName = versionName;
        this.versionCode = versionCode;
        this.primaryAbi = primaryAbi;
        this.apkDigests = Collections.unmodifiableMap(new LinkedHashMap<>(apkDigests));
        this.apkCount = apkCount;
        this.digestFailures = Collections.unmodifiableList(new ArrayList<>(digestFailures));
        this.dexSources = Collections.unmodifiableList(new ArrayList<>(dexSources));
        this.interfaces = Collections.unmodifiableMap(new LinkedHashMap<>(interfaces));
        this.buildId = buildId;
    }

    /**
     * Identity completeness of the artifact, independent of whether the
     * interfaces resolved. A manifest missing a digest, with a failed hash, or
     * without the native build id describes "some Chrome", not this process.
     */
    public boolean identityComplete() {
        return packageName != null && !packageName.isEmpty()
                && versionName != null && !versionName.isEmpty()
                && versionCode > 0
                && primaryAbi != null && !primaryAbi.isEmpty()
                && buildId != null && !buildId.isEmpty()
                && digestFailures.isEmpty()
                && apkCount > 0
                && apkDigests.size() == apkCount;
    }

    /**
     * True when this manifest was derived from the install that is running now.
     *
     * <p>The native build id is part of the comparison. Two installs can share
     * package, version and ABI and still be different binaries with different
     * J/N tables (measured: official 158 vs Titanium 158). An unknown build id
     * on either side is a mismatch, not a wildcard.
     */
    public boolean matches(@NonNull String otherPackage, @NonNull String otherVersion,
                           long otherVersionCode, @NonNull String otherAbi,
                           @NonNull Map<String, String> otherDigests,
                           @Nullable String otherBuildId) {
        if (!identityComplete()
                || otherBuildId == null || otherBuildId.isEmpty()
                || !buildId.equals(otherBuildId)
                || otherDigests == null || otherDigests.isEmpty()) {
            return false;
        }
        if (!packageName.equals(otherPackage)
                || !versionName.equals(otherVersion)
                || versionCode != otherVersionCode
                || !primaryAbi.equals(otherAbi)) {
            return false;
        }
        if (!apkDigests.keySet().equals(otherDigests.keySet())) {
            return false;
        }
        for (Map.Entry<String, String> entry : apkDigests.entrySet()) {
            if (!entry.getValue().equals(otherDigests.get(entry.getKey()))) {
                return false;
            }
        }
        return true;
    }

    /** Every resolved interface entry. */
    @NonNull
    public List<HostInterfaceResolver.Resolved> entries() {
        return new ArrayList<>(interfaces.values());
    }

    /** True when every declared interface resolved from installed bytecode. */
    public boolean complete() {
        for (HostInterfaceResolver.Resolved resolved : interfaces.values()) {
            if (!resolved.resolved) {
                return false;
            }
        }
        return true;
    }

    /** All interface ids that did not resolve. */
    @NonNull
    public List<String> unresolved() {
        List<String> out = new ArrayList<>();
        for (HostInterfaceResolver.Resolved resolved : interfaces.values()) {
            if (!resolved.resolved) {
                out.add(resolved.id);
            }
        }
        return out;
    }

    /**
     * The measured switch number for an interface.
     *
     * @throws IllegalStateException when the interface is not resolved; using
     *         a guessed number would dispatch to an unrelated native function
     */
    public int switchFor(@NonNull String id) {
        HostInterfaceResolver.Resolved resolved = interfaces.get(id);
        if (resolved == null) {
            throw new IllegalStateException("unknown host interface " + id);
        }
        if (!resolved.resolved || resolved.switchNumber < 0) {
            throw new IllegalStateException("host interface " + id + " is not resolved: "
                    + resolved.evidence);
        }
        return resolved.switchNumber;
    }

    /** True when the interface resolved; callers must check before using a number. */
    public boolean isResolved(@NonNull String id) {
        HostInterfaceResolver.Resolved resolved = interfaces.get(id);
        return resolved != null && resolved.resolved;
    }

    /** One-line summary for logcat and the capability report. */
    @NonNull
    public String describe() {
        StringBuilder sb = new StringBuilder();
        sb.append("host-iface ").append(packageName).append(' ').append(versionName)
                .append(" (").append(versionCode).append(") ").append(primaryAbi);
        if (buildId != null) {
            sb.append(" build=").append(buildId);
        }
        if (!identityComplete()) {
            sb.append(" IDENTITY-INCOMPLETE");
            if (!digestFailures.isEmpty()) {
                sb.append(" digest-failures=").append(digestFailures);
            }
        }
        for (HostInterfaceResolver.Resolved resolved : interfaces.values()) {
            sb.append("; ").append(resolved.id).append('=');
            if (resolved.resolved) {
                sb.append(resolved.mux).append('#').append(resolved.switchNumber);
            } else {
                sb.append("UNRESOLVED");
            }
        }
        return sb.toString();
    }

    /** Machine-readable form, one JSON object per line of fields. */
    @NonNull
    public String toJson() {
        StringBuilder sb = new StringBuilder("{\n");
        sb.append("  \"package\": \"").append(escape(packageName)).append("\",\n");
        sb.append("  \"version_name\": \"").append(escape(versionName)).append("\",\n");
        sb.append("  \"version_code\": ").append(versionCode).append(",\n");
        sb.append("  \"abi\": \"").append(escape(primaryAbi)).append("\",\n");
        sb.append("  \"build_id\": ")
                .append(buildId == null ? "null" : "\"" + escape(buildId) + "\"").append(",\n");
        sb.append("  \"identity_complete\": ").append(identityComplete()).append(",\n");
        sb.append("  \"apk_count\": ").append(apkCount).append(",\n");
        sb.append("  \"digest_failures\": [");
        for (int i = 0; i < digestFailures.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append('"').append(escape(digestFailures.get(i))).append('"');
        }
        sb.append("],\n");
        sb.append("  \"apk_sha256\": {");
        boolean first = true;
        for (Map.Entry<String, String> entry : apkDigests.entrySet()) {
            if (!first) {
                sb.append(", ");
            }
            first = false;
            sb.append('"').append(escape(entry.getKey())).append("\": \"")
                    .append(entry.getValue()).append('"');
        }
        sb.append("},\n");
        sb.append("  \"interfaces\": [\n");
        boolean firstInterface = true;
        for (HostInterfaceResolver.Resolved resolved : interfaces.values()) {
            if (!firstInterface) {
                sb.append(",\n");
            }
            firstInterface = false;
            sb.append("    {\"id\": \"").append(escape(resolved.id))
                    .append("\", \"mux\": \"").append(escape(resolved.mux))
                    .append("\", \"descriptor\": \"").append(escape(resolved.descriptor))
                    .append("\", \"switch\": ").append(resolved.resolved
                            ? String.valueOf(resolved.switchNumber) : "null")
                    .append(", \"resolved\": ").append(resolved.resolved)
                    .append(", \"evidence\": \"").append(escape(resolved.evidence))
                    .append("\"}");
        }
        sb.append("\n  ]\n}\n");
        return sb.toString();
    }

    private static String escape(String value) {
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\': sb.append("\\\\"); break;
                case '"': sb.append("\\\""); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }
}
