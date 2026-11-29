// End-to-end check of the relay against `wrangler dev` (or a deployed URL):
//   RELAY=http://127.0.0.1:8799 node test/relay.test.mjs
// Simulates a hub (control + data sockets) and a client, and checks bytes flow both ways.
import assert from "node:assert/strict";

const base = (process.env.RELAY || "http://127.0.0.1:8799").replace(/^http/, "ws");
const rnd = (n) => [...crypto.getRandomValues(new Uint8Array(n))].map((b) => b.toString(16).padStart(2, "0")).join("");
const hubId = rnd(12);
const secret = rnd(16);
const join = rnd(12);

function open(url) {
  return new Promise((res, rej) => {
    const ws = new WebSocket(url);
    ws.binaryType = "arraybuffer";
    ws.onopen = () => res(ws);
    ws.onerror = (e) => rej(new Error("ws error " + url.split("?")[0]));
  });
}
function next(ws) {
  return new Promise((res) => ws.addEventListener("message", (e) => res(e.data), { once: true }));
}
async function expectRefused(url, what) {
  try { const ws = await open(url); ws.close(); assert.fail(what + " should have been refused"); }
  catch (e) { if (e.code === "ERR_ASSERTION") throw e; }
}

await expectRefused(`${base}/v1/connect/${hubId}?t=${join}`, "connect before hub registered");

const control = await open(`${base}/v1/hub/${hubId}?s=${secret}&j=${join}`);
const opened = next(control);

await expectRefused(`${base}/v1/connect/${hubId}?t=wrongtoken0000000`, "wrong join token");
await expectRefused(`${base}/v1/hub/${hubId}?s=${rnd(16)}&j=${join}`, "hub id takeover");

const client = await open(`${base}/v1/connect/${hubId}?t=${join}`);
client.send(new Uint8Array([1, 2, 3, 4]).buffer); // sent before the hub's data socket exists: must be buffered
const { open: connId } = JSON.parse(await opened);
assert.match(connId, /^[a-f0-9]{16}$/);

await expectRefused(`${base}/v1/data/${hubId}/${connId}?s=${rnd(16)}`, "data socket with wrong secret");
const data = await open(`${base}/v1/data/${hubId}/${connId}?s=${secret}`);
const first = new Uint8Array(await next(data));
assert.deepEqual([...first], [1, 2, 3, 4]);

const big = crypto.getRandomValues(new Uint8Array(60000));
const gotAtClient = next(client);
data.send(big.buffer);
assert.deepEqual(new Uint8Array(await gotAtClient), big);

const gotAtHub = next(data);
client.send(new Uint8Array([9, 9]).buffer);
assert.deepEqual([...new Uint8Array(await gotAtHub)], [9, 9]);

const closed = new Promise((res) => (data.onclose = () => res(true)));
client.close();
assert.equal(await closed, true);

// ping keep-alive is answered by the edge
const pong = next(control);
control.send("ping");
assert.equal(await pong, "pong");
control.close();
console.log("relay ok: auth, buffering, both directions, close propagation, keep-alive");
