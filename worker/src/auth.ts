import type { Env } from "./types";

/**
 * Client authentication:
 *  - HMAC-SHA256 signature (`X-Aura-Timestamp` + `X-Aura-Signature`)
 *    - v2 (`X-Aura-Sig-Version: 2`): `${METHOD}\n${HOST}\n${PATH_AND_QUERY}\n${TIMESTAMP}\n${SHA256_HEX(BODY)}`
 *    - v1 (legacy): `${METHOD}\n${PATH_AND_QUERY}\n${TIMESTAMP}\n${SHA256_HEX(BODY)}`
 *  - Optional static `X-Aura-Key` fallback ONLY when `ALLOW_DIRECT_KEY_AUTH === "true"`.
 */
export async function verifyClientAuth(
  request: Request,
  env: Env,
  rawBody: ArrayBuffer | null
): Promise<{ ok: boolean; reason?: string }> {
  const secret = env.CLIENT_API_KEY;
  if (!secret) {
    console.error("CLIENT_API_KEY secret is not configured");
    return { ok: false, reason: "Authentication service unavailable" };
  }

  const sig = request.headers.get("X-Aura-Signature");
  const tsHeader = request.headers.get("X-Aura-Timestamp");

  if (sig && tsHeader) {
    if (!/^\d{1,12}$/.test(tsHeader)) {
      return { ok: false, reason: "Timestamp expired or invalid" };
    }
    const ts = Number(tsHeader);
    const parsedSkew = Number(env.ALLOWED_CLOCK_SKEW_SECONDS || "300");
    const maxSkew = Number.isFinite(parsedSkew) && parsedSkew > 0 ? Math.min(parsedSkew, 3600) : 300;
    const nowSec = Math.floor(Date.now() / 1000);
    if (!Number.isSafeInteger(ts) || Math.abs(nowSec - ts) > maxSkew) {
      return { ok: false, reason: "Timestamp expired or invalid" };
    }

    const url = new URL(request.url);
    const pathAndQuery = `${url.pathname}${url.search}`;
    const bodyHash = await sha256Hex(rawBody ?? new ArrayBuffer(0));
    const sigVersion = request.headers.get("X-Aura-Sig-Version");
    const canonical =
      sigVersion === "2"
        ? `${request.method.toUpperCase()}\n${url.host}\n${pathAndQuery}\n${tsHeader}\n${bodyHash}`
        : `${request.method.toUpperCase()}\n${pathAndQuery}\n${tsHeader}\n${bodyHash}`;

    const expected = await hmacSha256Hex(secret, canonical);
    if (!(await constantTimeEqualStrings(sig.toLowerCase(), expected))) {
      return { ok: false, reason: "Invalid HMAC signature" };
    }
    return { ok: true };
  }

  if (env.ALLOW_DIRECT_KEY_AUTH === "true") {
    const directKey = request.headers.get("X-Aura-Key");
    if (directKey && (await constantTimeEqualStrings(directKey, secret))) {
      return { ok: true };
    }
  }

  return { ok: false, reason: "Missing or invalid Aura authentication credentials" };
}

export async function verifyAdminAuth(request: Request, env: Env): Promise<boolean> {
  const adminKey = env.ADMIN_PUBLISH_KEY;
  if (!adminKey) return false;
  const auth = request.headers.get("Authorization") || "";
  const token = auth.startsWith("Bearer ") ? auth.slice(7).trim() : (request.headers.get("X-Admin-Key") || "");
  if (token.length === 0) return false;
  return constantTimeEqualStrings(token, adminKey);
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

/**
 * Constant-time string comparison via fixed 32-byte SHA-256 digests so
 * neither string length nor character prefixes leak via timing.
 */
async function constantTimeEqualStrings(a: string, b: string): Promise<boolean> {
  const enc = new TextEncoder();
  const [da, db] = await Promise.all([
    crypto.subtle.digest("SHA-256", enc.encode(a)),
    crypto.subtle.digest("SHA-256", enc.encode(b)),
  ]);
  const subtleAny = crypto.subtle as any;
  if (typeof subtleAny.timingSafeEqual === "function") {
    return subtleAny.timingSafeEqual(da, db) && a.length === b.length;
  }
  const ba = new Uint8Array(da);
  const bb = new Uint8Array(db);
  let diff = a.length ^ b.length;
  for (let i = 0; i < ba.length; i++) {
    diff |= ba[i] ^ bb[i];
  }
  return diff === 0;
}
