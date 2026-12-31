export interface Env {
  AURA_KV: KVNamespace;
  AURA_R2: R2Bucket;

  // Public vars
  UPSTREAM_BASE_URL: string;
  UPSTREAM_LOGIN_PATH?: string;
  SESSION_TTL_SECONDS?: string;
  ALLOWED_CLOCK_SKEW_SECONDS?: string;

  // Secrets
  CLIENT_API_KEY: string;
  ADMIN_PUBLISH_KEY: string;
  UPSTREAM_USERNAME?: string;
  UPSTREAM_PASSWORD?: string;
  BUILD_DISPATCH_URL?: string;
  BUILD_DISPATCH_TOKEN?: string;
}

export interface ActionRequestPayload {
  action_id: string;
  pack_id?: string;
  entity_id: string;
  entity_type?: string;
  raw_id: string;
  fields?: Record<string, string>;
}

export interface ActionMetric {
  label: string;
  value: string;
  tone?: "neutral" | "positive" | "warning" | "danger" | "accent";
}

export interface ActionKeyValueBlock {
  type: "key_values";
  title: string;
  items: Array<{ label: string; value: string }>;
}

export interface ActionTableBlock {
  type: "table";
  title: string;
  columns: string[];
  rows: string[][];
}

export interface ActionTimelineBlock {
  type: "timeline";
  title: string;
  events: Array<{
    date: string;
    title: string;
    detail?: string;
    tone?: "neutral" | "positive" | "warning" | "danger";
  }>;
}

export type ActionBlock = ActionKeyValueBlock | ActionTableBlock | ActionTimelineBlock;

export interface ActionResponsePayload {
  format: "action-response/1";
  ok: boolean;
  action_id: string;
  title: string;
  subtitle?: string;
  fetched_at: string;
  metrics: ActionMetric[];
  blocks: ActionBlock[];
  error?: string;
}
