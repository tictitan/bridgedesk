package com.bridgedesk.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import java.security.SecureRandom;

/** Persistent connection settings and this device's identity. */
public class Store {
    private final SharedPreferences sp;
    private final Context app;

    public Store(Context c) { app = c.getApplicationContext(); sp = c.getSharedPreferences("bridgedesk", Context.MODE_PRIVATE); }

    // ---- brain: Claude (API key) and/or the offline on-device model ----
    /** "auto" (Claude, then Gemini, when online + key; else offline), "claude", "gemini", or "offline". */
    public String brain() { return sp.getString("brain", "auto"); }
    public void setBrain(String b) { sp.edit().putString("brain", b).apply(); }
    public String offlineModel() { return sp.getString("offlineModel", ""); }
    public void setOfflineModel(String id) { sp.edit().putString("offlineModel", id).apply(); }
    /** Can Aria think on this phone at all — an API key, or a downloaded offline model? */
    public boolean canThink() {
        String b = brain();
        if ("offline".equals(b)) return LocalLlm.ready(app, this);
        if ("claude".equals(b)) return hasApiKey();
        if ("gemini".equals(b)) return hasGeminiKey();
        return hasApiKey() || hasGeminiKey() || LocalLlm.ready(app, this);
    }

    public String host() { return sp.getString("host", ""); }
    public int port() { return sp.getInt("port", 47810); }
    public String key() { return sp.getString("key", ""); }
    public String fingerprint() { return sp.getString("fp", ""); }
    public boolean agentEnabled() { return sp.getBoolean("agent", false); }
    public boolean allowControl() { return sp.getBoolean("allowControl", true); }
    public boolean allowFiles() { return sp.getBoolean("allowFiles", true); }
    public boolean allowShell() { return sp.getBoolean("allowShell", true); }
    public boolean allowNotifications() { return sp.getBoolean("allowNotifications", true); }
    public boolean allowPhone() { return sp.getBoolean("allowPhone", true); }
    public boolean allowClipSync() { return sp.getBoolean("allowClipSync", true); }

    public void setConnection(String host, int port, String key, String fp) {
        sp.edit().putString("host", host).putString("key", key).putInt("port", port).putString("fp", fp).apply();
    }
    // ---- Cloudflare relay: reach the PC from anywhere (no fixed IP); filled from the pairing link ----
    public String relayHost() { return sp.getString("relayHost", ""); }
    public String relayId() { return sp.getString("relayId", ""); }
    public String relayJoin() { return sp.getString("relayJoin", ""); }
    /** A relay route needs the pinned fingerprint too: through the internet we never trust an unpinned cert. */
    public boolean hasRelay() { return !relayHost().isEmpty() && !relayId().isEmpty() && !relayJoin().isEmpty() && !fingerprint().isEmpty(); }
    public void setRelay(String host, String id, String join) {
        sp.edit().putString("relayHost", host == null ? "" : host.trim()).putString("relayId", id == null ? "" : id.trim())
                 .putString("relayJoin", join == null ? "" : join.trim()).apply();
    }

    public void setAgentEnabled(boolean v) { sp.edit().putBoolean("agent", v).apply(); }
    public void setAllow(String which, boolean v) { sp.edit().putBoolean(which, v).apply(); }

    // ---- Google sign-in (optional; needed when the hub requires it, e.g. over the internet) ----
    public String gClientId() { return sp.getString("gClientId", ""); }
    public String gClientSecret() { return sp.getString("gClientSecret", ""); }
    public String gRefreshToken() { return sp.getString("gRefresh", ""); }
    public String gIdToken() { return sp.getString("gIdToken", ""); }
    public long gIdExpMs() { return sp.getLong("gIdExp", 0); }
    public String gEmail() { return sp.getString("gEmail", ""); }
    public boolean googleConfigured() { return !gClientId().isEmpty() && !gRefreshToken().isEmpty(); }

    public void setGoogleClient(String id, String secret) {
        sp.edit().putString("gClientId", id == null ? "" : id.trim())
                 .putString("gClientSecret", secret == null ? "" : secret.trim()).apply();
    }
    public void setGoogleTokens(String refresh, String idToken, long idExpMs, String email) {
        android.content.SharedPreferences.Editor e = sp.edit();
        if (refresh != null && !refresh.isEmpty()) e.putString("gRefresh", refresh);
        e.putString("gIdToken", idToken == null ? "" : idToken)
         .putLong("gIdExp", idExpMs)
         .putString("gEmail", email == null ? "" : email).apply();
    }
    public void clearGoogle() {
        sp.edit().remove("gRefresh").remove("gIdToken").remove("gIdExp").remove("gEmail").apply();
    }

    // ---- Gmail connection for Standalone (on-device email search/read/send) ----
    public String gmailRefresh() { return sp.getString("gmRefresh", ""); }
    public boolean hasGmail() { return !gmailRefresh().isEmpty(); }
    public void setGmailRefresh(String r) { sp.edit().putString("gmRefresh", r == null ? "" : r).apply(); }
    public String gmailAccess() { return sp.getString("gmAccess", ""); }
    public long gmailAccessExp() { return sp.getLong("gmAccessExp", 0); }
    public void setGmailAccess(String tok, long expMs) { sp.edit().putString("gmAccess", tok == null ? "" : tok).putLong("gmAccessExp", expMs).apply(); }
    public void clearGmail() { sp.edit().remove("gmRefresh").remove("gmAccess").remove("gmAccessExp").apply(); }

    // ---- Aria's memory: facts, promises, things to remember (on this phone) ----
    public org.json.JSONArray memories() {
        try { return new org.json.JSONArray(sp.getString("memory", "[]")); } catch (Exception e) { return new org.json.JSONArray(); }
    }
    public void addMemory(String text) {
        if (text == null || text.trim().isEmpty()) return;
        try {
            org.json.JSONArray a = memories();
            a.put(new org.json.JSONObject().put("t", System.currentTimeMillis()).put("text", text.trim()));
            while (a.length() > 200) a.remove(0);
            sp.edit().putString("memory", a.toString()).apply();
        } catch (Exception ignored) {}
    }
    /** The most recent `max` memories as bullet lines, oldest first — for the agent's system prompt. */
    public String memoriesText(int max) {
        org.json.JSONArray a = memories();
        StringBuilder sb = new StringBuilder();
        for (int i = Math.max(0, a.length() - max); i < a.length(); i++) {
            org.json.JSONObject e = a.optJSONObject(i);
            if (e != null) sb.append("- ").append(e.optString("text")).append("\n");
        }
        return sb.toString();
    }
    public void clearMemory() { sp.edit().remove("memory").apply(); }

    // ---- Watch link: secret the paired watch presents to the phone's local link server ----
    public String watchToken() {
        String t = sp.getString("watchToken", "");
        if (t.isEmpty()) {
            String abc = "abcdefghijkmnpqrstuvwxyz23456789";
            SecureRandom r = new SecureRandom();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 24; i++) sb.append(abc.charAt(r.nextInt(abc.length())));
            t = sb.toString();
            sp.edit().putString("watchToken", t).apply();
        }
        return t;
    }
    public void rotateWatchToken() { sp.edit().remove("watchToken").apply(); }

    /** Per-install secret carried by Aria's own shortcuts/tile, so other apps can't trigger them. */
    public String shortcutSecret() {
        String s = sp.getString("scSecret", "");
        if (s.isEmpty()) {
            byte[] b = new byte[12]; new SecureRandom().nextBytes(b);
            StringBuilder sb = new StringBuilder();
            for (byte x : b) sb.append(String.format("%02x", x));
            s = sb.toString();
            sp.edit().putString("scSecret", s).apply();
        }
        return s;
    }

    // ---- work profile (opt-in) and the personal profile Aria knows you by ----
    public boolean allowWork() { return sp.getBoolean("allowWork", false); }
    public void setAllowWork(boolean v) { sp.edit().putBoolean("allowWork", v).apply(); }
    /** Keep work content on the phone: only the offline brain may see it (default). */
    public boolean workOnDevice() { return sp.getBoolean("workOnDevice", true); }
    public void setWorkOnDevice(boolean v) { sp.edit().putBoolean("workOnDevice", v).apply(); }
    /** Free text the user writes about themselves (name, job, family, routines, how they like answers). */
    public String aboutMe() { return sp.getString("aboutMe", ""); }
    public void setAboutMe(String s) { sp.edit().putString("aboutMe", s == null ? "" : s.trim()).apply(); }

    public boolean listenConsent() { return sp.getBoolean("listenConsent", false); }
    public void setListenConsent(boolean v) { sp.edit().putBoolean("listenConsent", v).apply(); }

    // ---- Standalone on-device assistant (direct Anthropic API) ----
    /** Store the Anthropic API key encrypted via the Android Keystore (ciphertext only). */
    public void setApiKey(String plain) {
        try {
            if (plain == null || plain.isEmpty()) { sp.edit().remove("anthEnc").apply(); return; }
            sp.edit().putString("anthEnc", SecureKey.encrypt(plain.trim())).apply();
        } catch (Exception ignored) {}
    }
    public String apiKey() { return SecureKey.decrypt(sp.getString("anthEnc", "")); }
    public boolean hasApiKey() { return !sp.getString("anthEnc", "").isEmpty(); }
    // ---- Gemini (Google AI Studio key, also Keystore-encrypted) ----
    public void setGeminiKey(String plain) {
        try {
            if (plain == null || plain.isEmpty()) { sp.edit().remove("gemEnc").apply(); return; }
            sp.edit().putString("gemEnc", SecureKey.encrypt(plain.trim())).apply();
        } catch (Exception ignored) {}
    }
    public String geminiKey() { return SecureKey.decrypt(sp.getString("gemEnc", "")); }
    public boolean hasGeminiKey() { return !sp.getString("gemEnc", "").isEmpty(); }
    public String geminiModel() { return sp.getString("gemModel", "gemini-flash-latest"); }
    public void setGeminiModel(String m) { sp.edit().putString("gemModel", m).apply(); }

    public String model() { return sp.getString("anthModel", "claude-sonnet-5-5"); }
    public void setModel(String m) { sp.edit().putString("anthModel", m).apply(); }
    /** "auto" | "standalone" | "connected" */
    public String mode() { return sp.getString("asstMode", "auto"); }
    public void setMode(String m) { sp.edit().putString("asstMode", m).apply(); }

    public String deviceId() {
        String id = sp.getString("deviceId", null);
        if (id == null) {
            byte[] b = new byte[6];
            new SecureRandom().nextBytes(b);
            StringBuilder sb = new StringBuilder("and-");
            for (byte x : b) sb.append(String.format("%02x", x));
            id = sb.toString();
            sp.edit().putString("deviceId", id).apply();
        }
        return id;
    }

    public String deviceName() {
        String n = sp.getString("name", null);
        if (n == null || n.isEmpty()) {
            n = Build.MODEL != null ? Build.MODEL : "Android phone";
        }
        return n;
    }
    public void setDeviceName(String n) { sp.edit().putString("name", n).apply(); }
}
