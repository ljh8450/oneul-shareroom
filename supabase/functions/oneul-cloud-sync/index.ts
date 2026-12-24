import postgres from "npm:postgres@3.4.8";
import { authenticate, capture, client } from "./core.mjs";

// The scheduler sends only a short-lived proof. Do not accept request-selected endpoints or SQL.
Deno.serve(async (req) => {
  try {
    const stamp = await authenticate(req, Deno.env.get("ONEUL_CLOUD_TICK"));
    if (stamp === null) return new Response(null, { status: 401 });
    const cfg = JSON.parse(Deno.env.get("ONEUL_CLOUD_CONFIG") || "{}");
    if (Deno.env.get("SUPABASE_URL") !== "https://" + cfg.b + ".supabase.co") {
      return new Response(null, { status: 503 });
    }
    const source = client(postgres, cfg, true),
      dest = client(postgres, cfg, false);
    try {
      await capture(source, dest, stamp, cfg);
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
