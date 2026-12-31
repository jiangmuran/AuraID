import { sanitizeText } from "../core/envelope";
import { anonymousEdgeFetch } from "../core/http";
import type { AuraActionData, AuraActionRequest, AuraBlock, Env, UpstreamAdapter } from "../types";

interface GenericRouteRule {
  path: string; // e.g. "/api/v1/employees/{id}"
  title: string;
  fields?: Array<{ label: string; json_path: string }>;
}

/**
 * Universal zero-code REST adapter for ANY industry (HR, CRM, Retail VIP, Access Control, Healthcare).
 * Configure `GENERIC_ACTION_ROUTES_JSON` in wrangler.toml + `UPSTREAM_BEARER_TOKEN` secret.
 */
export const genericRestAdapter: UpstreamAdapter = {
  id: "generic_rest",

  async executeAction(req: AuraActionRequest, env: Env): Promise<AuraActionData> {
    const base = (env.UPSTREAM_BASE_URL || "").replace(/\/+$/, "");
    if (!base) throw new Error("UPSTREAM_BASE_URL not configured");

    const routes: Record<string, GenericRouteRule> = JSON.parse(env.GENERIC_ACTION_ROUTES_JSON || "{}");
    const rule = routes[req.action_id];
    if (!rule) throw new Error(`No route configured for action_id=${req.action_id}`);

    const rawId = sanitizeText(req.raw_id || req.entity_id.split(":").pop());
    const resolvedPath = rule.path.replace(/\{id\}/g, encodeURIComponent(rawId));
    const headers: Record<string, string> = {};
    if (env.UPSTREAM_BEARER_TOKEN) {
      headers["Authorization"] = `Bearer ${env.UPSTREAM_BEARER_TOKEN}`;
    }

    const resp = await anonymousEdgeFetch(`${base}${resolvedPath}`, {
      method: "GET",
      headers,
    });
    if (!resp.ok) throw new Error(`Upstream HTTP ${resp.status}`);
    const payload: any = await resp.json();

    // If upstream already returns `aura-response/2` blocks, accept directly (sanitized by envelope)
    if (Array.isArray(payload?.blocks)) {
      return {
        action_id: req.action_id,
        title: sanitizeText(payload.title || rule.title),
        subtitle: "经边缘节点匿名标准化",
        blocks: payload.blocks as AuraBlock[],
      };
    }

    const items = (rule.fields || [])
      .map((f) => ({ label: f.label, value: sanitizeText(readJsonPath(payload, f.json_path)) }))
      .filter((i) => i.value.length > 0);

    return {
      action_id: req.action_id,
      title: rule.title,
      subtitle: "经边缘节点匿名标准化",
      blocks: items.length > 0
        ? [{ type: "key_values", title: rule.title, items }]
        : [{ type: "notice", title: rule.title, body: "上游接口未返回可展示字段。", tone: "info" }],
    };
  },
};

function readJsonPath(obj: any, path: string): unknown {
  return path.split(".").reduce((cur, key) => (cur && typeof cur === "object" ? cur[key] : undefined), obj);
}
