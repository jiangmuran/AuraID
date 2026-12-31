import assert from "node:assert/strict";
import { createServer, request as httpRequest } from "node:http";
import { after, before, beforeEach, test } from "node:test";
import { unstable_dev } from "wrangler";

const CLIENT_API_KEY = "test-client-key";

let upstream;
let worker;
let lookups = [];

before(async () => {
  // Stands in for the business system behind the gateway: every person has their own record.
  upstream = createServer((req, res) => {
    const id = req.url.split("/").pop();
    lookups.push(id);
    res.setHeader("Content-Type", "application/json");
    res.end(JSON.stringify({ department: `Department of ${id}` }));
  });
  await new Promise((resolve) => upstream.listen(0, "127.0.0.1", resolve));

  const route = { path: "/people/{id}", title: "Profile", fields: [{ label: "Department", json_path: "department" }] };
  worker = await unstable_dev("src/index.ts", {
    config: "wrangler.toml",
    ip: "127.0.0.1",
    persist: false,
    logLevel: "error",
    vars: {
      ADAPTER_ID: "generic_rest",
      UPSTREAM_BASE_URL: `http://127.0.0.1:${upstream.address().port}`,
      GENERIC_ACTION_ROUTES_JSON: JSON.stringify({ profile: route, contact: route }),
      CLIENT_API_KEY,
    },
    experimental: { disableExperimentalWarning: true },
  });
});

after(async () => {
  await worker?.stop();
  upstream?.close();
});

beforeEach(() => {
  lookups = [];
});

/** Uses node:http because Wrangler sends every fetch() through HTTPS_PROXY when one is set, even to localhost. */
function post(path, body) {
  return new Promise((resolve, reject) => {
    const headers = { "Content-Type": "application/json", "X-Aura-Key": CLIENT_API_KEY };
    const req = httpRequest({ host: "127.0.0.1", port: worker.port, path, method: "POST", headers }, async (res) => {
      let text = "";
      for await (const chunk of res) text += chunk;
      resolve({ status: res.statusCode, text });
    });
    req.on("error", reject);
    req.end(JSON.stringify(body));
  });
}

async function department(request, action = "profile") {
  const { status, text } = await post(`/v1/action/${action}`, request);
  assert.equal(status, 200, text);
  return JSON.parse(text).data.blocks[0].items[0].value;
}

test("a cached record is never returned for a different raw_id", async () => {
  // Same entity_id, different upstream person: a corrected raw_id, or two packs that both number people from 1.
  assert.equal(await department({ action_id: "profile", entity_id: "1", raw_id: "E1001" }), "Department of E1001");
  assert.equal(await department({ action_id: "profile", entity_id: "1", raw_id: "E2002" }), "Department of E2002");
});

test("an action named only in the path has its own cache entry", async () => {
  const person = { entity_id: "employee:E3003" };
  await department(person, "profile");
  await department(person, "contact");
  assert.deepEqual(lookups, ["E3003", "E3003"]);
});

test("repeating a request is answered from the cache", async () => {
  const request = { action_id: "profile", entity_id: "employee:E4004", raw_id: "E4004", params: { ref_code: "R4" } };
  await department(request);
  await department(request);
  assert.deepEqual(lookups, ["E4004"]);
});
