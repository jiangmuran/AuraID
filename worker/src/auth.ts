import type { Env } from "./types";

/**
 * Dual-mode client authentication:
 *  1) Preferred: HMAC-SHA256 signature (`X-Aura-Timestamp` + `X-Aura-Signature`)
 *     signing `${METHOD}\n${PATH}\n${TIMESTAMP}\n${SHA256_HEX(BODY)}` with replay window.
 *  2) Fallback: Direct `X-Aura-Key` constant-time comparison (useful for curl/simple clients).
 */
export async function verifyClientAuth(
  request: Request,
  env: Env,
  rawBody: ArrayBuffer | null
): Promise<{ ok: boolean; reason?: string }> {
  const secret = env.CLIENT_API_KEY;
  if (!secret) return { ok: false, reason: "Server CLIENT_API_KEY not configured" };

  const sig = request.headers.get("X-Aura-Signature");
  const tsHeader = request.headers.get("X-Aura-Timestamp");

  if (sig && tsHeader) {
    const ts = Number(tsHeader);
    const maxSkew = Number(env.ALLOWED_CLOCK_SKEW_SECONDS || "300");
    const nowSec = Math.floor(Date.now() / 1000);
    if (!Number.isFinite(ts) || Math.abs(nowSec - ts) > maxSkew) {
      return { ok: false, reason: "Timestamp expired or invalid" };
    }
    const url = new URL(request.url);
    const bodyHash = await sha256Hex(rawBody ?? new ArrayBuffer(0));
    const canonical = `${request.method.toUpperCase()}\n${url.pathname}\n${tsHeader}\n${bodyHash}`;
    const expected = await hmacSha256Hex(secret, canonical);
    if (!timingSafeEqual(sig.toLowerCase(), expected)) {
      return { ok: false, reason: "Invalid HMAC signature" };
    }
    return { ok: true };
  }

  const directKey = request.headers.get("X-Aura-Key");
  if (directKey && timingSafeEqual(directKey, secret)) {
    return { ok: true };
  }

  return { ok: false, reason: "Missing or invalid Aura authentication credentials" };
}

export function verifyAdminAuth(request: Request, env: Env): boolean {
  const adminKey = env.ADMIN_PUBLISH_KEY;
  if (!adminKey) return false;
  const auth = request.headers.get("Authorization") || "";
  const token = auth.startsWith("Bearer ") ? auth.slice(7).trim() : (request.headers.get("X-Admin-Key") || "");
  return token.length > 0 && timingSafeEqual(token, adminKey);
}

export async function sha256Hex(data: ArrayBuffer | Uint8Array): Promise<string> {
  const digest = await crypto.subtle.digest("SHA-256", data);
  return toHex(new Uint8Array(digest));
}

async function hmacSha256Hex(secret: string, message: string): Promise<string> {
  const enc = new TextEncoder();
  const key = await crypto.subtle.importKey(
    "raw",
    enc.encode(secret),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"]
  );
  const sig = await crypto.subtle.sign("HMAC", key, enc.encode(message));
  return toHex(new Uint8Array(sig));
}

function toHex(bytes: Uint8Array): string {
  let out = "";
  for (let i = 0; i < bytes.length; i++) {
    out += bytes[i].toString(16).padStart(2, "0");
  }
  return out;
}

function timingSafeEqual(a: string, b: string): boolean {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) {
    diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  }
  return diff === 0;
}
