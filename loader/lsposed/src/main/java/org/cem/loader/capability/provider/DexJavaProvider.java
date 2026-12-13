// Copyright 2026 The Chromorph Authors
// SPDX-License-Identifier: GPL-3.0-or-later

package org.cem.loader.capability.provider;

import org.cem.loader.capability.CapabilityDescriptor;
import org.cem.loader.capability.CapabilityIds;
import org.cem.loader.capability.CapabilityProvider;
import org.cem.loader.capability.CapabilityRegistry;
import org.cem.loader.capability.CapabilityRequest;
import org.cem.loader.capability.CapabilityStatus;
import org.cem.loader.capability.ProviderException;
import org.cem.loader.capability.ProviderType;
import org.cem.loader.host.HostCapabilityReport;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * T3 provider: Java/DEX structure and factory behaviour observed in the live
 * host class loader.
 *
 * <p>This provider is deliberately conservative. A class that exists proves
 * DISCOVERED. A factory whose {@code create()} returned a real implementation
 * proves that the bridge can be constructed — still not that the UI it feeds
 * was rendered, so the capability is reported DEGRADED with the coverage
 * stated, never AVAILABLE.
 *
 * <p>It never invokes a host method it did not obtain from a resolved class in
 * the host's own loader; the report passed in is produced by
 * {@code HostProbe} with split-aware resolution.
 */
public final class DexJavaProvider implements CapabilityProvider {

    /** Exercises one DEX-level host contract on the live host. */
    public interface LiveProbe {
        Result probe(String capabilityId);
    }

    /** One exercised contract; {@code facts} become capability evidence. */
    public static final class Result {
        public final boolean available;
        public final String detail;
        public final Map<String, String> facts;

        public Result(boolean available, String detail, Map<String, String> facts) {
            this.available = available;
            this.detail = detail == null ? "" : detail;
            this.facts = facts == null ? new LinkedHashMap<String, String>() : facts;
        }

        public static Result unavailable(String reason) {
            return new Result(false, reason, null);
        }
    }

    private final String id;
    private final HostCapabilityReport report;
    private final LiveProbe probe;

    public DexJavaProvider(String id, HostCapabilityReport report) {
        this(id, report, null);
    }

    public DexJavaProvider(String id, HostCapabilityReport report, LiveProbe probe) {
        this.id = id;
        this.report = report;
        this.probe = probe;
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public ProviderType type() {
        return ProviderType.DEX_JAVA;
    }

    @Override
    public List<CapabilityDescriptor> descriptors() {
        List<CapabilityDescriptor> out = new ArrayList<>();
        out.add(CapabilityDescriptor.builder(CapabilityIds.HOST_BROWSER_PROCESS,
                        "the host browser process is reachable and its startup classes exist")
                .provider(ProviderType.DEX_JAVA)
                .source("host class loader")
                .thread("browser UI thread")
                .lifecycle("host process alive")
                .coverage("real BrowserStartupController instance reports full browser started")
                .build());
        out.add(CapabilityDescriptor.builder(CapabilityIds.PROFILE_REGULAR,
                        "the regular Profile type exists in the host")
                .provider(ProviderType.DEX_JAVA)
                .source("host class loader")
                .thread("browser UI thread")
                .lifecycle("Profile alive")
                .coverage("real Profile factory and BrowserContextHandle exercised")
                .build());
        out.add(CapabilityDescriptor.builder(CapabilityIds.PROFILE_INCOGNITO,
                        "the incognito Profile type exists in the host")
                .provider(ProviderType.DEX_JAVA)
                .source("host class loader")
                .thread("browser UI thread")
                .lifecycle("Profile alive")
                .coverage("type presence only")
                .build());
        out.add(CapabilityDescriptor.builder(CapabilityIds.TAB_MODEL_LIST,
                        "live tabs can be enumerated from the host's TabImpl surface")
                .provider(ProviderType.DEX_JAVA)
                .source("host class loader")
                .thread("browser UI thread")
                .lifecycle("TabModel alive")
                .coverage("real TabModel enumeration")
                .build());
        out.add(CapabilityDescriptor.builder(CapabilityIds.TAB_MODEL_ACTIVE,
                        "the active tab can be read from the live tab surface")
                .provider(ProviderType.DEX_JAVA)
                .source("host class loader")
                .thread("browser UI thread")
                .lifecycle("TabModel alive")
                .coverage("active tab read from the real TabModel")
                .build());
        out.add(CapabilityDescriptor.builder(CapabilityIds.EXTENSION_MENU,
                        "construct the host extension menu bridge")
                .provider(ProviderType.DEX_JAVA)
                .source("factory.create() returned an implementation")
                .thread("browser UI thread")
                .permission("user-visible Chrome UI")
                .lifecycle("browser window exists")
                .coverage("bridge construction only; menu rendering not exercised")
                .build());
        out.add(CapabilityDescriptor.builder(CapabilityIds.EXTENSION_WEBUI,
                        "the runtime chrome://extensions page is carried by a real host Tab "
                                + "navigated to Chrome's registered chrome-native://extensions "
                                + "NativePage URL")
                .provider(ProviderType.DEX_JAVA)
                .source("LoadUrlParams boundary + TabDelegateFactory.createNativePage seam")
                .thread("browser UI thread")
                .lifecycle("browser window exists")
                .coverage("host tab lifecycle owns the page view/navigation/URL bar/thumbnail; "
                        + "the page is not a host WebUI")
                .build());
        return out;
    }

    @Override
    public List<String> capabilities() {
        return Arrays.asList(CapabilityIds.HOST_BROWSER_PROCESS,
                CapabilityIds.PROFILE_REGULAR, CapabilityIds.PROFILE_INCOGNITO,
                CapabilityIds.TAB_MODEL_LIST, CapabilityIds.TAB_MODEL_ACTIVE,
                CapabilityIds.EXTENSION_MENU, CapabilityIds.EXTENSION_WEBUI);
    }

    @Override
    public void discover(CapabilityRegistry registry) {
        if (report == null) {
            failAll(registry, "no host capability report");
            return;
        }
        discover(registry, CapabilityIds.HOST_BROWSER_PROCESS,
                "application_status", "browser_startup_controller");
        discover(registry, CapabilityIds.PROFILE_REGULAR, "profiles");
        discover(registry, CapabilityIds.PROFILE_INCOGNITO, "profiles");
        // Chrome 158 renames TabModelSelector away; the live enumeration source is
        // the JNI-locked TabImpl surface HostTabBridge resolved, so presence is
        // not the gate. The validate step still needs a real snapshot.
        registry.recordDiscovered(CapabilityIds.TAB_MODEL_LIST, id,
                "live TabImpl enumeration surface resolved by the tab bridge", null);
        registry.recordDiscovered(CapabilityIds.TAB_MODEL_ACTIVE, id,
                "live TabImpl enumeration surface resolved by the tab bridge", null);
        // Official Chrome 158 does not compile the extension WebUI classes, so
        // their absence is expected and no longer the gate. The graft records
        // the NativePage seam instead; a missing marker keeps the honest
        // "host WebUI classes absent" report.
        if (report.has(CapabilityIds.EXTENSION_WEBUI)) {
            Map<String, String> facts = new LinkedHashMap<>();
            facts.put("seam", "TabDelegateFactory.createNativePage");
            facts.put("host", "TabImpl native-page lifecycle");
            registry.recordDiscovered(CapabilityIds.EXTENSION_WEBUI, id,
                    "runtime page installed through the host NativePage seam", facts);
        } else {
            discover(registry, CapabilityIds.EXTENSION_WEBUI,
                    "extension_ui", "extension_ui_backend_impl");
        }
        if (report.has("factory/browser_window_helper")) {
            Map<String, String> facts = new LinkedHashMap<>();
            facts.put("bridge", "factory returned an implementation");
            registry.recordDiscovered(CapabilityIds.EXTENSION_MENU, id,
                    "extension menu bridge factory is wired", facts);
        } else {
            registry.recordUnsupported(CapabilityIds.EXTENSION_MENU, id,
                    "extension menu bridge factory is absent or a stub", null);
        }
    }

    @Override
    public void resolve(CapabilityRegistry registry) {
        for (String capabilityId : capabilities()) {
            if (registry.status(capabilityId) != CapabilityStatus.DISCOVERED) {
                continue;
            }
            registry.recordResolved(capabilityId, id,
                    "host class resolved; contract not exercised", null);
        }
    }

    @Override
    public void validate(CapabilityRegistry registry) {
        // Only the menu bridge was actually constructed by the probe. The rest
        // stay RESOLVED unless the live probe below exercised their real call
        // contract; pretending otherwise is exactly the conflation this
        // framework exists to prevent.
        CapabilityRegistry.Snapshot menu = registry.snapshot(CapabilityIds.EXTENSION_MENU);
        if (menu != null && menu.status == CapabilityStatus.RESOLVED) {
            registry.recordValidated(CapabilityIds.EXTENSION_MENU, id,
                    "factory.create() returned a non-null bridge", null);
            registry.recordDegraded(CapabilityIds.EXTENSION_MENU, id,
                    "bridge construction only; menu UI rendering not exercised",
                    "UI rendering not exercised", null);
        }
        CapabilityRegistry.Snapshot webui =
                registry.snapshot(CapabilityIds.EXTENSION_WEBUI);
        if (webui != null && webui.status == CapabilityStatus.RESOLVED) {
            registry.recordDegraded(CapabilityIds.EXTENSION_WEBUI, id,
                    "host tab lifecycle + NativePage view; the page is not a host WebUI "
                            + "configuration (official Chrome has no extensions WebUI)",
                    "host page hosting verified by device acceptance only", null);
        }
        if (probe == null) {
            return;
        }
        for (String capabilityId : new String[] {
                CapabilityIds.HOST_BROWSER_PROCESS,
                CapabilityIds.PROFILE_REGULAR,
                CapabilityIds.TAB_MODEL_LIST,
                CapabilityIds.TAB_MODEL_ACTIVE}) {
            CapabilityRegistry.Snapshot snapshot = registry.snapshot(capabilityId);
            if (snapshot == null || snapshot.status != CapabilityStatus.RESOLVED) {
                continue;
            }
            Result result;
            try {
                result = probe.probe(capabilityId);
            } catch (Throwable t) {
                result = Result.unavailable("live host call failed: " + t);
            }
            if (result == null || !result.available) {
                continue; // stays RESOLVED; the report names the unexercised gap
            }
            registry.recordValidated(capabilityId, id, result.detail, result.facts);
            registry.recordAvailable(capabilityId, id, result.detail, result.facts);
        }
    }

    @Override
    public Map<String, Object> invoke(CapabilityRequest request) throws ProviderException {
        throw new ProviderException(ProviderException.Code.NOT_AVAILABLE,
                "DEX provider validates structure, not host actions: "
                        + request.capabilityId, false);
    }

    @Override
    public void invalidate(CapabilityRegistry registry, String reason) {
        // Registry-driven; no local binding.
    }

    @Override
    public void shutdown() {
    }

    private void discover(CapabilityRegistry registry, String capabilityId, String... probeNames) {
        boolean present = true;
        StringBuilder missing = new StringBuilder();
        for (String probeName : probeNames) {
            if (!report.has(probeName)) {
                present = false;
                if (missing.length() > 0) {
                    missing.append(", ");
                }
                missing.append(probeName);
            }
        }
        if (present) {
            registry.recordDiscovered(capabilityId, id, "host class present", null);
        } else {
            registry.recordUnsupported(capabilityId, id,
                    "missing host class: " + missing, null);
        }
    }

    private void failAll(CapabilityRegistry registry, String reason) {
        for (String capabilityId : capabilities()) {
            registry.recordUnsupported(capabilityId, id, reason, null);
        }
    }
}