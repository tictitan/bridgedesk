package com.bridgedesk.app;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URL;
import java.security.SecureRandom;

/**
 * Aria's offline brain: an open model (Qwen, GGUF) run on the phone by llama.cpp's llama-server.
 * The engine ships inside the APK as lib/arm64-v8a/libllama_server.so (Android only lets an app
 * execute files from its native-library dir). It listens on 127.0.0.1 with a random per-launch API
 * key, so other apps on the phone can't use it, and it is stopped after a few idle minutes to free
 * memory. No account, no API key, no internet once the model is downloaded.
 */
public final class LocalLlm {
    private LocalLlm() {}

    public static final class Model {
        public final String id, label, desc, url, file, sha256; public final long size;
        Model(String id, String label, String desc, String repo, String file, long size, String sha256) {
            this.id = id; this.label = label; this.desc = desc; this.file = file; this.size = size; this.sha256 = sha256;
            this.url = "https://huggingface.co/" + repo + "/resolve/main/" + file;
        }
        public String sizeText() { return String.format(java.util.Locale.US, "%.1f GB", size / 1e9); }
    }

    /** Ungated, Apache-2.0 models with pinned sizes + SHA-256 (verified after download). */
    public static final Model[] MODELS = {
        new Model("qwen2.5-1.5b", "Fast", "Qwen2.5 1.5B · quickest replies, basic tasks",
                "Qwen/Qwen2.5-1.5B-Instruct-GGUF", "qwen2.5-1.5b-instruct-q4_k_m.gguf", 1117320736L,
                "6a1a2eb6d15622bf3c96857206351ba97e1af16c30d7a74ee38970e434e9407e"),
        new Model("qwen2.5-3b", "Balanced", "Qwen2.5 3B · better at tools, needs ~4 GB free RAM",
                "Qwen/Qwen2.5-3B-Instruct-GGUF", "qwen2.5-3b-instruct-q4_k_m.gguf", 2104932768L,
                "626b4a6678b86442240e33df819e00132d3ba7dddfe1cdc4fbb18e0a9615c62d"),
        new Model("qwen3-4b", "Smart", "Qwen3 4B · smartest offline, slower, flagship phones",
                "Qwen/Qwen3-4B-GGUF", "Qwen3-4B-Q4_K_M.gguf", 2497280256L,
                "7485fe6f11af29433bc51cab58009521f205840f5b4ae3a32fa7f92e8534fdf5"),
    };

    public static Model byId(String id) { for (Model m : MODELS) if (m.id.equals(id)) return m; return null; }
    public static File dir(Context c) { File d = new File(c.getFilesDir(), "models"); d.mkdirs(); return d; }
    public static File file(Context c, Model m) { return new File(dir(c), m.file); }
    public static boolean installed(Context c, Model m) { File f = file(c, m); return f.isFile() && f.length() == m.size; }

    static File engine(Context c) { return new File(c.getApplicationInfo().nativeLibraryDir, "libllama_server.so"); }
    /** Is the llama.cpp engine part of this build? (arm64 phones; CI builds include it.) */
    public static boolean engineInstalled(Context c) { return engine(c).isFile(); }

    /** The model Aria will use offline: the chosen one if downloaded, else any downloaded one. */
    public static Model active(Context c, Store st) {
        Model m = byId(st.offlineModel());
        if (m != null && installed(c, m)) return m;
        for (Model x : MODELS) if (installed(c, x)) return x;
        return null;
    }
    public static boolean ready(Context c, Store st) { return engineInstalled(c) && active(c, st) != null; }

    /** Should this turn run offline? (brain = offline, or auto with no key / no internet.) */
    public static boolean shouldUse(Context c, Store st) {
        String b = st.brain();
        if ("claude".equals(b) || "gemini".equals(b)) return false;
        if ("offline".equals(b)) return true;
        if (!ready(c, st)) return false;
        return !(st.hasApiKey() || st.hasGeminiKey()) || !online(c);
    }

    public static boolean online(Context c) {
        try {
            ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
            Network n = cm.getActiveNetwork();
            NetworkCapabilities nc = n == null ? null : cm.getNetworkCapabilities(n);
            return nc != null && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        } catch (Exception e) { return true; }
    }

    // ---------------- engine process ----------------
    private static Process proc;
    private static int port;
    private static String key;
    private static String loaded;
    private static volatile long lastUse;
    private static Thread reaper;
    private static final long IDLE_MS = 5 * 60_000;

    public static synchronized boolean running() { return proc != null && proc.isAlive(); }

    /** Start (or reuse) the engine with the active model; blocks until it has loaded. */
    static synchronized void ensure(Context c, Store st, Runnable onLoading) throws Exception {
        Model m = active(c, st);
        if (m == null) throw new Exception("No offline model downloaded — Aria → ⚙ → Assistant → Offline brain.");
        if (!engineInstalled(c)) throw new Exception("This build of Aria has no offline engine (arm64 phones only).");
        String path = file(c, m).getAbsolutePath();
        lastUse = System.currentTimeMillis();
        if (running() && path.equals(loaded) && health() == 200) return;
        stop();
        if (onLoading != null) onLoading.run();
        try (ServerSocket s = new ServerSocket(0)) { port = s.getLocalPort(); }
        byte[] r = new byte[16]; new SecureRandom().nextBytes(r);
        StringBuilder k = new StringBuilder(); for (byte b : r) k.append(String.format("%02x", b)); key = k.toString();
        int cores = Runtime.getRuntime().availableProcessors();
        int threads = Math.max(2, Math.min(6, cores - 2));
        File log = new File(dir(c), "engine.log");
        ProcessBuilder pb = new ProcessBuilder(engine(c).getAbsolutePath(),
                "-m", path, "--host", "127.0.0.1", "--port", String.valueOf(port), "--api-key", key,
                "--jinja", "-c", "8192", "-t", String.valueOf(threads), "--parallel", "1");
        pb.environment().put("HOME", c.getFilesDir().getAbsolutePath());
        pb.environment().put("TMPDIR", c.getCacheDir().getAbsolutePath());
        pb.redirectErrorStream(true).redirectOutput(log);
        proc = pb.start();
        loaded = path;
        long until = System.currentTimeMillis() + 180_000;
        while (System.currentTimeMillis() < until) {
            if (!proc.isAlive()) { String t = tail(log); stop(); throw new Exception("Offline engine stopped: " + t); }
            if (health() == 200) { startReaper(); return; }
            Thread.sleep(500);
        }
        stop();
        throw new Exception("Offline model took too long to load (is there enough free memory?)");
    }

    public static synchronized void stop() {
        if (proc != null) { try { proc.destroy(); } catch (Exception ignored) {} }
        proc = null; loaded = null;
    }

    private static void startReaper() {
        if (reaper != null && reaper.isAlive()) return;
        reaper = new Thread(() -> {
            while (true) {
                try { Thread.sleep(30_000); } catch (InterruptedException e) { return; }
                synchronized (LocalLlm.class) {
                    if (proc == null) return;
                    if (System.currentTimeMillis() - lastUse > IDLE_MS) { stop(); return; }
                }
            }
        }, "llm-reaper");
        reaper.setDaemon(true);
        reaper.start();
    }

    private static int health() {
        try {
            HttpURLConnection h = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/health").openConnection();
            h.setConnectTimeout(1000); h.setReadTimeout(2000);
            int code = h.getResponseCode(); h.disconnect(); return code;
        } catch (Exception e) { return -1; }
    }

    private static String tail(File f) {
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            long n = r.length(), from = Math.max(0, n - 600);
            byte[] b = new byte[(int) (n - from)]; r.seek(from); r.readFully(b);
            String s = new String(b, "UTF-8").trim();
            return s.isEmpty() ? "(no output)" : s.substring(Math.max(0, s.lastIndexOf('\n', s.length() - 2) + 1));
        } catch (Exception e) { return "(no log)"; }
    }

    /** POST an OpenAI-style chat completion to the local engine. */
    static JSONObject chat(JSONObject body) throws Exception {
        lastUse = System.currentTimeMillis();
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/v1/chat/completions").openConnection();
        c.setRequestMethod("POST"); c.setDoOutput(true);
        c.setConnectTimeout(5000); c.setReadTimeout(300_000);
        c.setRequestProperty("content-type", "application/json");
        c.setRequestProperty("authorization", "Bearer " + key);
        try (OutputStream os = c.getOutputStream()) { os.write(body.toString().getBytes("UTF-8")); }
        int code = c.getResponseCode();
        InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
        StringBuilder sb = new StringBuilder();
        if (in != null) { byte[] buf = new byte[8192]; int n; while ((n = in.read(buf)) > 0) sb.append(new String(buf, 0, n, "UTF-8")); }
        c.disconnect();
        lastUse = System.currentTimeMillis();
        if (code >= 400) {
            String msg = sb.toString();
            try { msg = new JSONObject(msg).getJSONObject("error").optString("message", msg); } catch (Exception ignored) {}
            throw new Exception("offline model " + code + ": " + msg);
        }
        return new JSONObject(sb.toString());
    }

    // ---------------- tools for small models ----------------
    /** A focused tool set — small models choose better from fewer, shorter tools. */
    static final java.util.Set<String> TOOLS = new java.util.HashSet<>(java.util.Arrays.asList(
            "read_screen", "open_app", "tap", "type_text", "scroll", "press", "share_to_app",
            "set_alarm", "set_timer", "add_calendar_event", "read_calendar",
            "remember", "recall", "notify_me", "list_notifications", "notification_reply",
            "send_sms", "dial", "email_search", "email_read", "device_info", "get_clipboard"));

    static { TOOLS.add("work_apps"); }

    /** Anthropic tool schemas → OpenAI function tools (custom tools only; no server tools offline). */
    static JSONArray openAiTools(JSONArray anthropicTools, java.util.Set<String> only) throws Exception {
        JSONArray out = new JSONArray();
        for (int i = 0; i < anthropicTools.length(); i++) {
            JSONObject t = anthropicTools.optJSONObject(i);
            if (t == null || !t.has("input_schema")) continue;
            String name = t.optString("name");
            if (!TOOLS.contains(name) || (only != null && !only.contains(name))) continue;
            String d = t.optString("description");
            if (d.length() > 200) d = d.substring(0, 200);
            out.put(new JSONObject().put("type", "function").put("function", new JSONObject()
                    .put("name", name).put("description", d).put("parameters", t.getJSONObject("input_schema"))));
        }
        return out;
    }
}
