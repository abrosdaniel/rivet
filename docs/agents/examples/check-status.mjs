import { readStatus } from "./status.mjs";
import assert from "node:assert/strict";

const origin = "http://127.0.0.1:24464";
if (process.argv.includes("--live")) {
  try {
    console.log(await readStatus(process.env.RIVET_ORIGIN || origin, process.env.RIVET_API_KEY));
  } catch (error) {
    const message = String(error.message);
    console.error(/^(HTTP_\d{3}|INVALID_ORIGIN|MISSING_KEY|INVALID_RESPONSE|UNAVAILABLE)$/.test(message)
      ? message : "REQUEST_FAILED");
    process.exitCode = 1;
  }
} else {
  const info = { apiVersion: 1, capabilities: ["server.status"] };
  const snapshot = { status: { onlinePlayers: 0, maximumPlayers: 20, maintenance: false } };
  const check = (status, data) => readStatus(origin, "fixture", async (url, options) => {
    assert.equal(options.headers.Authorization, "Bearer fixture");
    assert.equal(options.redirect, "error");
    if (url.pathname === "/api/v1/capabilities") return Response.json(info);
    assert.equal(url.pathname, "/api/v1/server/status");
    return Response.json(data, { status });
  });
  assert.deepEqual(await check(200, snapshot), { online: 0, max: 20, maintenance: false });
  for (const code of [401, 403, 429, 503])
    await assert.rejects(check(code, {}), new RegExp("HTTP_" + code));
  await assert.rejects(check(200, {}), /INVALID_RESPONSE/);
  await assert.rejects(readStatus(origin, "fixture", async () =>
    Response.json({ apiVersion: 1, capabilities: [] })), /UNAVAILABLE/);
  console.log("OK");
}
