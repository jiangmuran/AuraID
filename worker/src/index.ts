import { resolveAdapter } from "./adapters/registry";
import { sha256Hex, verifyAdminAuth, verifyClientAuth } from "./auth";
import { buildErrorEnvelope, buildSuccessEnvelope } from "./core/envelope";
import { handleAdminPublish, handleSyncGet, runScheduledUpstreamCheck } from "./sync";
import type { AuraActionRequest, Env } from "./types";

const MAX_ACTION_BODY_BYTES = 64 * 1024;
const ACTION_ID_RE = /^[a-zA-Z0-9_-]{1,64}$/;
const ENTITY_ID_RE = /^[a-zA-Z0-9:._-]{1,128}$/;

async function readBoundedBody(request: Request, maxBytes: number): Promise<ArrayBuffer> {
  const lenHeader = request.headers.get("Content-Length");
  if (lenHeader !== null) {
    const declared = Number(lenHeader);
    if (Number.isFinite(declared) && declared > maxBytes) {
      throw new Error("PAYLOAD_TOO_LARGE");
    }
  }
  if (!request.body) return new ArrayBuffer(0);
  const reader = request.body.getReader();
  const chunks: Uint8Array[] = [];
  let total = 0;
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      if (!value) continue;
      total += value.byteLength;
      if (total > maxBytes) {
        await reader.cancel();
        throw new Error("PAYLOAD_TOO_LARGE");
      }
      chunks.push(value);
    }
  } finally {
    reader.releaseLock();
  }
  const merged = new Uint8Array(total);
  let offset = 0;
  for (const c of chunks) {
    merged.set(c, offset);
    offset += c.byteLength;
  }
  return merged.buffer;
}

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
        version: "1.4.2",
      });
    }

    if (request.method === "PUT" && pathname.startsWith("/v1/admin/publish/")) {
      if (!(await verifyAdminAuth(request, env))) {
        return Response.json(buildErrorEnvelope(adapter.id, "FORBIDDEN", "Admin key rejected"), { status: 403 });
      }
      try {
        return await handleAdminPublish(pathname, request, env);
      } catch (err) {
        console.error("Admin publish error:", err);
        return Response.json(buildErrorEnvelope(adapter.id, "PUBLISH_ERROR", "Failed to publish artifact"), {
          status: 400,
        });
      }
    }

    if (request.method === "POST" && pathname === "/v1/admin/check-now") {
      if (!(await verifyAdminAuth(request, env))) {
        return Response.json(buildErrorEnvelope(adapter.id, "FORBIDDEN", "Admin key rejected"), { status: 403 });
      }
      try {
        const res = await runScheduledUpstreamCheck(env);
        return Response.json({ ok: true, ...res });
      } catch (err) {
        console.error("Admin check-now error:", err);
        return Response.json(buildErrorEnvelope(adapter.id, "UPSTREAM_ERROR", "Upstream check failed"), {
          status: 502,
        });
      }
    }

    const isSyncRoute = request.method === "GET" && pathname.startsWith("/v1/sync/");
    const isActionRoute = request.method === "POST" && pathname.startsWith("/v1/action/");
    if (!isSyncRoute && !isActionRoute) {
      return Response.json(buildErrorEnvelope(adapter.id, "NOT_FOUND", "Endpoint not found"), { status: 404 });
    }

    let rawBody: ArrayBuffer | null = null;
    if (isActionRoute) {
      try {
        rawBody = await readBoundedBody(request, MAX_ACTION_BODY_BYTES);
      } catch (err: any) {
        if (err?.message === "PAYLOAD_TOO_LARGE") {
          return Response.json(buildErrorEnvelope(adapter.id, "PAYLOAD_TOO_LARGE", "Request body exceeds limit"), {
            status: 413,
          });
        }
        return Response.json(buildErrorEnvelope(adapter.id, "BAD_REQUEST", "Invalid request body"), { status: 400 });
      }
    }

    const auth = await verifyClientAuth(request, env, rawBody);
    if (!auth.ok) {
      return Response.json(
        buildErrorEnvelope(adapter.id, "UNAUTHORIZED", auth.reason || "Unauthorized"),
        { status: 401 }
      );
    }

    if (isSyncRoute) {
      return handleSyncGet(pathname, env);
    }

    // Parse & strictly validate action request payload before cache or adapter execution
    let payload: AuraActionRequest;
    try {
      const text = rawBody && rawBody.byteLength > 0 ? new TextDecoder().decode(rawBody) : "";
      if (!text.trim()) {
        return Response.json(buildErrorEnvelope(adapter.id, "BAD_REQUEST", "Empty request body"), { status: 400 });
      }
      const parsed = JSON.parse(text);
      if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
        return Response.json(buildErrorEnvelope(adapter.id, "BAD_REQUEST", "JSON object required"), { status: 400 });
      }
      payload = parsed as AuraActionRequest;
    } catch {
      return Response.json(buildErrorEnvelope(adapter.id, "BAD_REQUEST", "Malformed JSON payload"), { status: 400 });
    }

    if (!payload.action_id || typeof payload.action_id !== "string") {
      const parts = pathname.split("/").filter(Boolean);
      payload.action_id = parts[parts.length - 1] || "";
    }
    if (!ACTION_ID_RE.test(payload.action_id)) {
      return Response.json(buildErrorEnvelope(adapter.id, "BAD_REQUEST", "Invalid action_id"), { status: 400 });
    }
    if (typeof payload.entity_id !== "string" || !ENTITY_ID_RE.test(payload.entity_id)) {
      return Response.json(buildErrorEnvelope(adapter.id, "BAD_REQUEST", "Invalid entity_id"), { status: 400 });
    }

    // Prevent cross-entity cache poisoning: raw_id must match entity_id suffix if supplied
    const entitySuffix = payload.entity_id.includes(":")
      ? payload.entity_id.slice(payload.entity_id.indexOf(":") + 1)
      : payload.entity_id;
    if (payload.raw_id !== undefined && payload.raw_id !== null && String(payload.raw_id).trim() !== "") {
      if (String(payload.raw_id).trim() !== entitySuffix) {
        return Response.json(
          buildErrorEnvelope(adapter.id, "BAD_REQUEST", "raw_id does not match entity_id"),
          { status: 400 }
        );
      }
    }
    payload.raw_id = entitySuffix;

    try {
      const forceRefresh = url.searchParams.get("refresh") === "1";
      const sortedParams =
        payload.params && typeof payload.params === "object"
          ? Object.entries(payload.params)
              .filter(([k, v]) => typeof k === "string" && typeof v === "string")
              .sort(([a], [b]) => a.localeCompare(b))
          : [];
      const cacheMaterial = JSON.stringify([adapter.id, payload.action_id, payload.entity_id, entitySuffix, sortedParams]);
      const cacheKey = `action_cache:${await sha256Hex(new TextEncoder().encode(cacheMaterial))}`;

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

      // Skip caching if adapter explicitly requested cache_ttl_sec === 0 (e.g. partial failure)
      const requestedTtl = data.cache_ttl_sec ?? 600;
      if (requestedTtl > 0) {
        const ttl = Math.max(60, Math.min(3600, requestedTtl));
        await env.AURA_KV.put(cacheKey, serialized, { expirationTtl: ttl });
      }

      return new Response(serialized, {
        status: 200,
        headers: {
          "Content-Type": "application/json; charset=utf-8",
          "Cache-Control": "no-store",
          "X-Aura-Cache": "MISS",
        },
      });
    } catch (err) {
      console.error("Action execution error:", err);
      return Response.json(
        buildErrorEnvelope(adapter.id, "UPSTREAM_ERROR", "Gateway query failed"),
        { status: 502, headers: { "Cache-Control": "no-store" } }
      );
    }
  },

  async scheduled(_controller: ScheduledController, env: Env, ctx: ExecutionContext): Promise<void> {
    ctx.waitUntil(
      runScheduledUpstreamCheck(env).catch((err) => {
        console.error("Scheduled upstream check failed:", err);
      })
    );
  },
};
