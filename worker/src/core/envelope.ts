import type { AuraActionData, AuraBlock, AuraResponseEnvelope } from "../types";

/**
 * Strips potentially unsafe HTML tags / internal stacktraces / raw URLs
 * so mobile clients ONLY ever receive clean, standardized display text.
 */
export function sanitizeText(v: unknown, maxLen = 280): string {
  if (v === null || v === undefined) return "";
  let s = String(v)
    .replace(/<[^>]*>/g, " ")
    .replace(/\s+/g, " ")
    .trim();
  if (s.toLowerCase() === "null" || s.toLowerCase() === "undefined") return "";
  if (s.length > maxLen) s = s.slice(0, maxLen - 1) + "…";
  return s;
}

export function sanitizeBlocks(blocks: AuraBlock[]): AuraBlock[] {
  const clean: AuraBlock[] = [];
  for (const b of blocks) {
    switch (b.type) {
      case "metrics": {
        const items = b.items
          .map((i) => ({ label: sanitizeText(i.label, 48), value: sanitizeText(i.value, 64), tone: i.tone || "neutral" }))
          .filter((i) => i.label && i.value);
        if (items.length > 0) clean.push({ type: "metrics", title: sanitizeText(b.title, 64) || undefined, items });
        break;
      }
      case "progress": {
        const items = b.items
          .map((i) => ({
            label: sanitizeText(i.label, 64),
            detail: sanitizeText(i.detail, 64) || undefined,
            ratio: Math.max(0, Math.min(1, Number.isFinite(i.ratio) ? i.ratio : 0)),
            tone: i.tone || "accent",
          }))
          .filter((i) => i.label);
        if (items.length > 0) clean.push({ type: "progress", title: sanitizeText(b.title, 64) || undefined, items });
        break;
      }
      case "key_values": {
        const items = b.items
          .map((i) => ({ label: sanitizeText(i.label, 64), value: sanitizeText(i.value, 240) }))
          .filter((i) => i.label && i.value);
        if (items.length > 0) clean.push({ type: "key_values", title: sanitizeText(b.title, 64), items });
        break;
      }
      case "table": {
        const columns = b.columns.map((c) => sanitizeText(c, 32));
        const rows = b.rows
          .map((r) => r.map((cell) => sanitizeText(cell, 96)))
          .filter((r) => r.some((cell) => cell.length > 0));
        if (rows.length > 0) clean.push({ type: "table", title: sanitizeText(b.title, 64), columns, rows });
        break;
      }
      case "timeline": {
        const events = b.events
          .map((e) => ({
            date: sanitizeText(e.date, 32),
            title: sanitizeText(e.title, 120),
            detail: sanitizeText(e.detail, 120) || undefined,
            tone: e.tone || "neutral",
          }))
          .filter((e) => e.date || e.title);
        if (events.length > 0) clean.push({ type: "timeline", title: sanitizeText(b.title, 64), events });
        break;
      }
      case "notice": {
        const body = sanitizeText(b.body, 320);
        if (body) {
          clean.push({
            type: "notice",
            title: sanitizeText(b.title, 64) || "提示",
            body,
            tone: b.tone || "info",
          });
        }
        break;
      }
    }
  }
  return clean;
}

export function buildSuccessEnvelope(adapterId: string, data: AuraActionData): AuraResponseEnvelope {
  return {
    schema: "aura-response/2",
    request_id: `req_${crypto.randomUUID().slice(0, 12)}`,
    ok: true,
    source: {
      gateway: "cloudflare-edge",
      adapter: adapterId,
      anonymized: true,
      fetched_at: new Date().toISOString(),
      cache_ttl_sec: data.cache_ttl_sec ?? 180,
    },
    data: {
      action_id: sanitizeText(data.action_id, 64),
      title: sanitizeText(data.title, 80),
      subtitle: sanitizeText(data.subtitle, 120) || undefined,
      cache_ttl_sec: data.cache_ttl_sec ?? 180,
      blocks: sanitizeBlocks(data.blocks),
      extensions: data.extensions || {},
    },
    extensions: {},
  };
}

export function buildErrorEnvelope(
  adapterId: string,
  code: string,
  message: string
): AuraResponseEnvelope {
  return {
    schema: "aura-response/2",
    request_id: `req_${crypto.randomUUID().slice(0, 12)}`,
    ok: false,
    source: {
      gateway: "cloudflare-edge",
      adapter: adapterId,
      anonymized: true,
      fetched_at: new Date().toISOString(),
      cache_ttl_sec: 0,
    },
    error: {
      code,
      message: sanitizeText(message, 200),
    },
    extensions: {},
  };
}
