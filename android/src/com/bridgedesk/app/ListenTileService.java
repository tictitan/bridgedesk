package com.bridgedesk.app;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * Quick Settings tile "Aria listen": one tap from the notification shade starts/stops listening
 * mode. The tile shows active while Aria is listening.
 */
public class ListenTileService extends TileService {

    @Override public void onStartListening() { refresh(); }

    @Override public void onClick() {
        Intent i = ShortcutActivity.shortcut(this, ShortcutActivity.TOGGLE_LISTEN).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 3, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        } else {
            startActivityAndCollapse(i);
        }
    }

    private void refresh() {
        Tile t = getQsTile();
        if (t == null) return;
        t.setState(ListenService.running ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        t.setLabel("Aria listen");
        if (Build.VERSION.SDK_INT >= 29) t.setSubtitle(ListenService.running ? "Listening" : "Off");
        t.updateTile();
    }

    /** Ask the system to re-query the tile (call when listening starts/stops). */
    static void ping(Context c) {
        try { requestListeningState(c, new ComponentName(c, ListenTileService.class)); } catch (Exception ignored) {}
    }
}
