import { handleActionRequest } from "./actions";
import { verifyAdminAuth, verifyClientAuth } from "./auth";
import { handleAdminPublish, handleSyncGet, runScheduledUpstreamCheck } from "./sync";
import type { ActionRequestPayload, Env } from "./types";
import { UpstreamClient } from "./upstream";

export default {
  async fetch(request: Request, env: Env, _ctx: ExecutionContext): Promise<Response> {
    const url = new URL(request.url);
    const { pathname } = url;

    // Basic health probe (no secrets exposed)
    if (request.method === "GET" && pathname === "/health") {
      return Response.json({ ok: true, service: "auraid-gateway", version: "1.2.0" });
    }

    // Admin R2 publish endpoint (CI / Python facepack publisher)
    if (request.method === "PUT" && pathname.startsWith("/v1/admin/publish/")) {
      if (!verifyAdminAuth(request, env)) {
        return Response.json({ ok: false, error: "Forbidden" }, { status: 403 });
      }
      return handleAdminPublish(pathname, request, env);
    }

    // Admin manual trigger for upstream change check
    if (request.method === "POST" && pathname === "/v1/admin/check-now") {
      if (!verifyAdminAuth(request, env)) {
        return Response.json({ ok: false, error: "Forbidden" }, { status: 403 });
      }
      const res = await runScheduledUpstreamCheck(env);
      return Response.json({ ok: true, ...res });
    }

    // Read body once for HMAC verification + JSON parsing
    const rawBody = request.method === "POST" || request.method === "PUT"
      ? await request.arrayBuffer()
      : null;

    // All /v1/sync/* and /v1/action/* routes require authenticated client key / HMAC signature
    if (pathname.startsWith("/v1/sync/") || pathname.startsWith("/v1/action/")) {
      const auth = await verifyClientAuth(request, env, rawBody);
      if (!auth.ok) {
        return Response.json({ ok: false, error: auth.reason || "Unauthorized" }, { status: 401 });
      }
    }

    if (request.method === "GET" && pathname.startsWith("/v1/sync/")) {
      return handleSyncGet(pathname, env);
    }

    if (request.method === "POST" && pathname.startsWith("/v1/action/")) {
      try {
        const text = rawBody ? new TextDecoder().decode(rawBody) : "{}";
        const payload = JSON.parse(text) as ActionRequestPayload;
        const upstream = new UpstreamClient(env);
        const result = await handleActionRequest(pathname, payload, upstream);
        return Response.json(result, {
          status: result.ok ? 200 : 502,
          headers: { "Cache-Control": "no-store" },
        });
      } catch (err: any) {
        return Response.json(
          {
            format: "action-response/1",
            ok: false,
            action_id: "unknown",
            title: "上游查询异常",
            fetched_at: new Date().toISOString(),
            metrics: [],
            blocks: [],
            error: err?.message || String(err),
          },
          { status: 502 }
        );
      }
    }

    return Response.json({ ok: false, error: "Not found" }, { status: 404 });
  },

  async scheduled(_controller: ScheduledController, env: Env, ctx: ExecutionContext): Promise<void> {
    ctx.waitUntil(
      runScheduledUpstreamCheck(env).catch((err) => {
        console.error("Scheduled upstream check failed:", err);
      })
    );
  },
};
