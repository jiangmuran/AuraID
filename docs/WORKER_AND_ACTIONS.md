# Action 模式与 Cloudflare Worker 边缘网关指南

AuraID v1.2 引入了 **多实体类型特征库（如学生 + 教师同库识别）**、**声明式 Action 实时在线查询模式** 以及 **Cloudflare Worker 边缘代理与 R2 差分分发网关**。

---

## 1. 整体架构

```text
[Android AuraID App]
   │  HMAC-SHA256 (X-Aura-Timestamp + X-Aura-Signature)
   ▼
[Cloudflare Worker Edge] ───(R2 Bucket)───▶ manifest.json + *.facepack + *.facepatch
   │                         (KV Store)  ──▶ Session Cookie 缓存 + 上游变更指纹
   │  匿名边缘节点发出，严格无 Referer / 无 Origin
   ▼
[上游业务系统 API]  (登录、成绩、考勤、课表、教师带教学生、名单变更检测)
   ▲
   │  Cron Trigger 检测到新增/变更照片时触发
[Python facepack Extractor (GitHub Actions / VPS / 本机)]
   └── 提取 InspireFace Pikachu-t4.0 向量 → `facepack publish` 原子推送到 R2
```

> **为什么需要把特征提取放在 Python 节点而非 Worker 内部？**
> Cloudflare Worker 运行在 V8 Isolate（128 MB 内存，不支持原生 C++ `libInspireFace.so`）。由 Worker Cron 负责高频匿名检测变更与状态记录，检测到照片变动时自动触发 `BUILD_DISPATCH_URL`（如 GitHub Actions 或你的 Python 节点）执行 `facepack build --base ...` 并通过 `facepack publish` 回传 R2，既保证 100% 比特一致的 `Pikachu-t4.0` 特征向量，又实现了零运维高可用边缘分发。

---

## 2. 通用 Action 数据模型（`action-response/1`）

### 2.1 在 `.facepack` 的 `schema_def` 中声明实体类型与 Action

```json
{
  "entity_types": {
    "student": {
      "label": "学生",
      "accent_color": "#30D158",
      "summary_fields": [...],
      "sections": [...],
      "actions": [
        {
          "id": "student_overview",
          "label": "学业总览",
          "icon": "insights",
          "endpoint": "/v1/action/student/overview",
          "auto_fetch": true,
          "cache_ttl_sec": 180
        },
        {
          "id": "student_exams",
          "label": "考试成绩",
          "icon": "grade",
          "endpoint": "/v1/action/student/exams",
          "auto_fetch": false,
          "cache_ttl_sec": 300
        }
      ]
    },
    "teacher": {
      "label": "教师",
      "accent_color": "#0A84FF",
      "summary_fields": [...],
      "sections": [...],
      "actions": [
        {
          "id": "teacher_detail",
          "label": "在教学生与详情",
          "icon": "groups",
          "endpoint": "/v1/action/teacher/detail",
          "auto_fetch": true,
          "cache_ttl_sec": 300
        }
      ]
    }
  }
}
```

### 2.2 统一返回协议（`action-response/1`）

任何后端只要按以下 JSON 结构返回，Android App 即可自动以 Apple 原生组件渲染：

* `metrics[]`：顶部 KPI 指标卡（支持 `neutral` / `positive` / `warning` / `danger` / `accent` 色调）
* `blocks[]`：支持 3 种通用视图块：
  * `type: "key_values"` — iOS 分组键值卡片
  * `type: "table"` — 课程表 / 考试成绩表
  * `type: "timeline"` — 每日考勤时间线

---

## 3. 鉴权机制（防重放 HMAC-SHA256）

App 对所有 `/v1/action/*` 与 `/v1/sync/*` 请求自动签名：

```text
canonical = "${METHOD}\n${PATH}\n${UNIX_TIMESTAMP_SEC}\n${SHA256_HEX(BODY)}"
X-Aura-Timestamp: <UNIX_TIMESTAMP_SEC>
X-Aura-Signature: HMAC_SHA256_HEX(CLIENT_API_KEY, canonical)
```

Worker 校验时间窗口（默认 ±300 秒）并以常量时间比对签名；上游访问统一在 `worker/src/upstream.ts` 中使用 `referrerPolicy: "no-referrer"` 且剥离 `Referer` / `Origin` 请求头。

---

## 4. Cloudflare Worker 部署步骤

```bash
cd worker
npm install

# 1. 创建 KV 与 R2 存储
npx wrangler kv namespace create AURA_KV
npx wrangler r2 bucket create auraid-packs

# 2. 将生成的 KV id 与你的 UPSTREAM_BASE_URL 填入 wrangler.toml

# 3. 写入敏感密钥（全部托管在 Cloudflare Secrets，切勿写入代码）
npx wrangler secret put CLIENT_API_KEY        # 手机端 App 填写的访问密钥
npx wrangler secret put ADMIN_PUBLISH_KEY     # facepack publish 上传密钥
npx wrangler secret put UPSTREAM_USERNAME     # 后台登录账号
npx wrangler secret put UPSTREAM_PASSWORD     # 后台登录密码
# 可选：检测到新照片时自动触发 GitHub Actions / 构建节点
npx wrangler secret put BUILD_DISPATCH_URL
npx wrangler secret put BUILD_DISPATCH_TOKEN

# 4. 部署上线
npx wrangler deploy
```

### 推送特征库到 Worker R2

```bash
facepack publish ./dist \
  --worker-url https://auraid-gateway.<your-subdomain>.workers.dev \
  --admin-key <ADMIN_PUBLISH_KEY>
```

上传顺序强制为**先传 `.facepack` 与 `.facepatch`，最后更新 `manifest.json`**，确保任何时刻正在同步的手机都不会读到半成品版本。

---

## 5. 异常与容灾设计

| 场景 | 自动处理策略 |
| --- | --- |
| **新手机首次安装** | 填写 Worker 地址与密钥后点击同步，检测到本地无库（`rev=0`），自动从 R2 拉取最新全量 `.facepack` 并校验 SHA-256。 |
| **手机数据丢失 / 卸载重装** | 同新手机逻辑，自动全量恢复，无需人工导出旧版本。 |
| **长时间未同步导致补丁链过长或断档** | 客户端发现补丁链缺失或总补丁体积 ≥ 全量包时，自动回退下载最新全量包并原子替换。 |
| **差分合入中途异常或本地库损坏** | `OtaSyncClient` 捕获异常后自动进入全量自愈同步；本地原库在下载与 SHA-256 校验通过前完全不被改写。 |
| **无网络 / 弱网环境** | 本地人脸识别 100% 离线照常工作；Action 面板命中 TTL 缓存直接展示，未命中时优雅提示错误并提供一键重试按钮。 |
| **上游 Session 过期** | Worker 检测到 `401` / 重定向 `login.php` 时自动清除 KV 旧 Cookie 并重新登录重试一次，对手机端无感。 |
