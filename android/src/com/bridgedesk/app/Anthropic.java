package com.bridgedesk.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import javax.net.ssl.HttpsURLConnection;

/**
 * Standalone on-device assistant: talks to the Anthropic Messages API directly (no PC), running
 * the agentic tool-use loop in the app with {@link StandaloneTools}. Reads run free; change tools
 * block on an Allow/Deny card via the Gate. The API key lives only in the Android Keystore.
 *
 * Non-streaming per round: each round returns text + any tool calls, which we render as activity;
 * the loop continues while Claude keeps calling tools, so the chat still shows live progress.
 */
public class Anthropic {
    private static final String URL = "https://api.anthropic.com/v1/messages";
    private static final String VERSION = "2023-06-01";
    private static final int MAX_ROUNDS = 12;

    public interface Listener {
        void onDelta(String text);
        void onTool(String name);
        void onToolResult(String text);
        void onDone(String text);
        void onError(String message);
    }
    /** Blocking Allow/Deny for a change tool. Returns true to allow. */
    public interface Gate { boolean allow(String tool, String inputJson); }

    private static final String PERSONA =
            "You are Aria, the user's personal assistant, running directly on their phone. You can act "
          + "with the phone's own tools (files, shell, clipboard, notifications, SMS/calls), search the "
          + "web, read the calendar, and — when Gmail is connected — search/read/send email "
          + "(email_search, email_read, email_send). You can also set alarms/timers, add calendar "
          + "events, and keep a long-term memory: when the user shares a promise, preference, name, "
          + "date or detail worth keeping, call remember; use recall to look it up. Keep replies short.\n"
          + "You can operate ANY app like a person would: open_app, read_screen (numbered elements), "
          + "tap (by id or text), type_text, scroll, press (back/home/…), and share_to_app (e.g. hand text "
          + "to the Claude app). Work step by step: read_screen, do ONE action, read_screen again to "
          + "confirm, repeat. Prefer the direct tools (email_*, send_sms, set_alarm…) when one fits.\n"
          + "Safety: reading is free; anything that CHANGES things (taps, typing, sharing, write_file, "
          + "run_sh, set_clipboard, send_sms, dial, sending email) asks the user to Allow or Deny — if denied, "
          + "stop and say so. Never enter passwords, PINs, 2FA codes or card numbers, never complete a "
          + "purchase, payment, transfer, deletion or account change unless the user explicitly asked for "
          + "exactly that, and stop and ask if a screen looks like a login, payment or security prompt.";

    /** Persona plus what Aria has remembered about the user (so it carries across chats). */
    private static String systemPrompt(Store st) {
        String mem = st.memoriesText(40);
        return mem.isEmpty() ? PERSONA : PERSONA + "\n\nWhat you remember about the user:\n" + mem;
    }

    private final JSONArray messages = new JSONArray(); // conversation so far

    private final JSONArray local = new JSONArray();    // offline-model conversation (OpenAI format)

    public synchronized void reset() {
        while (messages.length() > 0) messages.remove(0);
        while (local.length() > 0) local.remove(0);
    }

    /** True when the last/next turn runs on the offline on-device model. */
    public static boolean offlineNow(Context ctx, Store st) { return LocalLlm.shouldUse(ctx, st); }

    // Optional allow-list of tool names (e.g. background listening may only remember/notify).
    private java.util.Set<String> only;
    public Anthropic onlyTools(String... names) { only = new java.util.HashSet<>(java.util.Arrays.asList(names)); return this; }

    private JSONArray tools() {
        JSONArray all = StandaloneTools.schemas();
        if (only == null) return all;
        JSONArray out = new JSONArray();
        for (int i = 0; i < all.length(); i++) {
            JSONObject t = all.optJSONObject(i);
            if (t != null && only.contains(t.optString("name"))) out.put(t);
        }
        return out;
    }

    /** Run one user turn to completion on a background thread. */
    public void ask(final Context ctx, final Store st, final String prompt, final Listener cb, final Gate gate) {
        new Thread(() -> {
            try {
                if (LocalLlm.shouldUse(ctx, st)) { askLocal(ctx, st, prompt, cb, gate); return; }
                String key = st.apiKey();
                if (key.isEmpty()) { cb.onError("No brain yet — add an Anthropic key or download the offline model in ⚙ → Assistant."); return; }
                synchronized (this) { messages.put(new JSONObject().put("role", "user").put("content", prompt)); }

                String finalText = "";
                for (int round = 0; round < MAX_ROUNDS; round++) {
                    JSONObject body = new JSONObject()
                            .put("model", st.model())
                            .put("max_tokens", 16000)
                            .put("system", systemPrompt(st))
                            .put("messages", messages)
                            .put("tools", tools());
                    JSONObject resp = post(key, body);
                    if (resp.has("__error")) {
                        String err = resp.optString("__error");
                        // Auto: no internet / Claude unreachable on the first round → answer offline instead.
                        if (round == 0 && err.startsWith("network:") && "auto".equals(st.brain()) && LocalLlm.ready(ctx, st)) {
                            synchronized (this) { messages.remove(messages.length() - 1); }
                            askLocal(ctx, st, prompt, cb, gate);
                            return;
                        }
                        cb.onError(err); return;
                    }

                    JSONArray content = resp.optJSONArray("content");
                    String stop = resp.optString("stop_reason", "");
                    if (content == null) { cb.onError("empty response"); return; }

                    // Render this round and collect any tool results.
                    JSONArray toolResults = new JSONArray();
                    for (int i = 0; i < content.length(); i++) {
                        JSONObject b = content.getJSONObject(i);
                        String type = b.optString("type");
                        if ("text".equals(type)) {
                            String t = b.optString("text");
                            if (!t.isEmpty()) { finalText = t; cb.onDelta(t); }
                        } else if ("tool_use".equals(type)) {
                            String name = b.optString("name");
                            JSONObject input = b.optJSONObject("input");
                            if (input == null) input = new JSONObject();
                            cb.onTool(name);
                            String out;
                            if (only != null && !only.contains(name)) {
                                out = "That tool isn't available here.";
                            } else if (StandaloneTools.isChange(name) && !gate.allow(name, input.toString())) {
                                out = "Denied by the user.";
                            } else {
                                out = StandaloneTools.execute(ctx, st, name, input);
                            }
                            cb.onToolResult(snippet(out));
                            toolResults.put(new JSONObject()
                                    .put("type", "tool_result")
                                    .put("tool_use_id", b.optString("id"))
                                    .put("content", out));
                        } else if ("server_tool_use".equals(type)) {
                            cb.onTool(b.optString("name", "web_search"));
                        }
                    }

                    // Keep Claude's turn verbatim (tool_use + any thinking blocks) for the next round.
                    synchronized (this) { messages.put(new JSONObject().put("role", "assistant").put("content", content)); }

                    if ("tool_use".equals(stop)) {
                        synchronized (this) { messages.put(new JSONObject().put("role", "user").put("content", toolResults)); }
                        continue; // let Claude see the results
                    }
                    if ("pause_turn".equals(stop)) {
                        continue; // server tool (web search) still working — resend to continue
                    }
                    if ("refusal".equals(stop)) { cb.onDone(finalText.isEmpty() ? "(declined)" : finalText); return; }
                    cb.onDone(finalText); // end_turn / max_tokens
                    return;
                }
                cb.onDone(finalText.isEmpty() ? "(stopped after several steps)" : finalText);
            } catch (Exception e) {
                cb.onError(e.getMessage() == null ? e.toString() : e.getMessage());
            }
        }, "anthropic").start();
    }

    // ---------------- offline: the on-device model (llama.cpp) ----------------
    private static final int LOCAL_HISTORY_CHARS = 14000; // ~4k tokens, leaves room in the 8k context
    private static final int LOCAL_TOOL_OUT = 3000;

    private void askLocal(Context ctx, Store st, String prompt, Listener cb, Gate gate) throws Exception {
        LocalLlm.ensure(ctx, st, () -> cb.onTool("loading offline brain"));
        synchronized (this) { local.put(new JSONObject().put("role", "user").put("content", prompt)); }
        JSONArray oaTools = LocalLlm.openAiTools(tools(), only);
        String sys = systemPrompt(st) + "\n\nYou are running OFFLINE on the phone's own model: no web search. "
                + "Use a tool only when it clearly helps; otherwise just answer briefly.";
        String finalText = "";
        for (int round = 0; round < MAX_ROUNDS; round++) {
            JSONArray msgs = new JSONArray().put(new JSONObject().put("role", "system").put("content", sys));
            synchronized (this) { trimLocal(); for (int i = 0; i < local.length(); i++) msgs.put(local.get(i)); }
            JSONObject body = new JSONObject()
                    .put("messages", msgs)
                    .put("temperature", 0.3)
                    .put("max_tokens", 1024)
                    .put("chat_template_kwargs", new JSONObject().put("enable_thinking", false));
            if (oaTools.length() > 0) body.put("tools", oaTools);
            JSONObject resp = LocalLlm.chat(body);
            JSONObject msg = resp.getJSONArray("choices").getJSONObject(0).getJSONObject("message");
            String text = msg.optString("content", "");
            if ("null".equals(text)) text = "";
            text = text.replaceAll("(?s)<think>.*?</think>", "").trim();
            if (!text.isEmpty()) { finalText = text; cb.onDelta(text); }
            JSONArray calls = msg.optJSONArray("tool_calls");
            JSONObject keep = new JSONObject().put("role", "assistant").put("content", text);
            if (calls != null && calls.length() > 0) keep.put("tool_calls", calls);
            synchronized (this) { local.put(keep); }
            if (calls == null || calls.length() == 0) { cb.onDone(finalText); return; }
            for (int i = 0; i < calls.length(); i++) {
                JSONObject call = calls.getJSONObject(i);
                JSONObject fn = call.optJSONObject("function");
                String name = fn == null ? "" : fn.optString("name");
                JSONObject input;
                try { input = new JSONObject(fn == null ? "{}" : fn.optString("arguments", "{}")); } catch (Exception e) { input = new JSONObject(); }
                cb.onTool(name);
                String out;
                if (!LocalLlm.TOOLS.contains(name) || (only != null && !only.contains(name))) out = "That tool isn't available here.";
                else if (StandaloneTools.isChange(name) && !gate.allow(name, input.toString())) out = "Denied by the user.";
                else out = StandaloneTools.execute(ctx, st, name, input);
                cb.onToolResult(snippet(out));
                if (out != null && out.length() > LOCAL_TOOL_OUT) out = out.substring(0, LOCAL_TOOL_OUT) + "…(truncated)";
                synchronized (this) {
                    local.put(new JSONObject().put("role", "tool").put("tool_call_id", call.optString("id")).put("content", out == null ? "" : out));
                }
            }
        }
        cb.onDone(finalText.isEmpty() ? "(stopped after several steps)" : finalText);
    }

    /** Drop the oldest turns so the offline model's small context isn't overrun. */
    private void trimLocal() {
        // Remove whole earlier exchanges (user → … up to the next user); the current one is always kept.
        while (local.toString().length() > LOCAL_HISTORY_CHARS) {
            int next = -1;
            for (int i = 1; i < local.length(); i++) if ("user".equals(local.optJSONObject(i).optString("role"))) { next = i; break; }
            if (next <= 0) break;
            for (int i = 0; i < next; i++) local.remove(0);
        }
    }

    private JSONObject post(String key, JSONObject body) {
        try {
            HttpsURLConnection c = (HttpsURLConnection) new URL(URL).openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(20000);
            c.setReadTimeout(180000);
            c.setRequestProperty("content-type", "application/json");
            c.setRequestProperty("x-api-key", key);
            c.setRequestProperty("anthropic-version", VERSION);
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

    private static String snippet(String s) {
        if (s == null) return "";
        s = s.trim().replace("\n", " ");
        return s.length() > 160 ? s.substring(0, 160) + "…" : s;
    }
}
