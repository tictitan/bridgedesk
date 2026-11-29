package com.bridgedesk.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keyless web access for brains that have no built-in search (the offline model, Gemini):
 * search via DuckDuckGo's HTML endpoint (Wikipedia as a fallback), and page reading that turns
 * HTML into plain text. Only the query / URL leaves the phone; no account or API key.
 */
final class WebTools {
    private WebTools() {}

    private static final String UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36";
    private static final int MAX_RESULTS = 6;
    private static final int MAX_PAGE_CHARS = 6000;

    static String search(String q) {
        q = q == null ? "" : q.trim();
        if (q.isEmpty()) return "error: empty query";
        try {
            String r = duck(q);
            if (r != null) return r;
        } catch (Exception ignored) {}
        try {
            String r = bing(q);
            if (r != null) return r;
        } catch (Exception ignored) {}
        try {
            String r = wiki(q);
            if (r != null) return r;
        } catch (Exception e) {
            return "search failed: " + e.getMessage() + " (is the phone online?)";
        }
        return "no results for: " + q;
    }

    private static final Pattern DDG_RESULT = Pattern.compile(
            "<a[^>]*class=\"result__a\"[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>(.*?)(?=<a[^>]*class=\"result__a\"|$)",
            Pattern.DOTALL);
    private static final Pattern DDG_SNIPPET = Pattern.compile("class=\"result__snippet\"[^>]*>(.*?)</a>", Pattern.DOTALL);

    private static String duck(String q) throws Exception {
        String html = fetch("https://html.duckduckgo.com/html/", "q=" + URLEncoder.encode(q, "UTF-8"), 300_000);
        Matcher m = DDG_RESULT.matcher(html);
        StringBuilder sb = new StringBuilder();
        int n = 0;
        while (m.find() && n < MAX_RESULTS) {
            String link = realLink(decode(m.group(1)));
            if (link.contains("duckduckgo.com/y.js")) continue; // ads
            String title = text(m.group(2));
            Matcher s = DDG_SNIPPET.matcher(m.group(3));
            String snip = s.find() ? text(s.group(1)) : "";
            n++;
            sb.append(n).append(". ").append(title).append("\n   ").append(link);
            if (!snip.isEmpty()) sb.append("\n   ").append(snip);
            sb.append("\n");
        }
        return n == 0 ? null : sb.toString().trim();
    }

    /** DuckDuckGo wraps links as //duckduckgo.com/l/?uddg=<real>. */
    private static String realLink(String href) {
        try {
            int i = href.indexOf("uddg=");
            if (i >= 0) {
                String v = href.substring(i + 5);
                int amp = v.indexOf('&'); if (amp >= 0) v = v.substring(0, amp);
                return URLDecoder.decode(v, "UTF-8");
            }
        } catch (Exception ignored) {}
        return href.startsWith("//") ? "https:" + href : href;
    }

    private static final Pattern BING_BLOCK = Pattern.compile("<li class=\"b_algo\"(.*?)</li>", Pattern.DOTALL);
    private static final Pattern HREF = Pattern.compile("<a [^>]*href=\"(https?://[^\"]+)\"");
    private static final Pattern H2 = Pattern.compile("<h2[^>]*>(.*?)</h2>", Pattern.DOTALL);
    private static final Pattern PARA = Pattern.compile("<p[^>]*>(.*?)</p>", Pattern.DOTALL);

    private static String bing(String q) throws Exception {
        String html = fetch("https://www.bing.com/search?setlang=en&q=" + URLEncoder.encode(q, "UTF-8"), null, 600_000);
        Matcher m = BING_BLOCK.matcher(html);
        StringBuilder sb = new StringBuilder();
        int n = 0;
        while (m.find() && n < MAX_RESULTS) {
            String b = m.group(1), link = null;
            Matcher h = HREF.matcher(b);
            while (h.find()) { String u = bingLink(decode(h.group(1))); if (!u.contains("bing.com/")) { link = u; break; } }
            Matcher t = H2.matcher(b);
            if (link == null || !t.find()) continue;
            Matcher p = PARA.matcher(b);
            String snip = p.find() ? text(p.group(1)) : "";
            n++;
            sb.append(n).append(". ").append(text(t.group(1))).append("\n   ").append(link);
            if (!snip.isEmpty()) sb.append("\n   ").append(snip);
            sb.append("\n");
        }
        return n == 0 ? null : sb.toString().trim();
    }

    /** Bing sometimes wraps links as bing.com/ck/a?...&u=a1<base64url>. */
    private static String bingLink(String href) {
        try {
            if (href.contains("bing.com/ck/a")) {
                int i = href.indexOf("&u=a1");
                if (i >= 0) {
                    String v = href.substring(i + 5); int amp = v.indexOf('&'); if (amp >= 0) v = v.substring(0, amp);
                    return new String(android.util.Base64.decode(v, android.util.Base64.URL_SAFE | android.util.Base64.NO_PADDING | android.util.Base64.NO_WRAP), "UTF-8");
                }
            }
        } catch (Throwable ignored) {}
        return href;
    }

    private static String wiki(String q) throws Exception {
        String body = fetch("https://en.wikipedia.org/w/api.php?action=query&list=search&format=json&srlimit=5&srsearch="
                + URLEncoder.encode(q, "UTF-8"), null, 200_000);
        JSONArray a = new JSONObject(body).getJSONObject("query").getJSONArray("search");
        if (a.length() == 0) return null;
        StringBuilder sb = new StringBuilder("(Wikipedia results)\n");
        for (int i = 0; i < a.length(); i++) {
            JSONObject r = a.getJSONObject(i);
            String t = r.optString("title");
            sb.append(i + 1).append(". ").append(t).append("\n   https://en.wikipedia.org/wiki/")
              .append(URLEncoder.encode(t.replace(' ', '_'), "UTF-8")).append("\n   ")
              .append(text(r.optString("snippet"))).append("\n");
        }
        return sb.toString().trim();
    }

    static String read(String url) {
        url = url == null ? "" : url.trim();
        if (url.isEmpty()) return "error: no url";
        if (!url.startsWith("http")) url = "https://" + url;
        try {
            String html = fetch(url, null, 1_500_000);
            String title = "";
            Matcher t = Pattern.compile("<title[^>]*>(.*?)</title>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE).matcher(html);
            if (t.find()) title = text(t.group(1));
            String body = html;
            Matcher main = Pattern.compile("<(article|main)[^>]*>(.*?)</\\1>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE).matcher(html);
            if (main.find() && main.group(2).length() > 1500) body = main.group(2);
            body = body.replaceAll("(?is)<(script|style|noscript|svg|nav|footer|header|form|iframe)[^>]*>.*?</\\1>", " ")
                       .replaceAll("(?is)<!--.*?-->", " ")
                       .replaceAll("(?i)<(br|/p|/div|/li|/h[1-6]|/tr)[^>]*>", "\n");
            String txt = text(body).replaceAll("[ \\t\\x0B\\f\\r]+", " ").replaceAll("\\s*\\n\\s*", "\n").replaceAll("\n{3,}", "\n\n").trim();
            if (txt.length() > MAX_PAGE_CHARS) txt = txt.substring(0, MAX_PAGE_CHARS) + "…(truncated)";
            return (title.isEmpty() ? "" : title + "\n" + url + "\n\n") + (txt.isEmpty() ? "(page has no readable text)" : txt);
        } catch (Exception e) {
            return "couldn't open " + url + ": " + e.getMessage();
        }
    }

    /** Honest UA for sites (e.g. Wikipedia) that refuse browser-looking bots. */
    private static final String BOT_UA = "Aria/1.1 (Android personal assistant)";

    private static String fetch(String url, String postForm, int maxBytes) throws Exception {
        boolean wiki = url.contains("wikipedia.org/") || url.contains("wikimedia.org/");
        try {
            return fetch(url, postForm, maxBytes, wiki ? BOT_UA : UA);
        } catch (Exception e) {
            String m = String.valueOf(e.getMessage());
            if (!wiki && (m.equals("HTTP 403") || m.equals("HTTP 429"))) return fetch(url, postForm, maxBytes, BOT_UA);
            throw e;
        }
    }

    private static String fetch(String url, String postForm, int maxBytes, String ua) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(12000); c.setReadTimeout(20000);
        c.setRequestProperty("User-Agent", ua);
        c.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8");
        c.setRequestProperty("Accept-Language", "en-US,en;q=0.8");
        if (postForm != null) {
            c.setRequestMethod("POST"); c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            try (OutputStream os = c.getOutputStream()) { os.write(postForm.getBytes("UTF-8")); }
        }
        int code = c.getResponseCode();
        if (code >= 400) { c.disconnect(); throw new Exception("HTTP " + code); }
        String ct = c.getContentType() == null ? "" : c.getContentType().toLowerCase();
        if (!ct.isEmpty() && !(ct.contains("text") || ct.contains("html") || ct.contains("json") || ct.contains("xml"))) {
            c.disconnect(); throw new Exception("not a web page (" + ct + ")");
        }
        String cs = "UTF-8";
        int i = ct.indexOf("charset="); if (i >= 0) cs = ct.substring(i + 8).split("[;\\s]")[0].replace("\"", "");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = c.getInputStream()) {
            byte[] buf = new byte[16384]; int n;
            while ((n = in.read(buf)) > 0 && out.size() < maxBytes) out.write(buf, 0, n);
        } finally { c.disconnect(); }
        try { return out.toString(cs); } catch (Exception e) { return out.toString("UTF-8"); }
    }

    private static final Pattern TAG = Pattern.compile("<(?:[^>\"']++|\"[^\"]*+\"|'[^']*+')*+>");

    /** Strip tags and decode common HTML entities. */
    private static String text(String html) {
        // Quote-aware so attribute values containing '>' (JSON in data-* attrs) don't leak through.
        String s = TAG.matcher(html).replaceAll("");
        return decode(s).trim();
    }

    private static String decode(String s) {
        s = s.replace("&nbsp;", " ").replace("&quot;", "\"").replace("&#39;", "'").replace("&#x27;", "'")
             .replace("&apos;", "'").replace("&lt;", "<").replace("&gt;", ">").replace("&mdash;", "—")
             .replace("&ndash;", "–").replace("&hellip;", "…");
        Matcher m = Pattern.compile("&#(x?)([0-9a-fA-F]+);").matcher(s);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String rep;
            try { rep = new String(Character.toChars(Integer.parseInt(m.group(2), m.group(1).isEmpty() ? 10 : 16))); }
            catch (Exception e) { rep = ""; }
            m.appendReplacement(sb, Matcher.quoteReplacement(rep));
        }
        m.appendTail(sb);
        return sb.toString().replace("&amp;", "&");
    }
}
