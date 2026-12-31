import type { Env, UpstreamAdapter } from "../types";
import { genericRestAdapter } from "./genericRest";
import { mockDemoAdapter } from "./mockDemo";

const ADAPTERS: Record<string, UpstreamAdapter> = {
  generic_rest: genericRestAdapter,
  mock_demo: mockDemoAdapter,
};

export function resolveAdapter(env: Env): UpstreamAdapter {
  const id = (env.ADAPTER_ID || "mock_demo").trim().toLowerCase();
  return ADAPTERS[id] || mockDemoAdapter;
}
