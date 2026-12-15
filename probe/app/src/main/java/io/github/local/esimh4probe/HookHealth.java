package io.github.local.esimh4probe;

import android.os.Bundle;
import android.util.Log;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Records which hooks of this process were installed, so the troubleshooting page can name the
 * one that no longer fits the ROM or the LPA. Results travel over the control IPC of each process.
 */
final class HookHealth {
    private static final String TAG = "EsimH4Compat";
    private static final String KEY_NAMES = "hook_names";
    private static final String KEY_ERRORS = "hook_errors";

    private static final Map<String, String> RESULTS = new LinkedHashMap<>();

    interface Step {
        void run() throws Exception;
    }

    /** One hook as the app shows it; {@link #error} is empty when it is installed. */
    static final class Result {
        final String name;
        final String error;

        Result(String name, String error) {
            this.name = name;
            this.error = error;
        }
    }

    private HookHealth() {}

    /** A hook the bridge cannot work without: a failure stops the setup of this process. */
    static void required(String name, Step step) throws Exception {
        try {
            step.run();
            record(name, "");
        } catch (Exception | LinkageError e) {
            record(name, describe(e));
            throw e;
        }
    }

    /** A hook for one feature: a failure is recorded and the setup goes on. */
    static void optional(String name, Step step) {
        try {
            step.run();
            record(name, "");
        } catch (Throwable t) {
            record(name, describe(t));
            Log.w(TAG, "hook skipped: " + name + ": " + describe(t));
        }
    }

    private static synchronized void record(String name, String error) {
        RESULTS.put(name, error);
    }

    private static String describe(Throwable t) {
        String message = t.getMessage();
        return t.getClass().getSimpleName() + (message == null || message.isEmpty() ? "" : ": " + message);
    }

    static synchronized void writeTo(Bundle out) {
        out.putStringArray(KEY_NAMES, RESULTS.keySet().toArray(new String[0]));
        out.putStringArray(KEY_ERRORS, RESULTS.values().toArray(new String[0]));
    }

    /** Empty when the process did not answer or runs an older module build. */
    static List<Result> readFrom(Bundle in) {
        List<Result> out = new ArrayList<>();
        if (in == null) return out;
        String[] names = in.getStringArray(KEY_NAMES);
        String[] errors = in.getStringArray(KEY_ERRORS);
        if (names == null || errors == null || names.length != errors.length) return out;
        for (int i = 0; i < names.length; i++) out.add(new Result(names[i], errors[i]));
        return out;
    }
}
