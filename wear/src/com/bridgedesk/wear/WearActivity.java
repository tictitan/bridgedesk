package com.bridgedesk.wear;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.speech.RecognizerIntent;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.bridgedesk.app.AiClient;
import com.bridgedesk.app.Store;

import org.json.JSONArray;

import java.util.ArrayList;

/**
 * Aria on a Galaxy Watch (Wear OS). Tap the mic, speak, and Aria answers on the wrist.
 *  - Connected: relays to the PC hub's full Aria (every helper; changes come back as Allow/Deny here).
 *  - Standalone: calls Claude directly with the watch's own API key (web search + memory).
 * Auto picks Connected when a hub is paired, else Standalone.
 */
public class WearActivity extends Activity {
    private static final int REQ_SPEECH = 21;

    private Store store;
    private android.content.SharedPreferences wp; // watch-only prefs (phone link)
    private AiClient hub;            // PC path
    private PhoneLink phone;         // Phone path
    private final WearAgent agent = new WearAgent(); // Watch (standalone) path

    private ScrollView scroll;
    private TextView status, reply, activity;
    private LinearLayout approvalBox, typeRow;
    private Button mic;
    private boolean busy;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        store = new Store(this);
        wp = getSharedPreferences("aria_watch", MODE_PRIVATE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (!configured()) showSettings(); else showMain();
    }

    @Override protected void onDestroy() {
        if (hub != null) hub.close();
        super.onDestroy();
    }

    private boolean phonePaired() { return !wp.getString("phoneHost", "").isEmpty(); }
    private boolean configured() { return phonePaired() || !store.host().isEmpty() || store.hasApiKey(); }

    /** Which brain answers: "phone" (phone's Aria), "hub" (PC's Aria) or "watch" (Claude direct). */
    private String brain() {
        String m = store.mode();
        if ("phone".equals(m)) return "phone";
        if ("connected".equals(m)) return "hub";
        if ("standalone".equals(m)) return "watch";
        if (phonePaired()) return "phone";          // auto: phone first,
        if (!store.host().isEmpty()) return "hub";  // then the PC,
        return "watch";                             // then the watch itself
    }

    // ---------------- main screen ----------------
    private void showMain() {
        LinearLayout col = column();

        status = small(modeLabel());
        col.addView(status);

        mic = new Button(this);
        mic.setText("🎤");
        mic.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        mic.setAllCaps(false);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(0xFF2D6FD6);
        mic.setBackground(circle);
        LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(dp(76), dp(76));
        mp.gravity = Gravity.CENTER_HORIZONTAL; mp.topMargin = dp(6); mp.bottomMargin = dp(6);
        mic.setLayoutParams(mp);
        mic.setOnClickListener(v -> { if (busy) cancel(); else listen(); });
        col.addView(mic);

        activity = small("");
        activity.setVisibility(View.GONE);
        col.addView(activity);

        reply = new TextView(this);
        reply.setText("Tap the mic and ask anything.");
        reply.setTextColor(0xFFE6EDF3);
        reply.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        reply.setGravity(Gravity.CENTER_HORIZONTAL);
        reply.setPadding(0, dp(4), 0, dp(4));
        col.addView(reply);

        approvalBox = column();
        approvalBox.setVisibility(View.GONE);
        col.addView(approvalBox);

        // typed fallback (keyboard / Samsung's "type on phone")
        typeRow = column();
        typeRow.setVisibility(View.GONE);
        final EditText input = new EditText(this);
        input.setHint("Type to Aria…");
        input.setTextColor(0xFFE6EDF3);
        input.setHintTextColor(0xFF6B7684);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        typeRow.addView(input);
        typeRow.addView(pill("Send", v -> {
            String t = input.getText().toString().trim();
            if (!t.isEmpty()) { input.setText(""); typeRow.setVisibility(View.GONE); ask(t); }
        }));
        col.addView(typeRow);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_HORIZONTAL);
        row.addView(pill("⌨", v -> typeRow.setVisibility(typeRow.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE)));
        row.addView(pill("☀", v -> ask("Brief my day in two short sentences: what's important today?")));
        row.addView(pill("⚙", v -> showSettings()));
        col.addView(row);

        setRoot(col);
    }

    private String modeLabel() {
        switch (brain()) {
            case "phone": return "Aria · via your phone";
            case "hub": return "Aria · via your PC";
            default: return "Aria · on watch";
        }
    }

    private void listen() {
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PROMPT, "Ask Aria");
        try {
            startActivityForResult(i, REQ_SPEECH);
        } catch (ActivityNotFoundException e) {
            toast("No voice input on this watch — type instead");
            typeRow.setVisibility(View.VISIBLE);
        }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_SPEECH || res != RESULT_OK || data == null) return;
        ArrayList<String> r = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
        if (r != null && !r.isEmpty() && !r.get(0).trim().isEmpty()) ask(r.get(0).trim());
    }

    private void ask(String prompt) {
        if (busy) return;
        setBusy(true);
        reply.setText("“" + prompt + "”\n…");
        approvalBox.setVisibility(View.GONE);
        String b = brain();
        if ("phone".equals(b)) {
            if (!phonePaired()) { done("Paste the phone link in ⚙ first."); return; }
            if (phone == null) phone = new PhoneLink(wp.getString("phoneHost", ""), wp.getInt("phonePort", 47820), wp.getString("phoneToken", ""));
            phone.ask(prompt, new PhoneLink.Listener() {
                public void onDelta(String t) { runOnUiThread(() -> show(t)); }
                public void onTool(String n) { runOnUiThread(() -> working(n)); }
                public void onApproval(String id, String tool, String in) {
                    runOnUiThread(() -> approval(tool, in, allow -> phone.approve(id, allow)));
                }
                public void onDone(String t) { runOnUiThread(() -> done(t)); }
                public void onError(String m) { runOnUiThread(() -> done("⚠ " + m)); }
            });
        } else if ("hub".equals(b)) {
            if (store.host().isEmpty()) { done("Pair a PC in ⚙ first, or switch to On watch."); return; }
            if (hub == null) hub = new AiClient(store, new HubListener());
            hub.ask(prompt, false, null); // changes come back as Allow/Deny cards
        } else {
            if (!store.hasApiKey()) { done("Add an Anthropic API key in ⚙ to use Aria on the watch."); return; }
            agent.ask(store, prompt, new WearAgent.Listener() {
                public void onDelta(String t) { runOnUiThread(() -> show(t)); }
                public void onTool(String n) { runOnUiThread(() -> working(n)); }
                public void onDone(String t) { runOnUiThread(() -> done(t)); }
                public void onError(String m) { runOnUiThread(() -> done("⚠ " + m)); }
            });
        }
    }

    private void cancel() {
        if (hub != null) hub.cancel();
        if (phone != null) phone.cancel();
        done("Stopped.");
    }

    // ---------------- streaming UI ----------------
    private void show(String text) {
        if (text == null || text.isEmpty()) return;
        reply.setText(text);
        scrollTop();
    }
    private void working(String tool) {
        activity.setVisibility(View.VISIBLE);
        activity.setText("⚙ " + friendly(tool));
    }
    private void done(String text) {
        setBusy(false);
        activity.setVisibility(View.GONE);
        if (text != null && !text.isEmpty()) reply.setText(text);
        scrollTop();
    }
    private void setBusy(boolean b) {
        busy = b;
        if (mic != null) mic.setText(b ? "■" : "🎤");
    }
    private String friendly(String tool) {
        if (tool == null) return "working";
        switch (tool) {
            case "web_search": return "Searching the web";
            case "remember": return "Remembering";
            case "recall": return "Checking memory";
            case "email_list": case "email_search": return "Checking email";
            case "bridge_list_devices": return "Checking your devices";
            default: return tool.replace('_', ' ');
        }
    }

    interface Decision { void decide(boolean allow); }

    private void approval(String tool, String inputJson, final Decision d) {
        approvalBox.removeAllViews();
        approvalBox.setVisibility(View.VISIBLE);
        TextView q = small("Allow " + friendly(tool) + "?");
        q.setTextColor(0xFFF0883E);
        approvalBox.addView(q);
        if (inputJson != null && !inputJson.isEmpty() && !inputJson.equals("{}")) {
            approvalBox.addView(small(inputJson.length() > 140 ? inputJson.substring(0, 140) + "…" : inputJson));
        }
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_HORIZONTAL);
        row.addView(pill("Allow", v -> { d.decide(true); approvalBox.setVisibility(View.GONE); working("approved"); }));
        row.addView(pill("Deny", v -> { d.decide(false); approvalBox.setVisibility(View.GONE); }));
        approvalBox.addView(row);
        scrollTop();
    }

    /** Connected: events from the PC hub's Aria. */
    private class HubListener implements AiClient.Listener {
        public void onDelta(String t) { runOnUiThread(() -> show(t)); }
        public void onTool(String n) { runOnUiThread(() -> working(n)); }
        public void onToolResult(String d, String t) { }
        public void onApproval(String id, String tool, String in) { runOnUiThread(() -> approval(tool, in, allow -> hub.approve(id, allow))); }
        public void onDone(String s, String t) { runOnUiThread(() -> done(t == null || t.isEmpty() ? null : t)); }
        public void onError(String m) { runOnUiThread(() -> done("⚠ " + m)); }
        public void onStatus(String s) { runOnUiThread(() -> { if (status != null) status.setText(modeLabel() + " · " + s); }); }
        public void onFleetStart(String d) { }
        public void onFleetDelta(String d, String t) { }
        public void onFleetTool(String d, String n) { }
        public void onFleetDeviceDone(String d, boolean ok, String t, String e) { }
        public void onFleetDone(JSONArray devices) { }
    }

    // ---------------- settings ----------------
    private void showSettings() {
        LinearLayout col = column();
        col.addView(title("Aria setup"));

        col.addView(small("Mode"));
        String[][] all = {{"auto", "Auto"}, {"phone", "Phone"}, {"connected", "PC"}, {"standalone", "Watch"}};
        for (int r = 0; r < 2; r++) { // two rows of two — fits the round screen
            LinearLayout modes = new LinearLayout(this);
            modes.setOrientation(LinearLayout.HORIZONTAL);
            modes.setGravity(Gravity.CENTER_HORIZONTAL);
            for (int k = r * 2; k < r * 2 + 2; k++) {
                final String[] m = all[k];
                Button bt = pill(m[1], v -> { store.setMode(m[0]); showSettings(); });
                if (m[0].equals(store.mode())) bt.setBackgroundColor(0xFF2D6FD6);
                modes.addView(bt);
            }
            col.addView(modes);
        }

        col.addView(small(phonePaired() ? "Phone: " + wp.getString("phoneHost", "") : "Phone: not paired"));
        final EditText phoneLink = field("Paste aria:// phone link");
        col.addView(phoneLink);

        col.addView(small(store.host().isEmpty() ? "PC hub: not paired" : "PC hub: " + store.host()));
        final EditText link = field("Paste bd:// pairing link");
        col.addView(link);

        col.addView(small(store.hasApiKey() ? "Claude key: set ✓" : "Claude key: not set"));
        final EditText key = field("Anthropic API key");
        key.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        col.addView(key);

        col.addView(small("Model (watch)"));
        LinearLayout models = new LinearLayout(this);
        models.setOrientation(LinearLayout.HORIZONTAL);
        models.setGravity(Gravity.CENTER_HORIZONTAL);
        for (final String[] m : new String[][]{{"claude-haiku-5-5", "Haiku"}, {"claude-sonnet-5-5", "Sonnet"}}) {
            Button bt = pill(m[1], v -> { store.setModel(m[0]); showSettings(); });
            if (m[0].equals(store.model())) bt.setBackgroundColor(0xFF2D6FD6);
            models.addView(bt);
        }
        col.addView(models);

        col.addView(pill("Save", v -> {
            String pl = phoneLink.getText().toString().trim();
            if (!pl.isEmpty() && !pairPhone(pl)) { toast("That isn't an aria:// phone link"); return; }
            String l = link.getText().toString().trim();
            if (!l.isEmpty() && !pair(l)) { toast("That isn't a bd:// link"); return; }
            String k = key.getText().toString().trim();
            if (!k.isEmpty()) store.setApiKey(k);
            if (hub != null) { hub.close(); hub = null; }
            phone = null; // re-create with the new link
            if (!configured()) { toast("Pair a PC or add a key"); return; }
            showMain();
        }));
        if (configured()) col.addView(pill("Back", v -> showMain()));
        setRoot(col);
    }

    /** Parse aria://ip:47820?t=token — the link the phone app shows under ⚙ → Watch link. */
    private boolean pairPhone(String s) {
        if (!s.startsWith("aria://")) return false;
        try {
            Uri u = Uri.parse(s.replaceFirst("aria://", "http://"));
            String t = u.getQueryParameter("t");
            if (u.getHost() == null || t == null || t.isEmpty()) return false;
            wp.edit().putString("phoneHost", u.getHost())
                    .putInt("phonePort", u.getPort() > 0 ? u.getPort() : 47820)
                    .putString("phoneToken", t).apply();
            return true;
        } catch (Exception e) { return false; }
    }

    /** Parse bd://host:port?key=..&fp=.. (the same pairing link the phone uses). */
    private boolean pair(String s) {
        if (!s.startsWith("bd://")) return false;
        try {
            Uri u = Uri.parse(s.replaceFirst("bd://", "http://"));
            if (u.getHost() == null) return false;
            String k = u.getQueryParameter("key"), fp = u.getQueryParameter("fp");
            store.setConnection(u.getHost(), u.getPort() > 0 ? u.getPort() : 47810, k == null ? "" : k, fp == null ? "" : fp);
            return true;
        } catch (Exception e) { return false; }
    }

    // ---------------- tiny UI kit (round-screen friendly) ----------------
    private void setRoot(LinearLayout content) {
        scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xFF0D1117);
        scroll.setFillViewport(true);
        // generous side/top padding keeps content inside the round display
        int pad = (int) (getResources().getDisplayMetrics().widthPixels * 0.12f);
        content.setPadding(pad, dp(18), pad, dp(30));
        scroll.addView(content);
        setContentView(scroll);
        scroll.requestFocus(); // lets the Galaxy Watch rotating bezel scroll
    }
    private void scrollTop() { if (scroll != null) scroll.post(() -> scroll.smoothScrollTo(0, 0)); }
    private LinearLayout column() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setGravity(Gravity.CENTER_HORIZONTAL);
        return l;
    }
    private TextView title(String t) {
        TextView v = new TextView(this); v.setText(t); v.setTextColor(0xFFE6EDF3);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17); v.setGravity(Gravity.CENTER_HORIZONTAL);
        v.setPadding(0, 0, 0, dp(4)); return v;
    }
    private TextView small(String t) {
        TextView v = new TextView(this); v.setText(t); v.setTextColor(0xFF8B98A9);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12); v.setGravity(Gravity.CENTER_HORIZONTAL);
        v.setPadding(0, dp(2), 0, dp(2)); return v;
    }
    private EditText field(String hint) {
        EditText e = new EditText(this); e.setHint(hint); e.setTextColor(0xFFE6EDF3);
        e.setHintTextColor(0xFF6B7684); e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        return e;
    }
    private Button pill(String t, View.OnClickListener l) {
        Button b = new Button(this); b.setText(t); b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13); b.setTextColor(0xFFE6EDF3);
        b.setBackgroundColor(0xFF1C2230); b.setPadding(dp(10), dp(4), dp(10), dp(4));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.setMargins(dp(3), dp(3), dp(3), dp(3)); b.setLayoutParams(lp);
        b.setOnClickListener(l); return b;
    }
    private int dp(int d) { return (int) (d * getResources().getDisplayMetrics().density); }
    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }
}
