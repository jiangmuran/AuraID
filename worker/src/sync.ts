import { sha256Hex } from "./auth";
import type { Env } from "./types";
import { UpstreamClient } from "./upstream";

const R2_PREFIX = "packs/";
const KV_FINGERPRINT_KEY = "sync:upstream_fingerprint";
const KV_LAST_CHECK_KEY = "sync:last_cron_check";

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

  // Strict filename sanitization to prevent path traversal
  if (!/^[a-zA-Z0-9._-]+$/.test(keyName)) {
    return Response.json({ ok: false, error: "Invalid filename" }, { status: 400 });
  }

  const obj = await env.AURA_R2.get(`${R2_PREFIX}${keyName}`);
  if (!obj) {
    return Response.json({ ok: false, error: `Artifact not found: ${keyName}` }, { status: 404 });
  }

  const headers = new Headers();
  obj.writeHttpMetadata(headers);
  headers.set("ETag", obj.httpEtag);
  headers.set("Content-Length", String(obj.size));
  if (keyName === "manifest.json") {
    headers.set("Content-Type", "application/json; charset=utf-8");
    headers.set("Cache-Control", "no-store");
  } else {
    headers.set("Content-Type", "application/octet-stream");
    headers.set("Cache-Control", "public, max-age=86400, immutable");
  }
  return new Response(obj.body, { status: 200, headers });
}

/**
 * Admin endpoint for CI / Python `facepack` publisher to upload .facepack, .facepatch, and manifest.json.
 * Upload data files first and manifest.json LAST so phones always see an atomic revision.
 */
export async function handleAdminPublish(
  pathname: string,
  request: Request,
  env: Env
): Promise<Response> {
  const filename = pathname.slice("/v1/admin/publish/".length);
  if (!/^[a-zA-Z0-9._-]+$/.test(filename)) {
    return Response.json({ ok: false, error: "Invalid filename" }, { status: 400 });
  }

  const body = await request.arrayBuffer();
  if (body.byteLength === 0) {
    return Response.json({ ok: false, error: "Empty payload" }, { status: 400 });
  }

  const digest = await sha256Hex(body);
  const contentType = filename.endsWith(".json")
    ? "application/json; charset=utf-8"
    : "application/octet-stream";

  // For manifest.json, rewrite relative file paths to `files/<name>` if needed for Worker routing
  let payloadToStore: ArrayBuffer | string = body;
  if (filename === "manifest.json") {
    const parsed = JSON.parse(new TextDecoder().decode(body));
    if (parsed.full_pack?.file && !parsed.full_pack.file.startsWith("files/")) {
      parsed.full_pack.file = `files/${parsed.full_pack.file}`;
    }
    if (Array.isArray(parsed.patches)) {
      for (const p of parsed.patches) {
        if (p.file && !p.file.startsWith("files/")) {
          p.file = `files/${p.file}`;
        }
      }
    }
    payloadToStore = JSON.stringify(parsed, null, 2);
  }

  await env.AURA_R2.put(`${R2_PREFIX}${filename}`, payloadToStore, {
    httpMetadata: { contentType },
    customMetadata: { sha256: digest, published_at: new Date().toISOString() },
  });

  return Response.json({
    ok: true,
    file: filename,
    size_bytes: body.byteLength,
    sha256: digest,
  });
}

/**
 * Scheduled Cron handler:
 *  - Anonymously polls upstream roster metadata (no Referer)
 *  - Computes deterministic fingerprint of students + teachers + photo filenames + updated_at
 *  - When changes are detected, dispatches the Python InspireFace extractor webhook / GitHub Action
 *    which computes Pikachu-t4.0 embeddings for changed photos only and publishes .facepatch + .facepack to R2.
 */
export async function runScheduledUpstreamCheck(env: Env): Promise<{ changed: boolean; fingerprint: string }> {
  const checkedAt = new Date().toISOString();
  await env.AURA_KV.put(KV_LAST_CHECK_KEY, checkedAt);

  if (!env.UPSTREAM_USERNAME || !env.UPSTREAM_PASSWORD) {
    return { changed: false, fingerprint: "skipped-no-credentials" };
  }

  const upstream = new UpstreamClient(env);
  const studentsRes = await upstream.fetchJson<any>("/api/get-students.php");
  const rows: any[] = Array.isArray(studentsRes?.data)
    ? studentsRes.data
    : Array.isArray(studentsRes?.students)
      ? studentsRes.students
      : [];

  const summaryLines = rows
    .map((r) => `${r.student_id ?? r.id}:${r.st_status ?? ""}:${r.attached_file ?? r.student_photo ?? ""}:${r.updated_at ?? ""}`)
    .sort()
    .join("\n");

  const fp = await sha256Hex(new TextEncoder().encode(summaryLines));
  const prevFp = await env.AURA_KV.get(KV_FINGERPRINT_KEY);

  if (prevFp === fp) {
    return { changed: false, fingerprint: fp };
  }

  await env.AURA_KV.put(KV_FINGERPRINT_KEY, fp);

  if (env.BUILD_DISPATCH_URL) {
    const headers: Record<string, string> = {
      "Content-Type": "application/json",
      "User-Agent": "AuraID-Worker/1.2",
    };
    if (env.BUILD_DISPATCH_TOKEN) {
      headers["Authorization"] = `Bearer ${env.BUILD_DISPATCH_TOKEN}`;
    }
    await fetch(env.BUILD_DISPATCH_URL, {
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
    });
  }

  return { changed: true, fingerprint: fp };
}
