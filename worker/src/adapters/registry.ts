import type { Env, UpstreamAdapter } from "../types";
import { campusAdapter } from "./campus";
import { genericRestAdapter } from "./genericRest";
import { mockDemoAdapter } from "./mockDemo";

const ADAPTERS: Record<string, UpstreamAdapter> = {
  campus: campusAdapter,
  generic_rest: genericRestAdapter,
  mock_demo: mockDemoAdapter,
};

export function resolveAdapter(env: Env): UpstreamAdapter {
  const id = (env.ADAPTER_ID || "campus").trim().toLowerCase();
  return ADAPTERS[id] || mockDemoAdapter;
}
