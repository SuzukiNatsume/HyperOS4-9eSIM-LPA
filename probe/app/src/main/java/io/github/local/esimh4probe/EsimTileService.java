package io.github.local.esimh4probe;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.widget.Toast;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Quick Settings tile for the system eSIM switch of SIM2. Needs no root. */
public final class EsimTileService extends TileService {
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "EsimH4-Tile");
        t.setDaemon(true);
        return t;
    });

    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean listening;

    @Override
    public void onStartListening() {
        listening = true;
        WORKER.execute(this::readState);
    }

    @Override
    public void onStopListening() {
        listening = false;
    }

    @Override
    public void onClick() {
        if (isLocked()) {
            unlockAndRun(this::toggle);
        } else {
            toggle();
        }
    }

    private void toggle() {
        Tile tile = getQsTile();
        if (tile == null || tile.getState() == Tile.STATE_UNAVAILABLE) return;
        boolean enable = tile.getState() != Tile.STATE_ACTIVE;
        WORKER.execute(() -> {
            Bundle extras = new Bundle();
            extras.putBoolean("enabled", enable);
            Bundle result = ProbeInspector.callPhoneCtrl(this, "set_esim_state", extras);
            if (result == null || !result.getBoolean("ok", false)) {
                main.post(() -> Toast.makeText(
                        getApplicationContext(), R.string.snack_esim_toggle_failed, Toast.LENGTH_LONG).show());
            }
            readState();
        });
    }

    private void readState() {
        Bundle status = ProbeInspector.callPhoneCtrl(this, "status", null);
        int state;
        int text;
        if (status == null || !status.getBoolean("module_active", false) || status.getInt("card_type", -1) != 1) {
            state = Tile.STATE_UNAVAILABLE;
            text = R.string.qs_unavailable;
        } else if (status.getInt("esim_switch", 0) == 1) {
            state = Tile.STATE_ACTIVE;
            text = R.string.row_master_on;
        } else {
            state = Tile.STATE_INACTIVE;
            text = R.string.row_master_off;
        }
        main.post(() -> {
            Tile tile = getQsTile();
            if (!listening || tile == null) return;
            tile.setState(state);
            tile.setSubtitle(getString(text));
            tile.updateTile();
        });
    }
}
