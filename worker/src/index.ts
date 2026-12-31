import { resolveAdapter } from "./adapters/registry";
import { sha256Hex, verifyAdminAuth, verifyClientAuth } from "./auth";
import { buildErrorEnvelope, buildSuccessEnvelope } from "./core/envelope";
import { handleAdminPublish, handleSyncGet, runScheduledUpstreamCheck } from "./sync";
import type { AuraActionRequest, Env } from "./types";

export default {
  async fetch(request: Request, env: Env, _ctx: ExecutionContext): Promise<Response> {
    const url = new URL(request.url);
    const { pathname } = url;
    const adapter = resolveAdapter(env);

    if (request.method === "GET" && pathname === "/health") {
      return Response.json({
        schema: "aura-response/2",
        ok: true,
        service: "auraid-gateway",
        version: "1.3.0",
        adapter: adapter.id,
      });
    }

    if (request.method === "PUT" && pathname.startsWith("/v1/admin/publish/")) {
      if (!verifyAdminAuth(request, env)) {
        return Response.json(buildErrorEnvelope(adapter.id, "FORBIDDEN", "Admin key rejected"), { status: 403 });
      }
      return handleAdminPublish(pathname, request, env);
    }

    if (request.method === "POST" && pathname === "/v1/admin/check-now") {
      if (!verifyAdminAuth(request, env)) {
        return Response.json(buildErrorEnvelope(adapter.id, "FORBIDDEN", "Admin key rejected"), { status: 403 });
      }
      const res = await runScheduledUpstreamCheck(env);
      return Response.json({ ok: true, ...res });
    }

    const rawBody = request.method === "POST" || request.method === "PUT"
      ? await request.arrayBuffer()
      : null;

    if (pathname.startsWith("/v1/sync/") || pathname.startsWith("/v1/action/")) {
      const auth = await verifyClientAuth(request, env, rawBody);
      if (!auth.ok) {
        return Response.json(
          buildErrorEnvelope(adapter.id, "UNAUTHORIZED", auth.reason || "Unauthorized"),
          { status: 401 }
        );
      }
    }

    if (request.method === "GET" && pathname.startsWith("/v1/sync/")) {
      return handleSyncGet(pathname, env);
    }

    if (request.method === "POST" && pathname.startsWith("/v1/action/")) {
      try {
        const text = rawBody ? new TextDecoder().decode(rawBody) : "{}";
        const payload = JSON.parse(text) as AuraActionRequest;
        if (!payload.action_id) {
          const parts = pathname.split("/").filter(Boolean);
          payload.action_id = parts[parts.length - 1] || "";
        }

        // Edge KV response cache (keeps upstream traffic ultra-low & quiet across all devices)
        const forceRefresh = url.searchParams.get("refresh") === "1";
        // Adapters may look a person up by any request field (raw_id, params, ...), so the key covers all of them;
        // keying on entity_id alone could return one person's record for another.
        const requestHash = await sha256Hex(new TextEncoder().encode(JSON.stringify(payload)));
        const cacheKey = `action_cache:${adapter.id}:${requestHash}`;
        if (!forceRefresh) {
          const cachedJson = await env.AURA_KV.get(cacheKey);
          if (cachedJson) {
            return new Response(cachedJson, {
              status: 200,
              headers: {
                "Content-Type": "application/json; charset=utf-8",
                "Cache-Control": "no-store",
                "X-Aura-Cache": "HIT",
              },
            });
          }
        }

        const data = await adapter.executeAction(payload, env);
        const envelope = buildSuccessEnvelope(adapter.id, data);
        const serialized = JSON.stringify(envelope);
        const ttl = Math.max(60, Math.min(3600, data.cache_ttl_sec ?? 600));
        await env.AURA_KV.put(cacheKey, serialized, { expirationTtl: ttl });

        return new Response(serialized, {
          status: 200,
          headers: {
            "Content-Type": "application/json; charset=utf-8",
            "Cache-Control": "no-store",
            "X-Aura-Cache": "MISS",
          },
        });
      } catch (err: any) {
        return Response.json(
          buildErrorEnvelope(adapter.id, "UPSTREAM_ERROR", err?.message || "Gateway query failed"),
          { status: 502, headers: { "Cache-Control": "no-store" } }
        );
      }
    }

    return Response.json(buildErrorEnvelope(adapter.id, "NOT_FOUND", "Endpoint not found"), { status: 404 });
  },

  async scheduled(_controller: ScheduledController, env: Env, ctx: ExecutionContext): Promise<void> {
    ctx.waitUntil(
      runScheduledUpstreamCheck(env).catch((err) => {
        console.error("Scheduled upstream check failed:", err);
      })
    );
  },
};
