package dev.cem.smoke;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;

/**
 * Smoke activity: dlopens the engine, runs the C ABI assertions, and exits the
 * process with a status that reflects them.
 *
 * <p>The exit code is the point. A harness that only prints can report "PASS"
 * next to a missing export; {@code finish()} always returns 0 to the shell, so
 * the result has to be published as a process exit code (or a crash) for
 * {@code am instrument}-style automation and for a human reading logcat to see
 * an unambiguous outcome.
 */
public final class EngineSmoke extends Activity {
    private static final String TAG = "CEM-SMOKE";

    static {
        System.loadLibrary("engine_smoke");
    }

    private static native String probe(String nativeLibraryDir, String filesDir);

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        String result;
        try {
            // Paths are read from the live process rather than hardcoded in C.
            // The old harness assumed /data/user/0/<pkg>/lib/<abi>/, which is
            // not where nativeLibraryDir points on modern Android; the copy
            // step then "skipped" and the W^X check never ran.
            result = probe(getApplicationInfo().nativeLibraryDir,
                    getFilesDir().getAbsolutePath());
            Log.i(TAG, "probe=" + result);
        } catch (Throwable t) {
            Log.e(TAG, "probe threw", t);
            result = "THREW " + t;
        }
        boolean passed = "PASS".equals(result);
        Log.i(TAG, "CEM-SMOKE RESULT: " + (passed ? "PASS" : "FAIL") + " (" + result + ")");
        finish();
        if (!passed) {
            // Kill the process with a non-zero status so a scripted run sees
            // the failure. System.exit in an Activity is acceptable here: this
            // APK exists only to run this check.
            System.exit(1);
        }
    }
}
