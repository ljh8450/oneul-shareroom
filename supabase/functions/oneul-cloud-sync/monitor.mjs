// Never accept an endpoint from a request, log a ping URL or forward any DB data.
// Both IDs are dedicated to the two missing-signal timers (120s and 240s).
const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;

async function ping(id, send) {
  try {
    const response = await send("https://hc-ping.com/" + id, {
      method: "POST",
      redirect: "error",
      credentials: "omit",
      referrerPolicy: "no-referrer",
      signal: AbortSignal.timeout(1800),
    });
    // The ping API also returns 200 for unknown IDs and rate limits.
    return response.status === 200 && (await response.text()).trim() === "OK";
  } catch {
    return false;
  }
}

export async function captureAndReport(commit, readChecks, send = fetch) {
  // Only a fulfilled database transaction may signal activity. Never retry
  // the write or turn a downstream notification failure into an HTTP 503.
  const result = await commit();
  let status = "invalid";
  try {
    const setting = readChecks();
    if (!setting) return { result, status: "disabled" };
    const ids = setting.split(",");
    if (
      ids.length === 2 && ids[0] !== ids[1] &&
      ids.every((id) => id.length === 36 && uuid.test(id))
    ) {
      const replies = await Promise.all(ids.map((id) => ping(id, send)));
      status = replies.every(Boolean) ? "ok" : "unconfirmed";
    }
  } catch {
    // In particular, do not log exception messages from fetch or env.
  }
  return { result, status };
}
