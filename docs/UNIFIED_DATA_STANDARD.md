# AuraID 统一数据标准规范 v2 (`aura-schema/2`)

本规范定义了一套**行业无关、网关平台无关、前后端统一且严格脱敏**的数据契约，覆盖离线特征库（`.facepack`）、差分补丁（`.facepatch`）与在线实时查询协议（`aura-response/2`）。

---

## 核心设计原则

1. **端云严格隔离，手机零触碰原始数据**：
   * 手机端**永远不直连**任何业务数据库或原始业务接口，也不存储未清洗的原始库表字段。
   * 所有在线查询必须经由你自建或托管的 **匿名边缘/反向代理网关**（可使用任意技术栈实现：Go / Node.js / Python FastAPI / Rust / Nginx / 边缘无服务器函数等）发出，强制剥离 `Referer` / `Origin` / 客户端 IP，并在网关层完成清洗、脱敏与标准化后再返回给手机端。
2. **单一语义视图模型，适配全行业**：
   * 无论是企业（员工/外包/访客）、教育、医疗、酒店 VIP 还是工厂门禁，离线档案与在线 Action 全部共享同一套 **6 种原子视图块（`AuraBlock`）** 与 **声明式实体类型（`entity_types`）**。
   * 客户端 App 零业务硬编码；新增行业或字段只需更新 `.facepack` 的 `schema_def` 与网关适配器，无需发版客户端。
3. **前向兼容与命名空间扩展**：
   * 所有结构均带 `schema` 版本号与可选 `extensions` 命名空间字典（如 `"ext.hr"`、`"ext.retail"`、`"ext.medical"`）。
   * 客户端遇到未知的未来 `block.type` 时静默忽略，确保旧版 App 永不崩溃。

---

## 1. 通用实体模型（`aura-entity/2`）

离线 `.facepack` 中的每个实体（`entities` 表）严格存储经过白名单标准化后的展示属性：

```json
{
  "entity_id": "employee:E1001",
  "entity_type": "employee",
  "display_name": "Alice Lin",
  "subtitle": "Engineering · Shanghai",
  "status_text": "Active",
  "fields_json": {
    "entity_type": "employee",
    "id": "E1001",
    "tags": "Engineering|Shanghai|Active",
    "department": "Engineering",
    "office": "A-12F"
  }
}
```

* **`entity_id`**：通用不透明主键（推荐 `<entity_type>:<business_id>`，保证多实体同库零冲突）。
* **`tags`**：用 `|` 分隔的 1~3 个核心短标签，直接驱动取景器悬浮铭牌，**App 端不再硬编码猜测字段名**。
* **白名单净化**：建库与 Worker 转换阶段自动剔除密码哈希、内部 token、路径与未声明的原始库字段。

---

## 2. 实体类型与声明式 `schema_def`

```json
{
  "schema": "aura-schema/2",
  "entity_types": {
    "employee": {
      "label": "员工",
      "accent_color": "#0A84FF",
      "tag_keys": ["department", "office", "status"],
      "summary_fields": [
        {"key": "employee_id", "label": "工号"},
        {"key": "department", "label": "部门"},
        {"key": "title", "label": "职位"},
        {"key": "office", "label": "办公地点"}
      ],
      "sections": [
        {
          "title": "基础档案",
          "fields": [
            {"key": "employee_id", "label": "工号"},
            {"key": "email", "label": "邮箱"},
            {"key": "phone", "label": "电话"}
          ]
        }
      ],
      "actions": [
        {
          "id": "hr_overview",
          "label": "实时考勤与排班",
          "icon": "insights",
          "endpoint": "/v1/action/hr_overview",
          "auto_fetch": true,
          "cache_ttl_sec": 180
        }
      ]
    }
  }
}
```

---

## 3. 统一网关请求与响应信封（`aura-response/2`）

### 3.1 手机端 → 远程网关请求（零原始字段外泄）

```http
POST /v1/action/<action_id>
Content-Type: application/json
X-Aura-Timestamp: 1767161700
X-Aura-Signature: <HMAC-SHA256>

{
  "schema": "aura-action-request/2",
  "action_id": "hr_overview",
  "pack_id": "acme_staff",
  "entity_id": "employee:E1001",
  "entity_type": "employee",
  "params": {
    "ref_code": "E1001"
  }
}
```

### 3.2 远程网关 → 手机端标准响应（`aura-response/2`）

```json
{
  "schema": "aura-response/2",
  "request_id": "req_9f2c1a",
  "ok": true,
  "source": {
    "gateway": "auraid-gateway",
    "adapter": "generic_rest",
    "anonymized": true,
    "fetched_at": "2026-12-31T06:15:00Z",
    "cache_ttl_sec": 600
  },
  "data": {
    "action_id": "hr_overview",
    "title": "实时动态档案",
    "subtitle": "经网关匿名标准化",
    "blocks": [
      {
        "type": "metrics",
        "title": "核心指标",
        "items": [
          {"label": "本月出勤", "value": "98.4%", "tone": "positive"},
          {"label": "异常预警", "value": "0", "tone": "positive"},
          {"label": "当前班次", "value": "日班 A", "tone": "accent"}
        ]
      },
      {
        "type": "progress",
        "title": "周期进度",
        "items": [
          {"label": "季度目标完成度", "detail": "82% / 100%", "ratio": 0.82, "tone": "positive"}
        ]
      },
      {
        "type": "table",
        "title": "今日排班",
        "columns": ["时段", "时间", "地点 / 事项", "负责人"],
        "rows": [
          ["01", "09:00-10:30", "A301 · 项目评审", "Alice Lin"]
        ]
      },
      {
        "type": "timeline",
        "title": "近期通行记录",
        "events": [
          {"date": "2026-12-30", "title": "正常签到", "detail": "东门主通道", "tone": "positive"}
        ]
      },
      {
        "type": "key_values",
        "title": "扩展属性",
        "items": [
          {"label": "权限级别", "value": "L3 · 研发区"},
          {"label": "直属主管", "value": "Marcus Chen"}
        ]
      },
      {
        "type": "notice",
        "title": "状态提示",
        "body": "权限与通行状态正常，无待处理提醒。",
        "tone": "positive"
      }
    ]
  },
  "extensions": {}
}
```

---

## 4. 6 种通用语义视图块（跨行业映射示例）

| Block Type | 教育 / 校园 | 企业 / HR | 酒店 / VIP 零售 | 医疗 / 康养 |
| --- | --- | --- | --- | --- |
| `metrics` | 出勤率 / 总分 / 课时 | 本月出勤 / 绩效 / 年假 | 积分 / 消费等级 / 入住次数 | 体温 / 血压 / 复诊次数 |
| `progress` | 课程完成度 / 学费进度 | OKR 进度 / 培训完成率 | 会员保级进度 | 康复疗程进度 |
| `table` | 课程表 / 周测月测成绩 | 排班表 / 审批记录 | 历史订单 / 权益清单 | 用药清单 / 检验报告 |
| `timeline` | 每日考勤轨迹 | 门禁打卡记录 | 贵宾到店记录 | 就诊与随访时间线 |
| `key_values` | 入学测试 / 签证 / 住宿 | 合同 / 紧急联系人 / 权限 | 房型偏好 / 饮食禁忌 | 血型 / 主治医生 / 病区 |
| `notice` | 签证到期 / 欠费提醒 | 安全准入提示 | VIP 接待专属话术 | 过敏史高危预警 |

---

## 5. 网关平台无关与插件化 Adapter 规范

任何 HTTP 后端（Go / Python FastAPI / Node.js / Rust / Nginx / 无服务器边缘函数）只要实现以下 3 组标准接口，即可无缝对接 AuraID Android 客户端：

* `GET /v1/sync/manifest.json` & `GET /v1/sync/files/:name`（HMAC-SHA256 鉴权的 `.facepack` / `.facepatch` 分发）
* `POST /v1/action/<action_id>`（HMAC-SHA256 鉴权的匿名实时查询，返回 `aura-response/2`）
* `PUT /v1/admin/publish/:name`（供 `facepack publish` 原子发布新版特征库与补丁）

仓库中的 `worker/` 目录提供了一套开箱即用的 TypeScript 边缘网关参考实现，内置两个通用适配器（通过 `ADAPTER_ID` 切换）：
1. **`mock_demo`**（默认）：零外部依赖的多行业演示适配器，部署即可验证 6 种视图块。
2. **`generic_rest`**：零代码通用 REST 代理适配器，通过 `GENERIC_ACTION_ROUTES_JSON` 即可匿名无 Referer 转发并映射任意企业 HTTP API。
