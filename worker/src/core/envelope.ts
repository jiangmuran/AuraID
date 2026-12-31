import type { AuraActionData, AuraBlock, AuraResponseEnvelope, AuraTone } from "../types";

const ALLOWED_TONES = new Set<AuraTone>(["neutral", "positive", "warning", "danger", "accent", "info"]);

function sanitizeTone(v: unknown, fallback: AuraTone): AuraTone {
  return typeof v === "string" && ALLOWED_TONES.has(v as AuraTone) ? (v as AuraTone) : fallback;
}

/**
 * Strips potentially unsafe HTML tags / raw URLs / non-primitive objects
 * so mobile clients ONLY ever receive clean, standardized display text.
 */
export function sanitizeText(v: unknown, maxLen = 280): string {
  if (v === null || v === undefined || typeof v === "object" || typeof v === "symbol") return "";
  let s = String(v)
    .replace(/<[^>]*>/g, " ")
    .replace(/https?:\/\/\S+/gi, "")
    .replace(/\s+/g, " ")
    .trim();
  if (s.toLowerCase() === "null" || s.toLowerCase() === "undefined") return "";
  if (s.length > maxLen) s = s.slice(0, maxLen - 1) + "…";
  return s;
}

export function sanitizeBlocks(blocks: unknown): AuraBlock[] {
  if (!Array.isArray(blocks)) return [];
  const clean: AuraBlock[] = [];
  for (const raw of blocks.slice(0, 32)) {
    if (!raw || typeof raw !== "object") continue;
    const b = raw as any;
    switch (b.type) {
      case "metrics": {
        if (!Array.isArray(b.items)) break;
        const items = b.items
          .slice(0, 16)
          .filter((i: any) => i && typeof i === "object")
          .map((i: any) => ({
            label: sanitizeText(i.label, 48),
            value: sanitizeText(i.value, 64),
            tone: sanitizeTone(i.tone, "neutral"),
          }))
          .filter((i: any) => i.label && i.value);
        if (items.length > 0) clean.push({ type: "metrics", title: sanitizeText(b.title, 64) || undefined, items });
        break;
      }
      case "progress": {
        if (!Array.isArray(b.items)) break;
        const items = b.items
          .slice(0, 16)
          .filter((i: any) => i && typeof i === "object")
          .map((i: any) => {
            const num = typeof i.ratio === "number" ? i.ratio : Number(i.ratio);
            return {
              label: sanitizeText(i.label, 64),
              detail: sanitizeText(i.detail, 64) || undefined,
              ratio: Math.max(0, Math.min(1, Number.isFinite(num) ? num : 0)),
              tone: sanitizeTone(i.tone, "accent"),
            };
          })
          .filter((i: any) => i.label);
        if (items.length > 0) clean.push({ type: "progress", title: sanitizeText(b.title, 64) || undefined, items });
        break;
      }
      case "key_values": {
        if (!Array.isArray(b.items)) break;
        const items = b.items
          .slice(0, 40)
          .filter((i: any) => i && typeof i === "object")
          .map((i: any) => ({ label: sanitizeText(i.label, 64), value: sanitizeText(i.value, 240) }))
          .filter((i: any) => i.label && i.value);
        if (items.length > 0) clean.push({ type: "key_values", title: sanitizeText(b.title, 64), items });
        break;
      }
      case "table": {
        if (!Array.isArray(b.columns) || !Array.isArray(b.rows)) break;
        const columns = b.columns.slice(0, 10).map((c: any) => sanitizeText(c, 32));
        if (columns.length === 0) break;
        const rows = b.rows
          .slice(0, 50)
          .filter((r: any) => Array.isArray(r))
          .map((r: any[]) => columns.map((_: string, idx: number) => sanitizeText(r[idx], 96)))
          .filter((r: string[]) => r.some((cell) => cell.length > 0));
        if (rows.length > 0) clean.push({ type: "table", title: sanitizeText(b.title, 64), columns, rows });
        break;
      }
      case "timeline": {
        if (!Array.isArray(b.events)) break;
        const events = b.events
          .slice(0, 30)
          .filter((e: any) => e && typeof e === "object")
          .map((e: any) => ({
            date: sanitizeText(e.date, 32),
            title: sanitizeText(e.title, 120),
            detail: sanitizeText(e.detail, 120) || undefined,
            tone: sanitizeTone(e.tone, "neutral"),
          }))
          .filter((e: any) => e.date || e.title);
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
            tone: sanitizeTone(b.tone, "info"),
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
      gateway: "auraid-gateway",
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
      extensions: {},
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
      gateway: "auraid-gateway",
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
