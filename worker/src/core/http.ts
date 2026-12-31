/**
 * Anonymous edge fetch wrapper:
 *  - Guarantees ZERO Referer, ZERO Origin, ZERO client-forwarded headers
 *  - Uses referrerPolicy: "no-referrer"
 *  - Always originates from Cloudflare's edge network rather than mobile devices
 */
export async function anonymousEdgeFetch(
  url: string,
  init?: {
    method?: string;
    headers?: Record<string, string>;
    body?: string | ArrayBuffer;
    redirect?: "manual" | "follow" | "error";
  }
): Promise<Response> {
  const forbidden = new Set([
    "referer",
    "referrer",
    "origin",
    "x-forwarded-for",
    "x-real-ip",
    "cf-connecting-ip",
    "true-client-ip",
  ]);

  const clean = new Headers({
    "User-Agent":
      "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
    Accept: "application/json, text/plain, */*",
    "Accept-Language": "en-US,en;q=0.9",
  });

  if (init?.headers) {
    for (const [k, v] of Object.entries(init.headers)) {
      if (forbidden.has(k.toLowerCase())) continue;
      clean.set(k, v);
    }
  }

  return fetch(url, {
    method: init?.method || "GET",
    headers: clean,
    body: init?.body,
    redirect: init?.redirect || "manual",
    // @ts-ignore Cloudflare Workers supports referrerPolicy
    referrerPolicy: "no-referrer",
  });
}
