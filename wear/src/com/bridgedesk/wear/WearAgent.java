package com.bridgedesk.wear;

import com.bridgedesk.app.Store;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.util.Locale;
import javax.net.ssl.HttpsURLConnection;

/**
 * Standalone Aria on the watch: the Anthropic Messages tool-use loop with a small, wrist-sized tool
 * set — Anthropic's server-side web search plus the shared long-term memory (remember / recall).
 * Nothing here changes the outside world, so no approval gate is needed; anything that would
 * (texts, email, commands) belongs to Connected mode, where the PC's Aria asks for Allow/Deny.
 */
class WearAgent {
    interface Listener {
        void onDelta(String text);
        void onTool(String name);
        void onDone(String text);
        void onError(String message);
    }

    private static final String URL = "https://api.anthropic.com/v1/messages";
    private static final String PERSONA =
            "You are Aria, the user's personal assistant, running on their Samsung Galaxy Watch. "
          + "Answers appear on a small round screen: reply in 1-3 short sentences, no markdown, no lists "
          + "unless asked. You can search the web and keep a long-term memory — when the user shares a "
          + "promise, preference, name or detail worth keeping, call remember; use recall to look it up. "
          + "Never ask for or enter passwords or 2FA codes.";

    private final JSONArray messages = new JSONArray();

    void reset() { while (messages.length() > 0) messages.remove(0); }

    void ask(final Store st, final String prompt, final Listener cb) {
        new Thread(() -> {
            try {
                String key = st.apiKey();
                if (key.isEmpty()) { cb.onError("No API key — open ⚙ on the watch to add one."); return; }
                synchronized (this) {
                    messages.put(new JSONObject().put("role", "user").put("content", prompt));
                    while (messages.length() > 24) messages.remove(0); // keep the watch's context small
                }
                String mem = st.memoriesText(25);
                String system = mem.isEmpty() ? PERSONA : PERSONA + "\n\nWhat you remember about the user:\n" + mem;
                String finalText = "";
                for (int round = 0; round < 8; round++) {
                    JSONObject body = new JSONObject()
                            .put("model", st.model())
                            .put("max_tokens", 4000)
                            .put("system", system)
                            .put("messages", messages)
                            .put("tools", tools());
                    JSONObject resp = post(key, body);
                    if (resp.has("__error")) { cb.onError(resp.optString("__error")); return; }
                    JSONArray content = resp.optJSONArray("content");
                    String stop = resp.optString("stop_reason", "");
                    if (content == null) { cb.onError("empty response"); return; }

                    JSONArray results = new JSONArray();
                    for (int i = 0; i < content.length(); i++) {
                        JSONObject b = content.getJSONObject(i);
                        String type = b.optString("type");
                        if ("text".equals(type)) {
                            String t = b.optString("text");
                            if (!t.isEmpty()) { finalText = t; cb.onDelta(t); }
                        } else if ("tool_use".equals(type)) {
                            String name = b.optString("name");
                            JSONObject in = b.optJSONObject("input");
                            if (in == null) in = new JSONObject();
                            cb.onTool(name);
                            results.put(new JSONObject().put("type", "tool_result")
                                    .put("tool_use_id", b.optString("id")).put("content", run(st, name, in)));
                        } else if ("server_tool_use".equals(type)) {
                            cb.onTool(b.optString("name", "web_search"));
                        }
                    }
                    synchronized (this) { messages.put(new JSONObject().put("role", "assistant").put("content", content)); }
                    if ("tool_use".equals(stop)) {
                        synchronized (this) { messages.put(new JSONObject().put("role", "user").put("content", results)); }
                        continue;
                    }
                    if ("pause_turn".equals(stop)) continue;
                    cb.onDone(finalText.isEmpty() && "refusal".equals(stop) ? "(declined)" : finalText);
                    return;
                }
                cb.onDone(finalText.isEmpty() ? "(stopped after several steps)" : finalText);
            } catch (Exception e) {
                cb.onError(e.getMessage() == null ? e.toString() : e.getMessage());
            }
        }, "wear-agent").start();
    }

    private static String run(Store st, String name, JSONObject in) {
        switch (name) {
            case "remember":
                st.addMemory(in.optString("note"));
                return "remembered";
            case "recall": {
                String q = in.optString("query", "").toLowerCase(Locale.US);
                String all = st.memoriesText(200);
                if (all.isEmpty()) return "(nothing remembered yet)";
                if (q.isEmpty()) return st.memoriesText(30);
                StringBuilder sb = new StringBuilder();
                for (String line : all.split("\n")) if (line.toLowerCase(Locale.US).contains(q)) sb.append(line).append("\n");
                return sb.length() == 0 ? "(no memory matches)" : sb.toString();
            }
            default:
                return "unknown tool: " + name;
        }
    }

    private static JSONArray tools() throws Exception {
        JSONArray a = new JSONArray();
        a.put(new JSONObject().put("type", "web_search_20260209").put("name", "web_search").put("max_uses", 3));
        a.put(new JSONObject().put("name", "remember")
                .put("description", "Save something worth remembering long-term (promise, preference, fact).")
                .put("input_schema", new JSONObject().put("type", "object")
                        .put("properties", new JSONObject().put("note", new JSONObject().put("type", "string")))
                        .put("required", new JSONArray().put("note"))));
        a.put(new JSONObject().put("name", "recall")
                .put("description", "Search what you've remembered about the user.")
                .put("input_schema", new JSONObject().put("type", "object")
                        .put("properties", new JSONObject().put("query", new JSONObject().put("type", "string")))));
        return a;
    }

    private static JSONObject post(String key, JSONObject body) {
        try {
            HttpsURLConnection c = (HttpsURLConnection) new URL(URL).openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(20000);
            c.setReadTimeout(120000);
            c.setRequestProperty("content-type", "application/json");
            c.setRequestProperty("x-api-key", key);
            c.setRequestProperty("anthropic-version", "2023-06-01");
            try (OutputStream os = c.getOutputStream()) { os.write(body.toString().getBytes("UTF-8")); }
            int code = c.getResponseCode();
            InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
            StringBuilder sb = new StringBuilder();
            if (in != null) { byte[] buf = new byte[8192]; int n; while ((n = in.read(buf)) > 0) sb.append(new String(buf, 0, n, "UTF-8")); }
            c.disconnect();
            if (code >= 400) {
                String msg = sb.toString();
                try { msg = new JSONObject(msg).getJSONObject("error").optString("message", msg); } catch (Exception ignored) {}
                return new JSONObject().put("__error", "Claude API " + code + ": " + msg);
            }
            return new JSONObject(sb.toString());
        } catch (Exception e) {
            try { return new JSONObject().put("__error", "network: " + e.getMessage()); } catch (Exception x) { return new JSONObject(); }
        }
    }
}
