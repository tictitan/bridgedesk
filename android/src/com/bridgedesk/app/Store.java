package com.bridgedesk.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import java.security.SecureRandom;

/** Persistent connection settings and this device's identity. */
public class Store {
    private final SharedPreferences sp;

    public Store(Context c) { sp = c.getSharedPreferences("bridgedesk", Context.MODE_PRIVATE); }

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
