// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.enginehost;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.util.Log;

import org.cem.loader.ipc.IpcPeer;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-transaction authorization for the engine binder.
 *
 * <p>The caller is the browser process hosting the injected module, not the
 * module's own app: LSPosed runs the module code under the host UID. A
 * manifest permission granted to {@code org.cem.loader} therefore cannot
 * protect this service. Authorization is resolved on every new UID:
 *
 * <ol>
 *   <li>the calling UID must resolve to at least one package;
 *   <li>that package must be named in the engine host's bundled ACL;
 *   <li>the package's current signing certificate SHA-256 must equal the digest
 *       recorded for it in the ACL.
 * </ol>
 *
 * <p>Unknown UID, unreadable signing info, an absent ACL entry and a digest
 * mismatch all deny. Decisions are cached per UID; a package cannot change its
 * signer without a reinstall, which restarts this process.
 */
final class AuthPolicy {

    private static final String TAG = "CEMEngine";

    private final PackageManager pm;
    private final ClientAcl acl;
    private final Map<Integer, IpcPeer.Authenticator.Decision> cache =
            new ConcurrentHashMap<>();

    AuthPolicy(Context context) {
        this.pm = context.getPackageManager();
        this.acl = ClientAcl.load(context);
    }

    IpcPeer.Authenticator.Decision verify(int uid) {
        IpcPeer.Authenticator.Decision cached = cache.get(uid);
        if (cached != null) {
            return cached;
        }
        IpcPeer.Authenticator.Decision decision = decide(uid);
        cache.put(uid, decision);
        return decision;
    }

    private IpcPeer.Authenticator.Decision decide(int uid) {
        if (uid <= 0) {
            return IpcPeer.Authenticator.Decision.deny("uid 0 refused");
        }
        String[] packages = pm.getPackagesForUid(uid);
        if (packages == null || packages.length == 0) {
            return IpcPeer.Authenticator.Decision.deny("unknown uid " + uid);
        }
        boolean listed = false;
        for (String pkg : packages) {
            byte[] certificate = certificateOf(pkg);
            if (certificate == null) {
                continue;
            }
            if (acl.allows(pkg, certificate)) {
                return IpcPeer.Authenticator.Decision.allow(pkg + "/uid" + uid);
            }
            if (acl.lists(pkg)) {
                listed = true;
            }
        }
        return IpcPeer.Authenticator.Decision.deny(listed
                ? "signer mismatch for a listed package of uid " + uid
                : "uid " + uid + " is not in the engine host ACL");
    }

    private byte[] certificateOf(String packageName) {
        try {
            PackageInfo info = pm.getPackageInfo(packageName,
                    PackageManager.GET_SIGNING_CERTIFICATES);
            if (info == null || info.signingInfo == null) {
                return null;
            }
            Signature[] signers = info.signingInfo.getApkContentsSigners();
            if (signers == null || signers.length != 1) {
                // Rotated or split signing is not modelled; fail closed.
                return null;
            }
            return signers[0].toByteArray();
        } catch (PackageManager.NameNotFoundException e) {
            return null;
        } catch (Throwable t) {
            Log.w(TAG, "CEM cannot read signer of " + packageName, t);
            return null;
        }
    }
}