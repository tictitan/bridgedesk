package com.bridgedesk.wear;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;

/**
 * Talks to the phone app's Watch link (WatchLinkService, port 47820) over the local network, so
 * the watch can use the phone's full on-device Aria — tools, memory, Gmail — without a PC.
 * POST /ask starts a turn; GET /poll long-polls for streamed events; POST /approve answers the
 * Allow/Deny cards shown on the watch. Every call carries the pairing token.
 */
class PhoneLink {
    interface Listener {
        void onDelta(String text);
        void onTool(String name);
        void onApproval(String id, String tool, String input);
        void onDone(String text);
        void onError(String message);
    }

    private final String base, token;
    private volatile String job = "";
    private volatile boolean cancelled;

    PhoneLink(String host, int port, String token) {
        this.base = "http://" + host + ":" + port;
        this.token = token;
    }

    void ask(final String prompt, final Listener cb) {
        cancelled = false;
        new Thread(() -> {
            try {
                JSONObject r = http("POST", "/ask", new JSONObject().put("prompt", prompt));
                if (!r.has("job")) { cb.onError(r.optString("error", "phone refused the request")); return; }
                job = r.optString("job");
                int since = 0;
                String last = "";
                while (!cancelled) {
                    JSONObject p = http("GET", "/poll?job=" + enc(job) + "&since=" + since, null);
                    JSONArray ev = p.optJSONArray("events");
                    if (ev == null) { cb.onError(p.optString("error", "lost the phone")); return; }
                    for (int i = 0; i < ev.length(); i++) {
                        JSONObject e = ev.getJSONObject(i);
                        switch (e.optString("type")) {
                            case "text": last = e.optString("text"); cb.onDelta(last); break;
                            case "tool": cb.onTool(e.optString("name")); break;
                            case "approval": cb.onApproval(e.optString("id"), e.optString("tool"), e.optString("input")); break;
                            case "done": { String t = e.optString("text"); cb.onDone(t.isEmpty() ? last : t); return; }
                            case "error": cb.onError(e.optString("message")); return;
                        }
                    }
                    since = p.optInt("next", since);
                    if (p.optBoolean("done", false)) { cb.onDone(last); return; }
                }
            } catch (Exception e) {
                cb.onError("Can't reach your phone (same Wi-Fi? Watch link on?): " + e.getMessage());
            }
        }, "phone-link").start();
    }

    void approve(final String id, final boolean allow) {
        final String j = job;
        new Thread(() -> {
            try { http("POST", "/approve", new JSONObject().put("job", j).put("id", id).put("allow", allow)); }
            catch (Exception ignored) {}
        }, "phone-link-approve").start();
    }

    void cancel() { cancelled = true; }

    private JSONObject http(String method, String path, JSONObject body) throws Exception {
        URL u = new URL(base + path + (path.contains("?") ? "&" : "?") + "t=" + enc(token));
        HttpURLConnection c = (HttpURLConnection) u.openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(8000);
        c.setReadTimeout(35000); // poll waits up to ~20s on the phone
        if (body != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream o = c.getOutputStream()) { o.write(body.toString().getBytes("UTF-8")); }
        }
        int code = c.getResponseCode();
        InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
        StringBuilder sb = new StringBuilder();
        if (in != null) { byte[] b = new byte[8192]; int n; while ((n = in.read(b)) > 0) sb.append(new String(b, 0, n, "UTF-8")); }
        c.disconnect();
        if (code == 401) throw new Exception("pairing token rejected — copy a fresh link from the phone");
        return new JSONObject(sb.length() == 0 ? "{}" : sb.toString());
    }

    private static String enc(String s) {
        try { return URLEncoder.encode(s == null ? "" : s, "UTF-8"); } catch (Exception e) { return s; }
    }
}
