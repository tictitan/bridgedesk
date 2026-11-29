// Aria relay — a Cloudflare Worker + Durable Object that lets Aria devices reach a hub with no
// fixed IP, port forwarding or VPN.
//
// The relay is a *dumb byte pipe*. A hub keeps one outbound "control" WebSocket open. When a phone
// (or another hub) wants to connect, it opens a "connect" WebSocket; the relay tells the hub, the hub
// opens a matching "data" WebSocket, and the relay pipes binary frames between the two. The bytes are
// the hub's own pinned-TLS session, so the relay (and Cloudflare) only ever see ciphertext; the
// access key, certificate pinning and optional Google sign-in still apply end to end.
//
//   hub control : GET /v1/hub/<hubId>?s=<hubSecret>&j=<joinToken>          (WebSocket)
//   client      : GET /v1/connect/<hubId>?t=<joinToken>                     (WebSocket)
//   hub data    : GET /v1/data/<hubId>/<connId>?s=<hubSecret>               (WebSocket)
//
// The first hub to register a hubId owns it (only sha-256 hashes of its secret and join token are
// stored). Connections are accepted with the WebSocket Hibernation API, so an idle hub costs nothing.

const ID_RE = /^[a-z0-9]{16,64}$/;
const CONN_RE = /^[a-f0-9]{16}$/;
const MAX_CONNS = 48;          // concurrent client connections per hub
const MAX_PENDING = 256 * 1024; // bytes buffered while the hub opens the data socket

export default {
  async fetch(req, env) {
    const url = new URL(req.url);
    const parts = url.pathname.split("/").filter(Boolean);
    if (parts.length === 0) return new Response("Aria relay is running.\n", { headers: { "content-type": "text/plain" } });
    if (parts[0] !== "v1" || parts.length < 3) return new Response("not found", { status: 404 });
    const hubId = parts[2];
    if (!ID_RE.test(hubId)) return new Response("bad hub id", { status: 400 });
    if (req.headers.get("Upgrade")?.toLowerCase() !== "websocket") return new Response("websocket required", { status: 426 });
    const stub = env.ROOMS.get(env.ROOMS.idFromName(hubId));
    return stub.fetch(req);
  },
};

async function sha256(s) {
  const d = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(s || ""));
  return [...new Uint8Array(d)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

function eq(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || a.length !== b.length) return false;
  let r = 0;
  for (let i = 0; i < a.length; i++) r |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return r === 0;
}

function randHex(n) {
  const b = new Uint8Array(n);
  crypto.getRandomValues(b);
  return [...b].map((x) => x.toString(16).padStart(2, "0")).join("");
}

export class Room {
  constructor(ctx, env) {
    this.ctx = ctx;
    this.pending = new Map(); // connId -> [ArrayBuffer|string] waiting for the hub's data socket
    // Keep-alives answered by the edge without waking the object.
    ctx.setWebSocketAutoResponse(new WebSocketRequestResponsePair("ping", "pong"));
  }

  tagOf(ws) {
    const t = this.ctx.getTags(ws);
    return t && t.length ? t[0] : "";
  }

  one(tag) {
    const a = this.ctx.getWebSockets(tag);
    return a.length ? a[0] : null;
  }

  accept(tag) {
    const pair = new WebSocketPair();
    this.ctx.acceptWebSocket(pair[1], [tag]);
    return { client: pair[0], server: pair[1] };
  }

  async fetch(req) {
    const url = new URL(req.url);
    const parts = url.pathname.split("/").filter(Boolean); // v1, kind, hubId, [connId]
    const kind = parts[1];
    const q = url.searchParams;

    if (kind === "hub") {
      const s = q.get("s"), j = q.get("j");
      if (!s || s.length < 24 || !j || j.length < 16) return new Response("secret and join token required", { status: 400 });
      const sh = await sha256(s);
      const owner = await this.ctx.storage.get("secret");
      if (owner && !eq(owner, sh)) return new Response("this hub id belongs to another hub", { status: 403 });
      if (!owner) await this.ctx.storage.put("secret", sh);
      await this.ctx.storage.put("join", await sha256(j));
      for (const old of this.ctx.getWebSockets("h")) { try { old.close(4000, "replaced"); } catch {} }
      const { client } = this.accept("h");
      return new Response(null, { status: 101, webSocket: client });
    }

    if (kind === "connect") {
      const join = await this.ctx.storage.get("join");
      if (!join || !eq(join, await sha256(q.get("t")))) return new Response("unknown hub or wrong token", { status: 403 });
      const hub = this.one("h");
      if (!hub) return new Response("hub offline", { status: 503 });
      const live = this.ctx.getWebSockets().filter((w) => this.tagOf(w).startsWith("c:")).length;
      if (live >= MAX_CONNS) return new Response("too many connections", { status: 429 });
      const id = randHex(8);
      const { client } = this.accept("c:" + id);
      this.pending.set(id, []);
      try { hub.send(JSON.stringify({ open: id })); } catch {}
      return new Response(null, { status: 101, webSocket: client });
    }

    if (kind === "data") {
      const id = parts[3] || "";
      if (!CONN_RE.test(id)) return new Response("bad connection id", { status: 400 });
      const owner = await this.ctx.storage.get("secret");
      if (!owner || !eq(owner, await sha256(q.get("s")))) return new Response("forbidden", { status: 403 });
      const peer = this.one("c:" + id);
      if (!peer) return new Response("client already gone", { status: 410 });
      const { client, server } = this.accept("d:" + id);
      const buf = this.pending.get(id) || [];
      this.pending.delete(id);
      for (const m of buf) { try { server.send(m); } catch {} }
      return new Response(null, { status: 101, webSocket: client });
    }

    return new Response("not found", { status: 404 });
  }

  async webSocketMessage(ws, msg) {
    const tag = this.tagOf(ws);
    if (tag === "h") return; // hub control: nothing to do beyond keep-alive
    const id = tag.slice(2);
    if (tag.startsWith("c:")) {
      const d = this.one("d:" + id);
      if (d) { try { d.send(msg); } catch {} return; }
      const buf = this.pending.get(id);
      if (!buf) { try { ws.close(1011, "hub did not answer"); } catch {} return; }
      const size = buf.reduce((n, m) => n + (m.byteLength ?? m.length), 0);
      if (size > MAX_PENDING) { try { ws.close(1009, "too much data before hub answered"); } catch {} return; }
      buf.push(msg);
    } else if (tag.startsWith("d:")) {
      const c = this.one("c:" + id);
      if (c) { try { c.send(msg); } catch {} }
    }
  }

  async webSocketClose(ws, code, reason) {
    this.closePartner(ws, code, reason);
  }

  async webSocketError(ws) {
    this.closePartner(ws, 1011, "error");
  }

  closePartner(ws, code, reason) {
    const tag = this.tagOf(ws);
    try { ws.close(code === 1005 || code === 1006 ? 1000 : code, reason || ""); } catch {}
    if (!tag || tag === "h") return;
    const id = tag.slice(2);
    this.pending.delete(id);
    const other = this.one((tag.startsWith("c:") ? "d:" : "c:") + id);
    if (other) { try { other.close(1000, "peer closed"); } catch {} }
  }
}
