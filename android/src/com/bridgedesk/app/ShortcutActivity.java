package com.bridgedesk.app;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.widget.Toast;

/**
 * Invisible trampoline for Aria's home-screen shortcuts and the Quick Settings tile.
 * Starting listening needs the per-install secret, so other apps can't switch the mic on.
 * If listening hasn't been set up yet (consent / mic permission), it opens Aria to do that.
 */
public class ShortcutActivity extends Activity {
    public static final String TOGGLE_LISTEN = "com.bridgedesk.app.TOGGLE_LISTEN";
    public static final String ASK = "com.bridgedesk.app.ASK";
    public static final String BRIEF = "com.bridgedesk.app.BRIEF";
    public static final String EXTRA_KEY = "k";

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Intent in = getIntent();
        Store st = new Store(this);
        String action = in == null ? null : in.getAction();
        boolean trusted = in != null && st.shortcutSecret().equals(in.getStringExtra(EXTRA_KEY));

        if (TOGGLE_LISTEN.equals(action)) {
            if (ListenService.running) {
                ListenService.stop(this);
                Toast.makeText(this, "Listening stopped — notes saved", Toast.LENGTH_SHORT).show();
            } else if (trusted && st.listenConsent()
                    && checkSelfPermission("android.permission.RECORD_AUDIO") == PackageManager.PERMISSION_GRANTED) {
                ListenService.start(this);
                Toast.makeText(this, "🎙 Aria is listening", Toast.LENGTH_SHORT).show();
            } else if (trusted) {
                open(MainActivity.ACTION_START_LISTEN, st); // first-time consent + mic permission
            }
        } else if (ASK.equals(action) || BRIEF.equals(action)) {
            open(action, st);
        }
        finish();
    }

    private void open(String action, Store st) {
        startActivity(new Intent(this, MainActivity.class).setAction(action)
                .putExtra(EXTRA_KEY, st.shortcutSecret()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    /** Intent for one of Aria's own shortcuts, signed with the per-install secret. */
    static Intent shortcut(Context c, String action) {
        return new Intent(c, ShortcutActivity.class).setAction(action)
                .putExtra(EXTRA_KEY, new Store(c).shortcutSecret());
    }
}
