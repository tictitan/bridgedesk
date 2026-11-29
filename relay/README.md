# Aria relay (Cloudflare Worker)

Lets every Aria/BridgeDesk device reach your hubs from any network, with no fixed IP, port forwarding or VPN. It runs on **your** Cloudflare account, and the free plan is enough.

```
phone ──wss──► relay (Worker + Durable Object) ◄──wss── hub (outbound only)
        └──────────── pinned TLS to the hub, end to end ────────────┘
```

* The hub keeps one outbound **control** WebSocket: `/v1/hub/<id>?s=<secret>&j=<join>`.
* A client opens **connect**: `/v1/connect/<id>?t=<join>`. The relay tells the hub, the hub opens a matching **data** socket (`/v1/data/<id>/<conn>?s=<secret>`), and the relay pipes binary frames between the two.
* The bytes are the hub's own TLS session. The relay never sees your access key or data.
* The first hub to register an id owns it. Only SHA-256 hashes of its secret and join token are stored.
* Idle connections use the WebSocket Hibernation API. Keep-alive `ping`s are answered at the edge without waking the Durable Object.

## Deploy

```sh
npm install
npx wrangler login      # opens the browser once
npx wrangler deploy     # → https://aria-relay.<your-subdomain>.workers.dev
```

Then on each PC run `BridgeDesk relay https://aria-relay.<you>.workers.dev` and restart. You can also use the dashboard: **Settings → Anywhere access**.

## Test

```sh
npx wrangler dev --port 18799 &
RELAY=http://127.0.0.1:18799 npm test        # or RELAY=https://aria-relay.<you>.workers.dev
```

The test checks auth (wrong token, hub-id takeover, wrong secret), buffering before the hub answers, a 60 KB frame in each direction, close propagation and the edge keep-alive.

## Limits (Workers Free)

Durable Objects on the free plan allow 100k requests a day. Each incoming WebSocket message counts as 1/20 of a request. Chats, files and notifications hardly register. Hours of full-screen remote desktop a day can use up the allowance; the Workers Paid plan removes that limit.
