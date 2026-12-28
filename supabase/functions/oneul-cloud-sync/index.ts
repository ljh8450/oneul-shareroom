import postgres from "npm:postgres@3.4.8";
import { authenticate, capture, client, schemaConfig } from "./core.mjs";
import { captureAndReport } from "./monitor.mjs";

// The scheduler sends only a short-lived proof. Do not accept request-selected endpoints or SQL.
Deno.serve(async (req) => {
  try {
    const stamp = await authenticate(req, Deno.env.get("ONEUL_CLOUD_TICK"));
    if (stamp === null) return new Response(null, { status: 401 });
    const cfg = schemaConfig(
      JSON.parse(Deno.env.get("ONEUL_CLOUD_CONFIG") || "{}"),
      Deno.env.get("ONEUL_CLOUD_SCHEMA49_PINS"),
      Deno.env.get("ONEUL_CLOUD_SCHEMA50_PINS"),
      Deno.env.get("ONEUL_CLOUD_SCHEMA51_PINS"),
      Deno.env.get("ONEUL_CLOUD_SCHEMA52_PINS"),
    );
    // Enable the compatible reader independently of credentials, alert URLs and the signing key.
    if (Deno.env.get("ONEUL_CLOUD_SEGMENTS") === "true") cfg.segments = true;
    if (Deno.env.get("SUPABASE_URL") !== "https://" + cfg.b + ".supabase.co") {
      return new Response(null, { status: 503 });
    }
    const source = client(postgres, cfg, true),
      dest = client(postgres, cfg, false);
    try {
      const { status } = await captureAndReport(
        () => capture(source, dest, stamp, cfg),
        () => Deno.env.get("ONEUL_CLOUD_CHECKS"),
      );
      if (status === "invalid" || status === "unconfirmed") {
        console.warn("standby monitor delivery not confirmed");
      }
      return new Response(null, { status: 204 });
    } finally {
      await Promise.allSettled([
        source.end({ timeout: 1 }),
        dest.end({ timeout: 1 }),
      ]);
    }
  } catch {
    return new Response(null, { status: 503 });
  }
});
