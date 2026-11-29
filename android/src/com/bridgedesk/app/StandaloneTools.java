package com.bridgedesk.app;

import android.content.Context;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.util.Locale;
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
        // ---- drive any app on the phone (needs Aria's accessibility service) ----
        a.put(tool("read_screen", "See what's on the phone screen right now: the foreground app and numbered elements (text, role, clickable/editable). Call it before tapping and after each action.", obj()));
        a.put(tool("open_app", "Open an installed app by name (e.g. 'WhatsApp', 'Claude', 'Maps', 'Settings'). Set work=true for the work-profile copy (e.g. work Outlook/Teams).", openAppSchema()));
        a.put(tool("work_apps", "List the apps in the phone's work profile (if the user turned on work access).", obj()));
        a.put(tool("tap", "Tap an element from the last read_screen by its id, or the first element showing some text. (change)", tapSchema()));
        a.put(tool("type_text", "Type into an editable field (by id from read_screen, else the focused field). Never used for passwords. (change)", typeSchema()));
        a.put(tool("scroll", "Scroll the current screen.", props("direction", "string", "'down' (default) or 'up'.", false)));
        a.put(tool("press", "Press a system key: back, home, recents, notifications, quicksettings.", req1("key", "Key name.")));
        a.put(tool("share_to_app", "Share text into another app (default: the Claude app) — e.g. hand a question or document to Claude. (change)", shareSchema()));
        a.put(tool("remember", "Save something to remember long-term (a promise, preference, fact, detail). Use whenever the user shares something worth keeping.", req1("note", "What to remember, one sentence.")));
        a.put(tool("recall", "Search what you've remembered about the user.", props("query", "string", "Optional keyword filter; empty returns recent memories.", false)));
        a.put(tool("set_alarm", "Set a phone alarm at a time of day.", alarmSchema()));
        a.put(tool("set_timer", "Start a countdown timer on the phone.", props("seconds", "integer", "Duration in seconds.", true)));
        a.put(tool("add_calendar_event", "Add an event to the phone calendar (opens the calendar prefilled to confirm). (change)", calEventSchema()));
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
            case "add_calendar_event":
            case "tap": case "type_text": case "share_to_app":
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
                case "list_notifications": {
                    if (NotificationService.instance == null) return "notification access not granted on the phone";
                    JSONArray all = NotificationService.instance.listJson(), out = new JSONArray();
                    boolean work = WorkProfile.allowedNow(ctx, st);
                    int hidden = 0;
                    for (int i = 0; i < all.length(); i++) {
                        JSONObject o = all.getJSONObject(i);
                        if (o.optBoolean("work") && !work) { hidden++; continue; }
                        out.put(o);
                    }
                    return hidden == 0 ? out.toString()
                            : out + "\n(" + hidden + " work-profile notification(s) hidden. " + WorkProfile.hiddenReason(ctx, st) + ")";
                }
                case "work_apps":
                    if (!WorkProfile.allowedNow(ctx, st)) return WorkProfile.hiddenReason(ctx, st);
                    return WorkProfile.listApps(ctx);
                case "sms_threads":   return PhoneBridge.threads(ctx, in.optInt("limit", 40)).toString();
                case "send_sms":      return String.valueOf(PhoneBridge.sendSms(ctx, in.optString("to"), in.optString("text")));
                case "dial":          return String.valueOf(PhoneBridge.dial(ctx, in.optString("number")));
                case "call_log":      return PhoneBridge.callLog(ctx, in.optInt("limit", 40)).toString();
                case "http_get":      return httpGet(in.optString("url"));
                case "read_calendar": return readCalendar(ctx, in.optInt("days", 2));
                case "read_screen":   { ControlService cs = cs(); if (cs == null) return NO_A11Y; return cs.readScreen().toString(); }
                case "open_app": {
                    String appName = in.optString("name");
                    boolean wantWork = in.optBoolean("work", false) || appName.toLowerCase(Locale.ROOT).contains("work");
                    if (WorkProfile.allowedNow(ctx, st)) {
                        android.content.pm.LauncherActivityInfo w = WorkProfile.find(ctx, appName);
                        if (w != null && (wantWork || findApp(ctx, appName) == null)) { String r = WorkProfile.open(ctx, w); pause(1500); return r; }
                    } else if (wantWork) return WorkProfile.hiddenReason(ctx, st);
                    return openApp(ctx, appName);
                }
                case "tap": {
                    ControlService cs = cs(); if (cs == null) return NO_A11Y;
                    boolean ok = in.has("id") ? cs.clickElement(in.optInt("id", -1)) : cs.clickText(in.optString("text"));
                    pause(800);
                    return ok ? "tapped — read_screen to see the result" : "couldn't find that element (read_screen again)";
                }
                case "type_text": {
                    ControlService cs = cs(); if (cs == null) return NO_A11Y;
                    String r = cs.enterText(in.optInt("id", -1), in.optString("text"), in.optBoolean("replace", true));
                    pause(300);
                    return r;
                }
                case "scroll":        { ControlService cs = cs(); if (cs == null) return NO_A11Y; cs.scroll(!"up".equals(in.optString("direction", "down"))); pause(600); return "scrolled"; }
                case "press":         { ControlService cs = cs(); if (cs == null) return NO_A11Y; boolean ok = cs.globalKey(in.optString("key")); pause(700); return ok ? "pressed " + in.optString("key") : "unknown key"; }
                case "share_to_app":  return shareToApp(ctx, in.optString("text"), in.optString("app", ""));
                case "remember":      st.addMemory(in.optString("note")); return "remembered";
                case "recall":        return recall(st, in.optString("query", ""));
                case "set_alarm":     return setAlarm(ctx, in.optInt("hour", -1), in.optInt("minute", 0), in.optString("label", "Aria"));
                case "set_timer":     return setTimer(ctx, in.optInt("seconds", 0), in.optString("label", "Aria"));
                case "add_calendar_event": return addEvent(ctx, in);
                case "notify_me":     return notifyMe(ctx, in.optString("title", "Aria"), in.optString("text"));
                case "notification_reply":
                    if (NotificationService.instance == null) return "notification access not granted on the phone";
                    if (isWorkKey(in.optString("key")) && !WorkProfile.allowedNow(ctx, st)) return WorkProfile.hiddenReason(ctx, st);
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

    // ---- app control helpers ----
    private static final String NO_A11Y = "App control is off — turn on Aria's accessibility service: Aria → ⚙ → Phone access → Allow remote touch & typing.";
    private static ControlService cs() { return ControlService.instance; }
    private static void pause(long ms) { try { Thread.sleep(ms); } catch (InterruptedException ignored) {} }

    /** Best launchable app whose label matches `name` (exact > prefix > contains), or null. */
    private static android.content.pm.ResolveInfo findApp(Context ctx, String name) {
        android.content.pm.PackageManager pm = ctx.getPackageManager();
        android.content.Intent main = new android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_LAUNCHER);
        String want = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
        android.content.pm.ResolveInfo best = null;
        int bestScore = 0;
        for (android.content.pm.ResolveInfo ri : pm.queryIntentActivities(main, 0)) {
            String label = String.valueOf(ri.loadLabel(pm)).toLowerCase(Locale.ROOT);
            String pkg = ri.activityInfo.packageName.toLowerCase(Locale.ROOT);
            int s = label.equals(want) ? 4 : label.startsWith(want) ? 3 : label.contains(want) ? 2 : pkg.contains(want) ? 1 : 0;
            if (s > bestScore) { bestScore = s; best = ri; }
        }
        return want.isEmpty() ? null : best;
    }

    private static String openApp(Context ctx, String name) {
        android.content.pm.ResolveInfo ri = findApp(ctx, name);
        if (ri == null) {
            android.content.pm.PackageManager pm = ctx.getPackageManager();
            android.content.Intent main = new android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_LAUNCHER);
            StringBuilder sb = new StringBuilder("no app matches \"" + name + "\". Installed: ");
            int n = 0;
            for (android.content.pm.ResolveInfo r : pm.queryIntentActivities(main, 0)) { if (n++ > 40) break; sb.append(r.loadLabel(pm)).append(", "); }
            return sb.toString();
        }
        android.content.Intent i = ctx.getPackageManager().getLaunchIntentForPackage(ri.activityInfo.packageName);
        if (i == null) return "can't launch that app";
        ctx.startActivity(i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
        pause(1500); // let it draw before the next read_screen
        return "opened " + ri.loadLabel(ctx.getPackageManager());
    }

    private static String shareToApp(Context ctx, String text, String app) {
        if (text == null || text.isEmpty()) return "nothing to share";
        String pkg = "com.anthropic.claude"; // the Claude app by default
        String label = "Claude";
        if (app != null && !app.isEmpty() && !app.equalsIgnoreCase("claude")) {
            android.content.pm.ResolveInfo ri = findApp(ctx, app);
            if (ri == null) return "no app matches \"" + app + "\"";
            pkg = ri.activityInfo.packageName;
            label = String.valueOf(ri.loadLabel(ctx.getPackageManager()));
        }
        android.content.Intent s = new android.content.Intent(android.content.Intent.ACTION_SEND)
                .setType("text/plain").putExtra(android.content.Intent.EXTRA_TEXT, text)
                .setPackage(pkg).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
        try { ctx.startActivity(s); pause(1500); return "shared to " + label + " — read_screen to continue there"; }
        catch (android.content.ActivityNotFoundException e) {
            return "Claude".equals(label) ? "the Claude app isn't installed" : label + " can't receive shared text";
        }
    }

    private static boolean isWorkKey(String key) {
        try {
            if (NotificationService.instance == null) return false;
            JSONArray a = NotificationService.instance.listJson();
            for (int i = 0; i < a.length(); i++) if (key.equals(a.getJSONObject(i).optString("key"))) return a.getJSONObject(i).optBoolean("work");
        } catch (Exception ignored) {}
        return false;
    }

    private static JSONObject openAppSchema() {
        JSONObject s = req1("name", "App name.");
        try { s.getJSONObject("properties").put("work", new JSONObject().put("type", "boolean").put("description", "Open the work-profile copy.")); } catch (Exception ignored) {}
        return s;
    }

    private static JSONObject tapSchema() {
        JSONObject s = obj();
        try {
            JSONObject p = new JSONObject();
            p.put("id", new JSONObject().put("type", "integer").put("description", "Element id from read_screen."));
            p.put("text", new JSONObject().put("type", "string").put("description", "Or: visible text of the thing to tap."));
            s.put("properties", p);
        } catch (Exception ignored) {}
        return s;
    }
    private static JSONObject typeSchema() {
        JSONObject s = obj();
        try {
            JSONObject p = new JSONObject();
            p.put("text", new JSONObject().put("type", "string").put("description", "Text to enter."));
            p.put("id", new JSONObject().put("type", "integer").put("description", "Editable element id from read_screen (optional)."));
            p.put("replace", new JSONObject().put("type", "boolean").put("description", "Replace the field's text (default true) or append."));
            s.put("properties", p).put("required", new JSONArray().put("text"));
        } catch (Exception ignored) {}
        return s;
    }
    private static JSONObject shareSchema() {
        JSONObject s = obj();
        try {
            JSONObject p = new JSONObject();
            p.put("text", new JSONObject().put("type", "string").put("description", "Text to share."));
            p.put("app", new JSONObject().put("type", "string").put("description", "Target app name (default: Claude)."));
            s.put("properties", p).put("required", new JSONArray().put("text"));
        } catch (Exception ignored) {}
        return s;
    }

    private static String recall(Store st, String query) {
        String all = st.memoriesText(200);
        if (all.isEmpty()) return "(nothing remembered yet)";
        if (query == null || query.trim().isEmpty()) return st.memoriesText(40);
        StringBuilder sb = new StringBuilder();
        for (String line : all.split("\n")) if (line.toLowerCase(Locale.US).contains(query.toLowerCase(Locale.US))) sb.append(line).append("\n");
        return sb.length() == 0 ? "(no memory matches \"" + query + "\")" : sb.toString();
    }

    private static String setAlarm(Context ctx, int hour, int minute, String label) {
        if (hour < 0 || hour > 23) return "need a valid hour (0-23)";
        android.content.Intent i = new android.content.Intent(android.provider.AlarmClock.ACTION_SET_ALARM)
                .putExtra(android.provider.AlarmClock.EXTRA_HOUR, hour)
                .putExtra(android.provider.AlarmClock.EXTRA_MINUTES, minute)
                .putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, label)
                .putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
        try { ctx.startActivity(i); return String.format(Locale.US, "alarm set for %02d:%02d", hour, minute); }
        catch (Exception e) { return "no clock app could set the alarm"; }
    }

    private static String setTimer(Context ctx, int seconds, String label) {
        if (seconds <= 0) return "need a positive number of seconds";
        android.content.Intent i = new android.content.Intent(android.provider.AlarmClock.ACTION_SET_TIMER)
                .putExtra(android.provider.AlarmClock.EXTRA_LENGTH, seconds)
                .putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, label)
                .putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
        try { ctx.startActivity(i); return "timer started for " + seconds + "s"; }
        catch (Exception e) { return "no clock app could start the timer"; }
    }

    private static String addEvent(Context ctx, JSONObject in) {
        try {
            long start = in.optLong("startEpochMs", 0);
            if (start <= 0) return "need startEpochMs (event start time in ms since epoch)";
            int mins = in.optInt("durationMin", 60);
            android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_INSERT)
                    .setData(android.provider.CalendarContract.Events.CONTENT_URI)
                    .putExtra(android.provider.CalendarContract.EXTRA_EVENT_BEGIN_TIME, start)
                    .putExtra(android.provider.CalendarContract.EXTRA_EVENT_END_TIME, start + mins * 60000L)
                    .putExtra(android.provider.CalendarContract.Events.TITLE, in.optString("title", "Event"))
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            String loc = in.optString("location", "");
            if (!loc.isEmpty()) i.putExtra(android.provider.CalendarContract.Events.EVENT_LOCATION, loc);
            ctx.startActivity(i);
            return "opened the calendar with the event prefilled — confirm there to save it";
        } catch (Exception e) { return "couldn't open the calendar: " + e.getMessage(); }
    }

    private static JSONObject alarmSchema() {
        JSONObject s = obj();
        try {
            JSONObject p = new JSONObject();
            p.put("hour", new JSONObject().put("type", "integer").put("description", "Hour 0-23 (24h)."));
            p.put("minute", new JSONObject().put("type", "integer").put("description", "Minute 0-59."));
            p.put("label", new JSONObject().put("type", "string").put("description", "Optional label."));
            s.put("properties", p).put("required", new JSONArray().put("hour").put("minute"));
        } catch (Exception ignored) {}
        return s;
    }
    private static JSONObject calEventSchema() {
        JSONObject s = obj();
        try {
            JSONObject p = new JSONObject();
            p.put("title", new JSONObject().put("type", "string").put("description", "Event title."));
            p.put("startEpochMs", new JSONObject().put("type", "integer").put("description", "Start time, ms since epoch."));
            p.put("durationMin", new JSONObject().put("type", "integer").put("description", "Length in minutes (default 60)."));
            p.put("location", new JSONObject().put("type", "string").put("description", "Optional location."));
            s.put("properties", p).put("required", new JSONArray().put("title").put("startEpochMs"));
        } catch (Exception ignored) {}
        return s;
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
