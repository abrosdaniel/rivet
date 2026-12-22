// Run on a trusted backend with Node.js 22+. No dependencies.
export async function readStatus(origin, key, request = fetch) {
  const url = new URL(origin);
  const local = url.protocol === "http:" && ["127.0.0.1", "[::1]"].includes(url.hostname);
  if ((!local && url.protocol !== "https:") || url.username || url.password ||
      url.pathname !== "/" || url.search || url.hash) throw new Error("INVALID_ORIGIN");
  if (!key?.trim()) throw new Error("MISSING_KEY");

  async function get(path) {
    const response = await request(new URL("/api/v1/" + path, url), {
      headers: { Authorization: "Bearer " + key.trim() },
      redirect: "error", signal: AbortSignal.timeout(5000)
    });
    if (!response.ok) throw new Error("HTTP_" + response.status);
    return response.json();
  }

  const info = await get("capabilities");
  if (info?.apiVersion !== 1 || !Array.isArray(info.capabilities) ||
      !info.capabilities.includes("server.status")) throw new Error("UNAVAILABLE");
  const { status } = await get("server/status");
  const count = value => Number.isSafeInteger(value) && value >= 0;
  if (!count(status?.onlinePlayers) || !count(status?.maximumPlayers) ||
      typeof status.maintenance !== "boolean") throw new Error("INVALID_RESPONSE");
  return { online: status.onlinePlayers, max: status.maximumPlayers, maintenance: status.maintenance };
}
