package io.github.local.esimh4probe;

import android.app.Activity;

/** Exports the module logs: the hidden gesture of the About page and the troubleshooting page. */
final class AboutLogExport {
    private final Activity activity;
    private final HiddenEntryGesture gesture = new HiddenEntryGesture();
    private boolean exporting;

    AboutLogExport(Activity activity) {
        this.activity = activity;
    }

    void onHeaderTap() {
        if (exporting) return;
        if (!gesture.tap(activity, R.string.export_taps_remaining, R.string.export_started)) return;
        run();
    }

    /** Exports at once and says where the file is. Call on the UI thread. */
    void export() {
        if (exporting) return;
        android.widget.Toast.makeText(activity, R.string.export_started, android.widget.Toast.LENGTH_SHORT).show();
        run();
    }

    private void run() {
        exporting = true;
        android.content.Context context = activity.getApplicationContext();
        new Thread(() -> {
            String message;
            try {
                message = context.getString(R.string.export_saved, ModuleLogExporter.export(context));
            } catch (Exception e) {
                message = context.getString(R.string.export_failed, e.getMessage());
            }
            String result = message;
            activity.runOnUiThread(() -> {
                exporting = false;
                android.widget.Toast.makeText(context, result, android.widget.Toast.LENGTH_LONG).show();
            });
        }, "EsimH4-LogExport").start();
    }
}
