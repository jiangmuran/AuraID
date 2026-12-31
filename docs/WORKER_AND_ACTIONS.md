# AuraID 远程网关与 Action 接入指南

AuraID 将手机客户端与任何后端基础设施彻底解耦。**无论你使用 Go、Python FastAPI、Node.js、Rust、自建 Nginx 还是 Cloudflare Workers 等任意边缘平台**，只需实现以下标准 HTTP 契约，即可为 AuraID 提供安全、匿名、带缓存的实时 Action 查询与差分 `.facepack` / `.facepatch` 同步。

---

## 1. 标准网关 HTTP 契约（平台无关）

| 路由 | 鉴权 | 用途 |
| --- | --- | --- |
| `GET /health` | 公开 | 健康检查 |
| `GET /v1/sync/manifest.json` | HMAC-SHA256 | 获取最新 `manifest.json`（含全量包与差分补丁链） |
| `GET /v1/sync/files/:filename` | HMAC-SHA256 | 下载 `.facepack` 或 `.facepatch` |
| `POST /v1/action/:action_id` | HMAC-SHA256 | 接收 `aura-action-request/2`，匿名代理上游并返回 `aura-response/2` |
| `PUT /v1/admin/publish/:filename` | `Bearer <ADMIN_PUBLISH_KEY>` | 供 `facepack publish` 原子发布新版特征库与补丁 |

---

## 2. 鉴权规范（防重放 HMAC-SHA256）

客户端自动对所有 `/v1/sync/*` 与 `/v1/action/*` 请求附带签名头：

```text
canonical = "${METHOD}\n${PATH}\n${UNIX_TIMESTAMP_SEC}\n${SHA256_HEX(BODY)}"
X-Aura-Timestamp: <UNIX_TIMESTAMP_SEC>
X-Aura-Signature: HMAC_SHA256_HEX(CLIENT_API_KEY, canonical)
```

网关校验时间戳窗口（建议 ±300s）并以常量时间比对签名；对上游系统发起转发时强制使用 `no-referrer` 且剥离 `Referer` / `Origin` / 客户端 IP，防止泄露终端来源。

---

## 3. 参考实现：`worker/`（可选 Serverless 模板）

本仓库在 `worker/` 中附带了一套轻量的 TypeScript 边缘网关参考实现（以 Wrangler / KV / R2 为例），默认提供两个行业无关适配器：

* **`mock_demo`**：零外部依赖演示适配器，直接返回 6 种通用视图块；
* **`generic_rest`**：零代码 REST 代理，通过 `GENERIC_ACTION_ROUTES_JSON` 即可转发任意企业 API 并规范化为 `aura-response/2`。

> 如果你的团队已有内部 K8s / FastAPI / Go 服务，可直接对照 `docs/UNIFIED_DATA_STANDARD.md` 在现有后端挂载上述 5 个路由，完全不依赖 Cloudflare。

### 参考部署步骤（可选）

```bash
cd worker
npm install
npx wrangler kv namespace create AURA_KV
npx wrangler r2 bucket create auraid-packs
# 将 KV id 与 ADAPTER_ID 写入 wrangler.toml
npx wrangler secret put CLIENT_API_KEY
npx wrangler secret put ADMIN_PUBLISH_KEY
npx wrangler deploy
```

### 推送特征库到任意兼容网关

```bash
facepack publish ./dist \
  --gateway-url https://api.example.com \
  --admin-key <ADMIN_PUBLISH_KEY>
```

---

## 4. 异常与容灾设计

| 场景 | 客户端自动策略 |
| --- | --- |
| **新手机 / 卸载重装** | 检测到本地无库（`rev=0`），自动下载全量 `.facepack` 并校验 SHA-256 后原子启用。 |
| **版本断档 / 补丁合入失败** | 捕获异常后自动切换全量自愈同步；校验通过前绝不破坏本地已有 SQLite 库。 |
| **弱网 / 完全离线** | 本地人脸识别 100% 离线照常工作；Action 面板优先命中本地与网关 TTL 缓存，离线时优雅提示重试。 |
