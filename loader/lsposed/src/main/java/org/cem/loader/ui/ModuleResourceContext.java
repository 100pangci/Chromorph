// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.ui;

import android.content.Context;
import android.content.ContextWrapper;
import android.view.LayoutInflater;

/**
 * Package-resource context bound to the module's injected class loader.
 *
 * <p>The context returned by {@code createPackageContext("org.cem.loader")}
 * resolves module resources and theme attributes correctly, but in the host
 * process its {@link ClassLoader} does not expose the module dex: inflating a
 * ported layout then fails with {@code ClassNotFoundException} for the ported
 * custom views (observed on device for
 * {@code RadioButtonWithDescriptionLayout}). This wrapper keeps the package
 * context's resources and theme and overrides only {@link #getClassLoader()}
 * with the loader LSPosed used to inject the module, so custom views are the
 * same classes the binder code casts to.
 */
final class ModuleResourceContext extends ContextWrapper {

    private ModuleResourceContext(Context base) {
        super(base);
    }

    @Override
    public ClassLoader getClassLoader() {
        return ModuleResourceContext.class.getClassLoader();
    }

    /** Returns {@code base} wrapped once; nested wrappers are not created. */
    static Context wrap(Context base) {
        return base instanceof ModuleResourceContext
                ? base : new ModuleResourceContext(base);
    }

    /**
     * An inflater whose context is the wrapped package context. {@code
     * LayoutInflater.from(wrapper)} would return the package context's own
     * inflater (ContextWrapper delegates getSystemService to base), whose
     * class loader is the one that cannot see the module dex, so the inflater
     * is cloned in the wrapper context instead.
     */
    static LayoutInflater inflater(Context base) {
        return LayoutInflater.from(base).cloneInContext(wrap(base));
    }
}
