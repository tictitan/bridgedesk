package com.bridgedesk.app;

import android.content.Context;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import javax.net.ssl.HttpsURLConnection;

/**
 * The on-device tool surface for Standalone mode: the actions the phone's own Claude agent can
 * take without a PC, reusing the in-process device code ({@link Rpc}, {@link PhoneBridge},
 * {@link NotificationService}). Reads run free; change tools are gated by the agent loop before
 * execute() is called. web_search is a server-side Anthropic tool (no local execution).
 */
public class StandaloneTools {

    /** Tool definitions for the Messages API (custom tools + the web_search server tool). */
    static JSONArray schemas() {
        JSONArray a = new JSONArray();
        a.put(tool("device_info", "This phone's model, OS and id.", obj()));
        a.put(tool("list_files", "List a directory on the phone.", props("path", "string", "Absolute path; omit for internal storage root.", false)));
        a.put(tool("read_file", "Read a text file on the phone.", req1("path", "Absolute file path.")));
        a.put(tool("write_file", "Create/overwrite a text file on the phone. (change)", req2("path", "Absolute path.", "content", "File text.")));
        a.put(tool("run_sh", "Run one shell command on the phone and return stdout/stderr. (change)", req1("command", "Command line (sh).")));
        a.put(tool("get_clipboard", "Read the phone clipboard.", obj()));
        a.put(tool("set_clipboard", "Set the phone clipboard. (change)", req1("text", "Text to copy.")));
        a.put(tool("list_notifications", "Current phone notifications (needs notification access).", obj()));
        a.put(tool("sms_threads", "Recent SMS conversations.", props("limit", "integer", "Max threads (default 40).", false)));
        a.put(tool("send_sms", "Send an SMS. (change)", req2("to", "Phone number.", "text", "Message body.")));
        a.put(tool("dial", "Place a phone call. (change)", req1("number", "Phone number to dial.")));
        a.put(tool("call_log", "Recent calls.", props("limit", "integer", "Max entries (default 40).", false)));
        a.put(tool("http_get", "Fetch a URL (GET) and return the response body text.", req1("url", "https URL.")));
        a.put(tool("read_calendar", "Upcoming calendar events (title, time, location).", props("days", "integer", "How many days ahead (default 2).", false)));
        a.put(tool("notify_me", "Send the user a phone notification (e.g. a daily brief or reminder).", req2("title", "Short title.", "text", "Body text.")));
        a.put(tool("notification_reply", "Reply to a messaging notification inline (e.g. WhatsApp/SMS/chat), using its own Reply action. (change)", req2("key", "Notification key from list_notifications.", "text", "The reply to send.")));
        a.put(tool("email_search", "Search the user's Gmail (needs Gmail connected). Query uses Gmail search syntax, e.g. 'is:unread', 'from:bank subject:invoice'. Returns id, from, subject, date, snippet.", props("query", "string", "Gmail search query (empty = recent inbox).", false)));
        a.put(tool("email_read", "Read one Gmail message in full (headers + plain-text body) by its id from email_search.", req1("id", "Gmail message id.")));
        a.put(tool("email_send", "Send an email from the user's Gmail. (change)", emailSendSchema()));
        // Server-side web search (Claude runs it; no local execution).
        JSONObject ws = new JSONObject();
        try { ws.put("type", "web_search_20260209").put("name", "web_search").put("max_uses", 5); } catch (Exception ignored) {}
        a.put(ws);
        return a;
    }

    static boolean isChange(String name) {
        switch (name) {
            case "write_file": case "run_sh": case "set_clipboard":
            case "send_sms": case "dial": case "notification_reply": case "email_send":
                return true;
            default:
                return false; // reads (and web_search / http_get) run free
        }
    }

    /** Execute a custom tool and return a text result. Reads are free; change gating is done upstream. */
    static String execute(Context ctx, Store st, String name, JSONObject in) {
        try {
            switch (name) {
                case "device_info": return Rpc.info(st).toString();
                case "list_files":  return Rpc.list(in.optString("path", "")).toString();
                case "read_file": {
                    JSONObject r = Rpc.read(in.optString("path"), 0, 1 << 20);
                    byte[] b = Base64.decode(r.optString("data", ""), Base64.DEFAULT);
                    return new String(b, "UTF-8");
                }
                case "write_file": {
                    String data = Base64.encodeToString(in.optString("content").getBytes("UTF-8"), Base64.NO_WRAP);
                    return Rpc.write(in.optString("path"), 0, data, true).toString();
                }
                case "run_sh":        return Rpc.exec(in.optString("command"), in.optInt("timeout", 60)).toString();
                case "get_clipboard": return Rpc.clipboardGet(ctx).toString();
                case "set_clipboard": Rpc.clipboardSet(ctx, in.optString("text")); return "ok";
                case "list_notifications":
                    return NotificationService.instance == null ? "notification access not granted on the phone"
                            : NotificationService.instance.listJson().toString();
                case "sms_threads":   return PhoneBridge.threads(ctx, in.optInt("limit", 40)).toString();
                case "send_sms":      return String.valueOf(PhoneBridge.sendSms(ctx, in.optString("to"), in.optString("text")));
                case "dial":          return String.valueOf(PhoneBridge.dial(ctx, in.optString("number")));
                case "call_log":      return PhoneBridge.callLog(ctx, in.optInt("limit", 40)).toString();
                case "http_get":      return httpGet(in.optString("url"));
                case "read_calendar": return readCalendar(ctx, in.optInt("days", 2));
                case "notify_me":     return notifyMe(ctx, in.optString("title", "Aria"), in.optString("text"));
                case "notification_reply":
                    if (NotificationService.instance == null) return "notification access not granted on the phone";
                    return NotificationService.instance.replyBest(in.optString("key"), in.optString("text"))
                            ? "reply sent" : "that notification has no inline reply (try send_sms or whatsapp instead)";
                case "email_search":  return gmailSearch(st, in.optString("query", ""), in.optInt("limit", 15));
                case "email_read":    return gmailRead(st, in.optString("id"));
                case "email_send":    return gmailSend(st, in.optString("to"), in.optString("cc", ""), in.optString("subject"), in.optString("body"));
                default:              return "unknown tool: " + name;
            }
        } catch (Exception e) {
            return "error: " + (e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    private static String readCalendar(Context ctx, int days) throws Exception {
        if (days <= 0 || days > 31) days = 2;
        long now = System.currentTimeMillis();
        long end = now + days * 24L * 3600 * 1000;
        android.net.Uri.Builder b = android.provider.CalendarContract.Instances.CONTENT_URI.buildUpon();
        android.content.ContentUris.appendId(b, now);
        android.content.ContentUris.appendId(b, end);
        String[] proj = {"title", "begin", "end", "eventLocation", "allDay"};
        JSONArray out = new JSONArray();
        try (android.database.Cursor c = ctx.getContentResolver().query(b.build(), proj, null, null, "begin ASC")) {
            if (c == null) return "calendar not available (grant Calendar permission)";
            java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("EEE d MMM HH:mm", java.util.Locale.getDefault());
            while (c.moveToNext() && out.length() < 50) {
                JSONObject e = new JSONObject();
                e.put("title", c.getString(0));
                e.put("start", f.format(new java.util.Date(c.getLong(1))));
                e.put("end", f.format(new java.util.Date(c.getLong(2))));
                String loc = c.getString(3);
                if (loc != null && !loc.isEmpty()) e.put("location", loc);
                if (c.getInt(4) == 1) e.put("allDay", true);
                out.put(e);
            }
        } catch (SecurityException se) {
            return "calendar permission not granted on the phone";
        }
        return out.length() == 0 ? "no events in the next " + days + " day(s)" : out.toString();
    }

    private static String notifyMe(Context ctx, String title, String text) {
        android.app.NotificationManager nm = (android.app.NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        String ch = "aria_brief";
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            android.app.NotificationChannel c = new android.app.NotificationChannel(ch, "Aria", android.app.NotificationManager.IMPORTANCE_DEFAULT);
            nm.createNotificationChannel(c);
        }
        android.app.Notification n = new android.app.Notification.Builder(ctx, ch)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new android.app.Notification.BigTextStyle().bigText(text))
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setAutoCancel(true)
                .build();
        nm.notify((int) (System.currentTimeMillis() & 0x7fffffff), n);
        return "notification sent";
    }

    // ---- Gmail (Standalone, on-device) ----
    private static final String GMAIL = "https://gmail.googleapis.com/gmail/v1/users/me";

    private static String gmailSearch(Store st, String query, int limit) throws Exception {
        String tok = GoogleAuth.freshGmailToken(st);
        if (tok.isEmpty()) return "Gmail isn't connected — open the Aria app → ⚙ → Assistant → Connect Gmail.";
        if (limit <= 0 || limit > 30) limit = 15;
        String q = "?maxResults=" + limit + (query.isEmpty() ? "" : "&q=" + java.net.URLEncoder.encode(query, "UTF-8"));
        JSONObject ids = new JSONObject(gmailApi(tok, "GET", "/messages" + q, null));
        JSONArray msgs = ids.optJSONArray("messages");
        JSONArray out = new JSONArray();
        for (int i = 0; msgs != null && i < msgs.length(); i++) {
            String id = msgs.getJSONObject(i).optString("id");
            JSONObject m = new JSONObject(gmailApi(tok, "GET",
                    "/messages/" + id + "?format=metadata&metadataHeaders=From&metadataHeaders=Subject&metadataHeaders=Date", null));
            JSONObject e = new JSONObject();
            e.put("id", id);
            e.put("snippet", m.optString("snippet", ""));
            JSONObject payload = m.optJSONObject("payload");
            JSONArray hs = payload == null ? null : payload.optJSONArray("headers");
            e.put("from", header(hs, "From"));
            e.put("subject", header(hs, "Subject"));
            e.put("date", header(hs, "Date"));
            boolean unread = false;
            JSONArray labels = m.optJSONArray("labelIds");
            for (int k = 0; labels != null && k < labels.length(); k++) if ("UNREAD".equals(labels.optString(k))) unread = true;
            e.put("unread", unread);
            out.put(e);
        }
        return out.length() == 0 ? "no matching messages" : out.toString();
    }

    private static String gmailRead(Store st, String id) throws Exception {
        String tok = GoogleAuth.freshGmailToken(st);
        if (tok.isEmpty()) return "Gmail isn't connected.";
        JSONObject m = new JSONObject(gmailApi(tok, "GET", "/messages/" + id + "?format=full", null));
        JSONObject payload = m.optJSONObject("payload");
        JSONArray hs = payload == null ? null : payload.optJSONArray("headers");
        JSONObject o = new JSONObject();
        o.put("from", header(hs, "From")); o.put("to", header(hs, "To"));
        o.put("subject", header(hs, "Subject")); o.put("date", header(hs, "Date"));
        o.put("body", gmailBody(payload));
        return o.toString();
    }

    private static String gmailSend(Store st, String to, String cc, String subject, String body) throws Exception {
        String tok = GoogleAuth.freshGmailToken(st);
        if (tok.isEmpty()) return "Gmail isn't connected.";
        StringBuilder raw = new StringBuilder();
        raw.append("To: ").append(to).append("\r\n");
        if (cc != null && !cc.isEmpty()) raw.append("Cc: ").append(cc).append("\r\n");
        raw.append("Subject: ").append(subject).append("\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\n").append(body);
        String b64 = Base64.encodeToString(raw.toString().getBytes("UTF-8"), Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        JSONObject res = new JSONObject(gmailApi(tok, "POST", "/messages/send", new JSONObject().put("raw", b64).toString()));
        return res.has("id") ? "email sent" : "send failed: " + res;
    }

    private static String header(JSONArray headers, String name) {
        for (int i = 0; headers != null && i < headers.length(); i++) {
            JSONObject h = headers.optJSONObject(i);
            if (h != null && name.equalsIgnoreCase(h.optString("name"))) return h.optString("value", "");
        }
        return "";
    }

    /** Walk a Gmail MIME payload for the best plain text (falls back to stripped HTML). */
    private static String gmailBody(JSONObject part) {
        if (part == null) return "";
        String plain = findPart(part, "text/plain");
        if (!plain.isEmpty()) return plain;
        String html = findPart(part, "text/html");
        return html.isEmpty() ? "" : html.replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim();
    }
    private static String findPart(JSONObject part, String mime) {
        try {
            if (part.optString("mimeType", "").startsWith(mime)) {
                JSONObject bodyObj = part.optJSONObject("body");
                String data = bodyObj == null ? "" : bodyObj.optString("data", "");
                if (!data.isEmpty()) return new String(Base64.decode(data, Base64.URL_SAFE | Base64.NO_WRAP), "UTF-8");
            }
            JSONArray parts = part.optJSONArray("parts");
            for (int i = 0; parts != null && i < parts.length(); i++) {
                String r = findPart(parts.getJSONObject(i), mime);
                if (!r.isEmpty()) return r;
            }
        } catch (Exception ignored) {}
        return "";
    }

    private static String gmailApi(String token, String method, String path, String jsonBody) throws Exception {
        HttpsURLConnection c = (HttpsURLConnection) new URL(GMAIL + path).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(12000); c.setReadTimeout(20000);
        c.setRequestProperty("Authorization", "Bearer " + token);
        if (jsonBody != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream os = c.getOutputStream()) { os.write(jsonBody.getBytes("UTF-8")); }
        }
        int code = c.getResponseCode();
        InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
        StringBuilder sb = new StringBuilder();
        if (in != null) { byte[] b = new byte[8192]; int n; while ((n = in.read(b)) > 0) sb.append(new String(b, 0, n, "UTF-8")); }
        c.disconnect();
        if (code >= 400) throw new Exception("Gmail API " + code + ": " + aiFirstLine(sb.toString()));
        return sb.toString();
    }
    private static String aiFirstLine(String s) { int i = s.indexOf('\n'); return i < 0 ? s : s.substring(0, i); }

    private static String httpGet(String url) throws Exception {
        if (!url.startsWith("http")) url = "https://" + url;
        HttpsURLConnection c = (HttpsURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(12000); c.setReadTimeout(20000);
        c.setRequestProperty("User-Agent", "Aria-Android");
        int code = c.getResponseCode();
        InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
        StringBuilder sb = new StringBuilder();
        if (in != null) { byte[] buf = new byte[8192]; int n; while ((n = in.read(buf)) > 0 && sb.length() < 100_000) sb.append(new String(buf, 0, n, "UTF-8")); }
        c.disconnect();
        return "HTTP " + code + "\n" + sb;
    }

    // ---- schema helpers ----
    private static JSONObject tool(String name, String desc, JSONObject schema) {
        JSONObject t = new JSONObject();
        try { t.put("name", name).put("description", desc).put("input_schema", schema); } catch (Exception ignored) {}
        return t;
    }
    private static JSONObject obj() {
        JSONObject s = new JSONObject();
        try { s.put("type", "object").put("properties", new JSONObject()); } catch (Exception ignored) {}
        return s;
    }
    private static JSONObject props(String k, String type, String desc, boolean required) {
        JSONObject s = obj();
        try {
            JSONObject p = new JSONObject();
            p.put(k, new JSONObject().put("type", type).put("description", desc));
            s.put("properties", p);
            if (required) s.put("required", new JSONArray().put(k));
        } catch (Exception ignored) {}
        return s;
    }
    private static JSONObject emailSendSchema() {
        JSONObject s = obj();
        try {
            JSONObject p = new JSONObject();
            p.put("to", new JSONObject().put("type", "string").put("description", "Recipient(s), comma-separated."));
            p.put("subject", new JSONObject().put("type", "string").put("description", "Subject line."));
            p.put("body", new JSONObject().put("type", "string").put("description", "Plain-text body."));
            p.put("cc", new JSONObject().put("type", "string").put("description", "Optional Cc, comma-separated."));
            s.put("properties", p).put("required", new JSONArray().put("to").put("subject").put("body"));
        } catch (Exception ignored) {}
        return s;
    }
    private static JSONObject req1(String k, String desc) { return props(k, "string", desc, true); }
    private static JSONObject req2(String k1, String d1, String k2, String d2) {
        JSONObject s = obj();
        try {
            JSONObject p = new JSONObject();
            p.put(k1, new JSONObject().put("type", "string").put("description", d1));
            p.put(k2, new JSONObject().put("type", "string").put("description", d2));
            s.put("properties", p).put("required", new JSONArray().put(k1).put(k2));
        } catch (Exception ignored) {}
        return s;
    }
}
