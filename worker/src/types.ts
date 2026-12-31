export type AuraTone = "neutral" | "positive" | "warning" | "danger" | "accent" | "info";

export interface Env {
  AURA_KV: KVNamespace;
  AURA_R2: R2Bucket;

  // Gateway & adapter selection ("campus" | "generic_rest" | "mock_demo")
  ADAPTER_ID?: string;
  UPSTREAM_BASE_URL?: string;
  UPSTREAM_LOGIN_PATH?: string;
  SESSION_TTL_SECONDS?: string;
  ALLOWED_CLOCK_SKEW_SECONDS?: string;
  GENERIC_ACTION_ROUTES_JSON?: string;

  // Secrets (configured via `wrangler secret put`)
  CLIENT_API_KEY: string;
  ADMIN_PUBLISH_KEY: string;
  UPSTREAM_USERNAME?: string;
  UPSTREAM_PASSWORD?: string;
  UPSTREAM_BEARER_TOKEN?: string;
  BUILD_DISPATCH_URL?: string;
  BUILD_DISPATCH_TOKEN?: string;
}

export interface AuraActionRequest {
  schema?: string;
  action_id: string;
  pack_id?: string;
  entity_id: string;
  entity_type?: string;
  raw_id?: string;
  params?: Record<string, string>;
}

export interface AuraMetricItem {
  label: string;
  value: string;
  tone?: AuraTone;
}

export interface AuraProgressItem {
  label: string;
  detail?: string;
  ratio: number; // 0.0 .. 1.0
  tone?: AuraTone;
}

export type AuraBlock =
  | {
      type: "metrics";
      title?: string;
      items: AuraMetricItem[];
    }
  | {
      type: "progress";
      title?: string;
      items: AuraProgressItem[];
    }
  | {
      type: "key_values";
      title: string;
      items: Array<{ label: string; value: string }>;
    }
  | {
      type: "table";
      title: string;
      columns: string[];
      rows: string[][];
    }
  | {
      type: "timeline";
      title: string;
      events: Array<{
        date: string;
        title: string;
        detail?: string;
        tone?: AuraTone;
      }>;
    }
  | {
      type: "notice";
      title: string;
      body: string;
      tone?: AuraTone;
    };

export interface AuraActionData {
  action_id: string;
  title: string;
  subtitle?: string;
  cache_ttl_sec?: number;
  blocks: AuraBlock[];
  extensions?: Record<string, unknown>;
}

export interface AuraResponseEnvelope {
  schema: "aura-response/2";
  request_id: string;
  ok: boolean;
  source: {
    gateway: "cloudflare-edge";
    adapter: string;
    anonymized: true;
    fetched_at: string;
    cache_ttl_sec: number;
  };
  data?: AuraActionData;
  error?: {
    code: string;
    message: string;
  };
  extensions: Record<string, unknown>;
}

export interface UpstreamAdapter {
  readonly id: string;
  executeAction(req: AuraActionRequest, env: Env): Promise<AuraActionData>;
  checkUpstreamFingerprint?(env: Env): Promise<string | null>;
}
