package com.bridgedesk.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Watch link: lets the Aria watch app use THIS phone's Aria (on-device Claude, phone tools, memory,
 * Gmail) over the local network — no PC needed. A tiny HTTP server on port 47820, guarded by a
 * random pairing token (shown as an aria:// link the user pastes on the watch once).
 *
 *   GET  /ping?t=              -> {ok, name}
 *   POST /ask?t=      {prompt} -> {job}
 *   GET  /poll?t=&job=&since=N -> {events:[...], next, done}   (long-poll, ~20s)
 *   POST /approve?t=  {job,id,allow}
 *
 * Events: {type:text,text} {type:tool,name} {type:approval,id,tool,input} {type:done,text} {type:error,message}.
 * Changes requested from the watch block until the user taps Allow/Deny on the watch (3-min timeout = deny).
 */
public class WatchLinkService extends Service {
    public static final int PORT = 47820;
    public static final String ACTION_STOP = "link_stop";
    private static final String CHAN = "aria_watch_link";
    static volatile boolean running = false;

    private ServerSocket server;
    private Store store;
    private final Anthropic aria = new Anthropic(); // one conversation shared by the watch
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();

    static class Job {
        final List<JSONObject> events = Collections.synchronizedList(new ArrayList<>());
        final Map<String, ArrayBlockingQueue<Boolean>> waits = new ConcurrentHashMap<>();
        volatile boolean done;
        final long created = System.currentTimeMillis();
        void emit(JSONObject e) { synchronized (this) { events.add(e); notifyAll(); } }
    }

    @Override public void onCreate() {
        super.onCreate();
        store = new Store(this);
        Notification n = note("Watch link on · " + lanIp() + ":" + PORT);
        if (Build.VERSION.SDK_INT >= 29) startForeground(9, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(9, n);
        running = true;
        new Thread(this::serve, "watch-link").start();
    }

    @Override public int onStartCommand(Intent i, int flags, int id) {
        if (i != null && ACTION_STOP.equals(i.getAction())) stopSelf();
        return START_STICKY;
    }

    @Override public void onDestroy() {
        running = false;
        try { if (server != null) server.close(); } catch (Exception ignored) {}
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent i) { return null; }

    // ---------------- HTTP ----------------
    private void serve() {
        try {
            server = new ServerSocket(PORT);
            while (running) {
                final Socket s = server.accept();
                new Thread(() -> handle(s), "watch-link-req").start();
            }
        } catch (Exception e) {
            // closed on stop, or port busy
        }
    }

    private void handle(Socket s) {
        try {
            s.setSoTimeout(30_000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            String reqLine = line(in);
            if (reqLine == null) { s.close(); return; }
            int len = 0;
            for (String h; (h = line(in)) != null && !h.isEmpty(); ) {
                int c = h.indexOf(':');
                if (c > 0 && h.substring(0, c).trim().equalsIgnoreCase("Content-Length")) len = Integer.parseInt(h.substring(c + 1).trim());
            }
            byte[] body = new byte[Math.min(len, 256 * 1024)];
            int got = 0;
            while (got < body.length) { int n = in.read(body, got, body.length - got); if (n < 0) break; got += n; }
            String[] parts = reqLine.split(" ");
            String target = parts.length > 1 ? parts[1] : "/";
            String path = target.contains("?") ? target.substring(0, target.indexOf('?')) : target;
            Map<String, String> q = query(target);

            JSONObject out;
            if (!tokenOk(q.get("t"))) { reply(s, 401, new JSONObject().put("error", "bad token")); return; }
            JSONObject b = got > 0 ? new JSONObject(new String(body, 0, got, "UTF-8")) : new JSONObject();
            switch (path) {
                case "/ping": out = new JSONObject().put("ok", true).put("name", Build.MODEL); break;
                case "/ask": out = ask(b.optString("prompt")); break;
                case "/poll": out = poll(q.get("job"), parseInt(q.get("since"))); break;
                case "/approve": out = approve(b.optString("job"), b.optString("id"), b.optBoolean("allow", false)); break;
                default: reply(s, 404, new JSONObject().put("error", "not found")); return;
            }
            reply(s, 200, out);
        } catch (Exception e) {
            try { reply(s, 500, new JSONObject().put("error", String.valueOf(e.getMessage()))); } catch (Exception ignored) {}
        }
    }

    private JSONObject ask(String prompt) throws Exception {
        if (prompt == null || prompt.trim().isEmpty()) return new JSONObject().put("error", "empty prompt");
        sweep();
        final String id = UUID.randomUUID().toString();
        final Job job = new Job();
        jobs.put(id, job);
        if (!store.canThink()) {
            job.emit(new JSONObject().put("type", "error").put("message", "Set up a brain in the phone's Aria app first (Anthropic key or offline model)."));
            job.done = true;
            return new JSONObject().put("job", id);
        }
        aria.ask(getApplicationContext(), store, prompt, new Anthropic.Listener() {
            public void onDelta(String t) { ev(job, "text", "text", t); }
            public void onTool(String name) { ev(job, "tool", "name", name); }
            public void onToolResult(String t) { }
            public void onDone(String t) { ev(job, "done", "text", t); job.done = true; }
            public void onError(String m) { ev(job, "error", "message", m); job.done = true; }
        }, (tool, input) -> {
            String aid = UUID.randomUUID().toString().substring(0, 8);
            ArrayBlockingQueue<Boolean> qq = new ArrayBlockingQueue<>(1);
            job.waits.put(aid, qq);
            try {
                job.emit(new JSONObject().put("type", "approval").put("id", aid).put("tool", tool).put("input", input));
                Boolean ok = qq.poll(3, TimeUnit.MINUTES);
                return ok != null && ok;
            } catch (Exception e) { return false; }
            finally { job.waits.remove(aid); }
        });
        return new JSONObject().put("job", id);
    }

    private JSONObject poll(String id, int since) throws Exception {
        Job job = id == null ? null : jobs.get(id);
        if (job == null) return new JSONObject().put("error", "no such job").put("done", true);
        long until = System.currentTimeMillis() + 20_000;
        synchronized (job) {
            while (job.events.size() <= since && !job.done && System.currentTimeMillis() < until) {
                job.wait(Math.max(1, until - System.currentTimeMillis()));
            }
        }
        JSONArray evs = new JSONArray();
        int size;
        synchronized (job.events) {
            size = job.events.size();
            for (int i = Math.max(0, since); i < size; i++) evs.put(job.events.get(i));
        }
        return new JSONObject().put("events", evs).put("next", size).put("done", job.done && size <= since + evs.length());
    }

    private JSONObject approve(String jobId, String aid, boolean allow) throws Exception {
        Job job = jobs.get(jobId);
        ArrayBlockingQueue<Boolean> q = job == null ? null : job.waits.get(aid);
        if (q != null) q.offer(allow);
        return new JSONObject().put("ok", q != null);
    }

    private void ev(Job job, String type, String key, String val) {
        try { job.emit(new JSONObject().put("type", type).put(key, val == null ? "" : val)); } catch (Exception ignored) {}
    }

    private void sweep() {
        long cutoff = System.currentTimeMillis() - 15 * 60_000;
        for (Map.Entry<String, Job> e : jobs.entrySet()) if (e.getValue().done && e.getValue().created < cutoff) jobs.remove(e.getKey());
    }

    private boolean tokenOk(String t) {
        if (t == null) return false;
        return MessageDigest.isEqual(t.getBytes(), store.watchToken().getBytes()); // constant-time
    }

    private static void reply(Socket s, int code, JSONObject json) throws Exception {
        byte[] b = json.toString().getBytes("UTF-8");
        OutputStream o = s.getOutputStream();
        o.write(("HTTP/1.1 " + code + " OK\r\nContent-Type: application/json\r\nContent-Length: " + b.length
                + "\r\nConnection: close\r\n\r\n").getBytes("UTF-8"));
        o.write(b);
        o.flush();
        s.close();
    }

    private static String line(InputStream in) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        int prev = -1, c;
        while ((c = in.read()) >= 0) {
            if (prev == '\r' && c == '\n') { byte[] x = bo.toByteArray(); return new String(x, 0, x.length - 1, "UTF-8"); }
            bo.write(c); prev = c;
            if (bo.size() > 8192) break;
        }
        return bo.size() == 0 ? null : bo.toString("UTF-8");
    }

    private static Map<String, String> query(String target) {
        Map<String, String> m = new java.util.HashMap<>();
        int i = target.indexOf('?');
        if (i < 0) return m;
        for (String kv : target.substring(i + 1).split("&")) {
            int e = kv.indexOf('=');
            try {
                if (e > 0) m.put(java.net.URLDecoder.decode(kv.substring(0, e), "UTF-8"), java.net.URLDecoder.decode(kv.substring(e + 1), "UTF-8"));
            } catch (Exception ignored) {}
        }
        return m;
    }

    private static int parseInt(String s) { try { return Integer.parseInt(s); } catch (Exception e) { return 0; } }

    /** This phone's LAN IPv4 (Wi-Fi preferred), for the pairing link. */
    static String lanIp() {
        String fallback = "";
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
                        if (ni.getName().startsWith("wlan")) return a.getHostAddress();
                        if (fallback.isEmpty()) fallback = a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {}
        return fallback.isEmpty() ? "?" : fallback;
    }

    /** The aria:// link the user pastes on the watch. */
    static String pairLink(Store st) { return "aria://" + lanIp() + ":" + PORT + "?t=" + st.watchToken(); }

    private Notification note(String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(new NotificationChannel(CHAN, "Aria watch link", NotificationManager.IMPORTANCE_MIN));
        PendingIntent stop = PendingIntent.getService(this, 2, new Intent(this, WatchLinkService.class).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHAN)
                .setContentTitle("⌚ Aria watch link")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_share)
                .addAction(new Notification.Action.Builder(null, "Stop", stop).build())
                .setOngoing(true)
                .build();
    }

    public static void start(Context c) {
        Intent i = new Intent(c, WatchLinkService.class);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
    }
    public static void stop(Context c) { c.startService(new Intent(c, WatchLinkService.class).setAction(ACTION_STOP)); }
}
