import { resolveAdapter } from "./adapters/registry";
import { sha256Hex } from "./auth";
import type { Env } from "./types";

const R2_PREFIX = "packs/";
const KV_FINGERPRINT_KEY = "sync:upstream_fingerprint";
const KV_LAST_CHECK_KEY = "sync:last_cron_check";
const MAX_ADMIN_UPLOAD_BYTES = 80 * 1024 * 1024;
const ARTIFACT_NAME_RE = /^[a-zA-Z0-9_-][a-zA-Z0-9._-]{0,127}\.(facepack|facepatch)$/;

function isValidArtifactName(name: string): boolean {
  if (!name || name.includes("..")) return false;
  return name === "manifest.json" || ARTIFACT_NAME_RE.test(name);
}

/**
 * Serves authenticated manifest.json and .facepack/.facepatch binaries from R2.
 * Supports new-device bootstrap, lost-data recovery, and differential patch chains.
 */
export async function handleSyncGet(pathname: string, env: Env): Promise<Response> {
  if (pathname === "/v1/sync/health") {
    const [lastCheck, fp, manifestObj] = await Promise.all([
      env.AURA_KV.get(KV_LAST_CHECK_KEY),
      env.AURA_KV.get(KV_FINGERPRINT_KEY),
      env.AURA_R2.get(`${R2_PREFIX}manifest.json`),
    ]);
    let manifest: any = null;
    if (manifestObj) {
      manifest = await manifestObj.json().catch(() => null);
    }
    return Response.json({
      ok: true,
      latest_revision: manifest?.latest_revision ?? 0,
      entity_count: manifest?.entity_count ?? 0,
      embedding_count: manifest?.embedding_count ?? 0,
      last_cron_check: lastCheck,
      has_upstream_fingerprint: Boolean(fp),
    });
  }

  let keyName: string;
  if (pathname === "/v1/sync/manifest.json") {
    keyName = "manifest.json";
  } else if (pathname.startsWith("/v1/sync/files/")) {
    keyName = pathname.slice("/v1/sync/files/".length);
  } else {
    return Response.json({ ok: false, error: "Not found" }, { status: 404 });
  }

  if (!isValidArtifactName(keyName)) {
    return Response.json({ ok: false, error: "Invalid filename" }, { status: 400 });
  }

  const obj = await env.AURA_R2.get(`${R2_PREFIX}${keyName}`);
  if (!obj) {
    return Response.json({ ok: false, error: "Artifact not found" }, { status: 404 });
  }

  const headers = new Headers();
  obj.writeHttpMetadata(headers);
  headers.set("ETag", obj.httpEtag);
  headers.set("Content-Length", String(obj.size));
  headers.set("X-Content-Type-Options", "nosniff");
  headers.set("Vary", "Authorization, X-Aura-Signature, X-Aura-Key");
  if (keyName === "manifest.json") {
    headers.set("Content-Type", "application/json; charset=utf-8");
    headers.set("Cache-Control", "no-store");
  } else {
    headers.set("Content-Type", "application/octet-stream");
    headers.set("Cache-Control", "private, max-age=86400, immutable");
  }
  return new Response(obj.body, { status: 200, headers });
}

/**
 * Admin endpoint for CI / Python `facepack` publisher to upload .facepack, .facepatch, and manifest.json.
 * Upload data files first and manifest.json LAST so clients always see an atomic revision.
 */
export async function handleAdminPublish(
  pathname: string,
  request: Request,
  env: Env
): Promise<Response> {
  const filename = pathname.slice("/v1/admin/publish/".length);
  if (!isValidArtifactName(filename)) {
    return Response.json({ ok: false, error: "Invalid filename" }, { status: 400 });
  }

  const lenHeader = request.headers.get("Content-Length");
  if (lenHeader !== null) {
    const declared = Number(lenHeader);
    if (Number.isFinite(declared) && declared > MAX_ADMIN_UPLOAD_BYTES) {
      return Response.json({ ok: false, error: "Payload too large" }, { status: 413 });
    }
  }

  const body = await request.arrayBuffer();
  if (body.byteLength === 0) {
    return Response.json({ ok: false, error: "Empty payload" }, { status: 400 });
  }
  if (body.byteLength > MAX_ADMIN_UPLOAD_BYTES) {
    return Response.json({ ok: false, error: "Payload too large" }, { status: 413 });
  }

  const contentType = filename === "manifest.json"
    ? "application/json; charset=utf-8"
    : "application/octet-stream";

  // For manifest.json, validate & rewrite relative artifact names to `files/<name>` for gateway routing
  let finalBytes: Uint8Array;
  if (filename === "manifest.json") {
    let parsed: any;
    try {
      parsed = JSON.parse(new TextDecoder().decode(body));
    } catch {
      return Response.json({ ok: false, error: "Invalid manifest JSON" }, { status: 400 });
    }
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
      return Response.json({ ok: false, error: "Manifest must be a JSON object" }, { status: 400 });
    }
    const normalizeRef = (ref: unknown): string | null => {
      if (typeof ref !== "string") return null;
      const base = ref.startsWith("files/") ? ref.slice("files/".length) : ref;
      if (!ARTIFACT_NAME_RE.test(base) || base.includes("..")) return null;
      return `files/${base}`;
    };
    if (parsed.full_pack?.file !== undefined) {
      const normalized = normalizeRef(parsed.full_pack.file);
      if (!normalized) {
        return Response.json({ ok: false, error: "Invalid full_pack.file reference" }, { status: 400 });
      }
      parsed.full_pack.file = normalized;
    }
    if (Array.isArray(parsed.patches)) {
      for (const p of parsed.patches) {
        if (!p || typeof p !== "object") {
          return Response.json({ ok: false, error: "Invalid patch entry" }, { status: 400 });
        }
        const normalized = normalizeRef(p.file);
        if (!normalized) {
          return Response.json({ ok: false, error: "Invalid patch file reference" }, { status: 400 });
        }
        p.file = normalized;
      }
    }
    finalBytes = new TextEncoder().encode(JSON.stringify(parsed, null, 2));
  } else {
    finalBytes = new Uint8Array(body);
  }

  // Hash & measure the final stored bytes so R2 metadata and response match exactly
  const digest = await sha256Hex(finalBytes);
  await env.AURA_R2.put(`${R2_PREFIX}${filename}`, finalBytes, {
    httpMetadata: { contentType },
    customMetadata: { sha256: digest, published_at: new Date().toISOString() },
  });

  return Response.json({
    ok: true,
    file: filename,
    size_bytes: finalBytes.byteLength,
    sha256: digest,
  });
}

/**
 * Scheduled Cron handler:
 *  - Anonymously polls upstream entity/media metadata (no Referer)
 *  - Computes deterministic fingerprint of active entities and photo references
 *  - When changes are detected, dispatches the embedding build webhook before committing the new fingerprint.
 */
export async function runScheduledUpstreamCheck(env: Env): Promise<{ changed: boolean; fingerprint: string }> {
  const checkedAt = new Date().toISOString();
  const adapter = resolveAdapter(env);
  if (!adapter.checkUpstreamFingerprint) {
    await env.AURA_KV.put(KV_LAST_CHECK_KEY, checkedAt);
    return { changed: false, fingerprint: "adapter-no-cron" };
  }

  const fp = await adapter.checkUpstreamFingerprint(env);
  await env.AURA_KV.put(KV_LAST_CHECK_KEY, checkedAt);

  if (!fp) {
    return { changed: false, fingerprint: "skipped-no-credentials" };
  }

  const prevFp = await env.AURA_KV.get(KV_FINGERPRINT_KEY);
  if (prevFp === fp) {
    return { changed: false, fingerprint: fp };
  }

  if (env.BUILD_DISPATCH_URL) {
    const dispatchUrl = new URL(env.BUILD_DISPATCH_URL);
    if (dispatchUrl.protocol !== "https:") {
      throw new Error("BUILD_DISPATCH_URL must use https");
    }
    const headers: Record<string, string> = {
      "Content-Type": "application/json",
      "User-Agent": "AuraID-Gateway/1.4",
    };
    if (env.BUILD_DISPATCH_TOKEN) {
      headers["Authorization"] = `Bearer ${env.BUILD_DISPATCH_TOKEN}`;
    }
    const resp = await fetch(dispatchUrl.toString(), {
      method: "POST",
      headers,
      body: JSON.stringify({
        ref: "main",
        inputs: {
          reason: "upstream_roster_or_photo_changed",
          fingerprint: fp,
          detected_at: checkedAt,
        },
      }),
      signal: AbortSignal.timeout(10000),
    });
    if (!resp.ok) {
      throw new Error(`Build dispatch failed with HTTP ${resp.status}`);
    }
  }

  await env.AURA_KV.put(KV_FINGERPRINT_KEY, fp);
  return { changed: true, fingerprint: fp };
}
