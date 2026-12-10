import { DurableObject } from "cloudflare:workers";

const healthUrl = "https://oneul-shareroom-pilot.onrender.com/actuator/health";
const intervalMs = 10 * 60 * 1000;

export class PilotHealth extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    ctx.storage.sql.exec(
      "CREATE TABLE IF NOT EXISTS last_attempt (id INTEGER PRIMARY KEY, slot INTEGER NOT NULL)"
    );
  }

  async ping(scheduledTime) {
    const slot = Math.floor(scheduledTime / intervalMs);
    if (slot !== Math.floor(Date.now() / intervalMs)) return;

    // Claim the slot before I/O, including when the remote response is lost.
    const claimed = this.ctx.storage.sql.exec(
      `INSERT INTO last_attempt (id, slot) VALUES (1, ?)
       ON CONFLICT (id) DO UPDATE SET slot = excluded.slot
       WHERE excluded.slot > last_attempt.slot
       RETURNING slot`,
      slot
    ).toArray();
    if (!claimed.length) return;

    console.log({ event: "health_request", scheduledTime, method: "GET" });
    const response = await fetch(healthUrl, {
      method: "GET",
      redirect: "manual",
      cache: "no-store",
      headers: { Accept: "application/json", "User-Agent": "oneul-pilot-health/1" },
      // A sleeping Render instance can take several minutes to start Spring and connect to PostgreSQL.
      signal: AbortSignal.timeout(4 * 60 * 1000)
    });
    if (response.status !== 200 || (await response.json()).status !== "UP") {
      throw new Error(`Pilot health check failed (HTTP ${response.status})`);
    }
    console.log({ event: "health_response", scheduledTime, httpStatus: response.status, status: "UP" });
  }
}

export default {
  async scheduled(event, env) {
    event.noRetry();
    await env.PING.getByName("oneul-shareroom-pilot").ping(event.scheduledTime);
  }
};
