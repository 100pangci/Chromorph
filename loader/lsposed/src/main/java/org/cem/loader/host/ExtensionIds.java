// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.host;

import org.cem.loader.annotations.NonNull;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Extension ids, computed exactly the way the host computes them.
 *
 * <p>An unpacked extension has no public key, so Chromium derives its id from
 * the install path: {@code crx_file::id_util::GenerateIdForPath} hashes the
 * path bytes with SHA-256 and keeps the first 16 bytes. Each hex nibble is
 * then shifted into the {@code a}-{@code p} alphabet the extension system
 * uses ({@code ConvertHexadecimalToIDAlphabet} in
 * {@code components/crx_file/id_util.cc}).
 *
 * <p>This class exists so the acceptance harness can state what it expects
 * <em>before</em> asking the engine to install: "the registry must contain
 * this id afterwards". Without it the harness could only report "some
 * extension appeared", which is not the property under test.
 *
 * <p>Path canonicalization is the caller's job. The engine calls
 * {@code base::MakeAbsoluteFilePath}, which resolves symbolic links; on
 * Android {@code /data/user/0/...} is a link to {@code /data/data/...}, so a
 * harness that passes the former must also compute the id from the canonical
 * form (see {@code AcceptanceHarness}).
 */
public final class ExtensionIds {

    private ExtensionIds() {}

    /**
     * The extension id Chromium would assign to an unpacked extension at this
     * path. The path is taken as the exact byte sequence the engine will see.
     */
    @NonNull
    public static String idForPath(@NonNull String path) {
        return idForPathBytes(path.getBytes(StandardCharsets.UTF_8));
    }

    /** As {@link #idForPath}, with the already-encoded path bytes. */
    @NonNull
    public static String idForPathBytes(@NonNull byte[] pathBytes) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            // Every Android runtime ships SHA-256; reaching this would mean the
            // platform is so broken that reporting an empty id is the honest
            // answer.
            return "";
        }
        byte[] hash = digest.digest(pathBytes);
        StringBuilder sb = new StringBuilder(32);
        for (int i = 0; i < 16 && i < hash.length; i++) {
            int b = hash[i] & 0xFF;
            sb.append((char) ('a' + (b >> 4)));
            sb.append((char) ('a' + (b & 0x0F)));
        }
        return sb.toString();
    }
}
