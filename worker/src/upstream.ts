import type { Env } from "./types";

const KV_SESSION_KEY = "upstream:session_cookie";

/**
 * Anonymous edge HTTP client to upstream backend:
 *  - Strictly omits Referer, Origin, and client IP headers (referrerPolicy: "no-referrer")
 *  - Authenticates via POST /login_process.php using Worker Secrets
 *  - Caches PHPSESSID in KV and auto-re-authenticates once on 401/Unauthorized/redirect
 */
export class UpstreamClient {
  private readonly baseUrl: string;
  private readonly loginPath: string;
  private readonly sessionTtl: number;

  constructor(private readonly env: Env) {
    this.baseUrl = (env.UPSTREAM_BASE_URL || "").replace(/\/+$/, "");
    this.loginPath = env.UPSTREAM_LOGIN_PATH || "/login_process.php";
    this.sessionTtl = Math.max(600, Number(env.SESSION_TTL_SECONDS || "21600"));
  }

  private cleanHeaders(extra?: Record<string, string>): Headers {
    const h = new Headers({
      "User-Agent": "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
      "Accept": "application/json, text/plain, */*",
      "Accept-Language": "en-US,en;q=0.9",
    });
    if (extra) {
      for (const [k, v] of Object.entries(extra)) {
        if (k.toLowerCase() === "referer" || k.toLowerCase() === "origin") continue;
        h.set(k, v);
      }
    }
    return h;
  }

  private async loginAndCacheCookie(): Promise<string> {
    if (!this.env.UPSTREAM_USERNAME || !this.env.UPSTREAM_PASSWORD) {
      throw new Error("UPSTREAM_USERNAME / UPSTREAM_PASSWORD secrets are not configured");
    }
    const form = new URLSearchParams();
    form.set("username", this.env.UPSTREAM_USERNAME);
    form.set("password", this.env.UPSTREAM_PASSWORD);

    const resp = await fetch(`${this.baseUrl}${this.loginPath}`, {
      method: "POST",
      headers: this.cleanHeaders({ "Content-Type": "application/x-www-form-urlencoded" }),
      body: form.toString(),
      redirect: "manual",
      // @ts-ignore CF Workers supports referrerPolicy
      referrerPolicy: "no-referrer",
    });

    const location = resp.headers.get("Location") || "";
    if (location.includes("error=")) {
      throw new Error(`Upstream login rejected (${location})`);
    }

    const setCookie = resp.headers.get("Set-Cookie") || "";
    const match = setCookie.match(/PHPSESSID=([^;]+)/i);
    if (!match) {
      throw new Error(`Upstream login did not return PHPSESSID (status ${resp.status})`);
    }
    const cookie = `PHPSESSID=${match[1]}`;
    await this.env.AURA_KV.put(KV_SESSION_KEY, cookie, { expirationTtl: this.sessionTtl });
    return cookie;
  }

  private async getSessionCookie(forceRefresh = false): Promise<string> {
    if (!forceRefresh) {
      const cached = await this.env.AURA_KV.get(KV_SESSION_KEY);
      if (cached) return cached;
    }
    return this.loginAndCacheCookie();
  }

  async fetchJson<T = Record<string, unknown>>(
    pathAndQuery: string,
    opts?: { method?: string; formBody?: Record<string, string>; requireAuth?: boolean }
  ): Promise<T> {
    const method = opts?.method || "GET";
    const requireAuth = opts?.requireAuth !== false;

    for (let attempt = 0; attempt < 2; attempt++) {
      const cookie = requireAuth ? await this.getSessionCookie(attempt > 0) : "";
      const extraHeaders: Record<string, string> = {};
      if (cookie) extraHeaders["Cookie"] = cookie;

      let body: string | undefined;
      if (opts?.formBody) {
        const form = new URLSearchParams();
        for (const [k, v] of Object.entries(opts.formBody)) form.set(k, v);
        body = form.toString();
        extraHeaders["Content-Type"] = "application/x-www-form-urlencoded";
      }

      const resp = await fetch(`${this.baseUrl}${pathAndQuery}`, {
        method,
        headers: this.cleanHeaders(extraHeaders),
        body,
        redirect: "manual",
        // @ts-ignore CF Workers supports referrerPolicy
        referrerPolicy: "no-referrer",
      });

      const loc = resp.headers.get("Location") || "";
      if (resp.status === 401 || resp.status === 403 || (resp.status >= 300 && resp.status < 400 && loc.includes("login"))) {
        if (requireAuth && attempt === 0) {
          await this.env.AURA_KV.delete(KV_SESSION_KEY);
          continue;
        }
        throw new Error(`Upstream authentication failed (${resp.status}) on ${pathAndQuery}`);
      }

      const text = await resp.text();
      let parsed: any;
      try {
        parsed = JSON.parse(text);
      } catch {
        if (requireAuth && attempt === 0 && text.toLowerCase().includes("login")) {
          await this.env.AURA_KV.delete(KV_SESSION_KEY);
          continue;
        }
        throw new Error(`Upstream returned non-JSON on ${pathAndQuery}: ${text.slice(0, 140)}`);
      }

      if (
        requireAuth &&
        attempt === 0 &&
        parsed &&
        parsed.success === false &&
        typeof parsed.message === "string" &&
        /unauth|auth|인증|login/i.test(parsed.message)
      ) {
        await this.env.AURA_KV.delete(KV_SESSION_KEY);
        continue;
      }

      return parsed as T;
    }

    throw new Error(`Upstream request failed after retry: ${pathAndQuery}`);
  }
}
