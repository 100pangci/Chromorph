// GENERATED FILE -- do not edit.
// Source: engine/exports/HostSymbols.json
// Regenerate with: python tools/build/gen_host_symbols.py
//
// Each entry maps a logical capability to the mangled symbols that can
// satisfy it. verify_mangling.py checks every literal below against
// llvm-cxxfilt, so a length-prefix typo fails the test suite instead of
// silently making the probe unreachable.


// allocator: Engine objects must be allocated and freed by the host's partition allocator; mixing allocators corrupts the heap.
// required = true
PROBE("allocator_new", "_Znwm", "_ZnwmSt11align_val_t")
PROBE("allocator_new_array", "_Znam", "_ZnamSt11align_val_t")
PROBE("allocator_delete", "_ZdlPv", "_ZdlPvSt11align_val_t")
PROBE("allocator_delete_array", "_ZdaPv", "_ZdaPvSt11align_val_t")

// base_core: Engine code runs on host threads and prefers the host's task runners and feature state, but can fall back to its own.
// required = false
PROBE("base_commandline", "_ZN4base11CommandLine17ForCurrentProcessEv")
PROBE("base_pathservice_get", "_ZN4base11PathService3GetEiPNS_8FilePathE")
PROBE("base_featurelist_is_enabled", "_ZNK4base11FeatureList9IsEnabledERKNS_7FeatureE")
PROBE("base_sequenced_task_runner", "_ZN4base25SequencedTaskRunnerHandle3GetEv", "_ZN4base22ThreadTaskRunnerHandle3GetEv")

// content_browser: Profile and WebContents grafting. Absent symbols are recorded as gaps.
// required = false
PROBE("content_web_contents_from_java", "_ZN7content11WebContents19FromJavaWebContentsERKN4base7android7JavaRefIPvEE")
PROBE("content_render_process_host_count", "_ZN7content17RenderProcessHost25GetProcessCountForTestingEv")

// extensions: Present only in an engine-carrying host; absent in official Chrome. Absence drives the 'engine must supply them' path.
// required = false
PROBE("extensions_registry_get", "_ZN10extensions17ExtensionRegistry3GetEPN7content14BrowserContextE")
PROBE("extensions_system_get", "_ZN10extensions15ExtensionSystem3GetEPN7content14BrowserContextE")
PROBE("extensions_action_manager_get", "_ZN10extensions22ExtensionActionManager3GetEPN7content14BrowserContextE")
