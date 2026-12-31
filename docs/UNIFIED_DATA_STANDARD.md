# AuraID 统一数据标准规范 v2 (`aura-schema/2`)

本规范定义了一套**行业无关、前后端统一、严格脱敏且高度可扩展**的数据契约，覆盖离线特征库（`.facepack`）、差分补丁（`.facepatch`）与在线实时查询（Cloudflare Worker `aura-response/2`）。

---

## 核心设计原则

1. **端云严格隔离，手机零触碰原始数据**：
   * 手机端**永远不直连**任何业务数据库或原始业务接口，也不存储未清洗的原始库表字段。
   * 所有在线查询必须经由 **Cloudflare Worker 边缘网关** 以匿名节点发出（强制 `no-referrer`，剥离 `Referer` / `Origin` / 客户端 IP），并在边缘层完成数据清洗、脱敏与标准化后，再返回给手机端。
2. **单一语义视图模型，适配全行业**：
   * 无论是学校（学生/教师）、企业（员工/外包/访客）、医疗（患者/医护）、酒店（VIP 会员）还是工厂（班组/安检），离线档案与在线 Action 全部共享同一套 **6 种原子视图块（`AuraBlock`）** 与 **声明式实体类型（`entity_types`）**。
   * 客户端 App 零业务硬编码；新增行业或字段只需更新 `.facepack` 的 `schema_def` 与 Worker Adapter，无需发版客户端。
3. **前向兼容与命名空间扩展**：
   * 所有结构均带 `schema` 版本号与可选 `extensions` 命名空间字典（如 `"ext.campus"`、`"ext.hr"`、`"ext.retail"`）。
   * 客户端遇到未知的未来 `block.type` 时静默忽略，确保旧版 App 永不崩溃。

---

## 1. 通用实体模型（`aura-entity/2`）

离线 `.facepack` 中的每个实体（`entities` 表）严格存储经过白名单标准化后的展示属性：

```json
{
  "entity_id": "student:2026001",
  "entity_type": "student",
  "display_name": "Kim Minjun",
  "subtitle": "KIM MINJUN · Korea · IELTS",
  "status_text": "Studying",
  "fields_json": {
    "entity_type": "student",
    "id": "2026001",
    "tags": "Korea|IELTS|Studying",
    "course_display": "IELTS Intensive",
    "tuition_display": "USD 4,200 · PAID"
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

### 3.1 手机端 → Cloudflare Worker 请求（零原始字段外泄）

```http
POST /v1/action/<action_id>
Content-Type: application/json
X-Aura-Timestamp: 1767161700
X-Aura-Signature: <HMAC-SHA256>

{
  "schema": "aura-action-request/2",
  "action_id": "student_overview",
  "pack_id": "cia_campus",
  "entity_id": "student:2026001",
  "entity_type": "student",
  "params": {
    "ref_code": "S2026001"
  }
}
```

### 3.2 Cloudflare Worker → 手机端标准响应（`aura-response/2`）

```json
{
  "schema": "aura-response/2",
  "request_id": "req_9f2c1a",
  "ok": true,
  "source": {
    "gateway": "cloudflare-edge",
    "adapter": "campus",
    "anonymized": true,
    "fetched_at": "2026-12-31T06:15:00Z",
    "cache_ttl_sec": 180
  },
  "data": {
    "action_id": "student_overview",
    "title": "实时学业总览",
    "subtitle": "经边缘节点匿名标准化",
    "blocks": [
      {
        "type": "metrics",
        "title": "核心指标",
        "items": [
          {"label": "出勤率", "value": "96.4%", "tone": "positive"},
          {"label": "缺勤", "value": "2 节", "tone": "warning"},
          {"label": "每日课时", "value": "8 节", "tone": "accent"}
        ]
      },
      {
        "type": "progress",
        "title": "修读进度",
        "items": [
          {"label": "出勤达标率", "detail": "96.4% / 80%", "ratio": 0.964, "tone": "positive"}
        ]
      },
      {
        "type": "table",
        "title": "今日课程表",
        "columns": ["节次", "时间", "教室 / 课程", "教师"],
        "rows": [
          ["P1", "08:00-08:45", "B201 · 1:1 Speaking", "T. LUCILLE"]
        ]
      },
      {
        "type": "timeline",
        "title": "近期考勤",
        "events": [
          {"date": "2026-12-30", "title": "出勤 8 · 缺勤 0", "detail": "全勤", "tone": "positive"}
        ]
      },
      {
        "type": "key_values",
        "title": "入学测试",
        "items": [
          {"label": "听力 (L)", "value": "72"},
          {"label": "阅读 (R)", "value": "68"}
        ]
      },
      {
        "type": "notice",
        "title": "教务提示",
        "body": "本周期出勤表现优秀，无异常预警。",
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

## 5. Worker 插件化 Adapter 接入规范

在 `worker/src/adapters/` 新增任意行业适配器只需实现 `UpstreamAdapter` 接口：

```ts
export interface UpstreamAdapter {
  readonly id: string;
  executeAction(req: AuraActionRequest, env: Env): Promise<AuraActionData>;
  checkUpstreamFingerprint?(env: Env): Promise<string | null>;
}
```

内置 3 个开箱即用适配器（通过 `wrangler.toml` 的 `ADAPTER_ID` 切换）：
1. **`campus`**：校园师生管理适配器（登录态缓存 + 成绩/考勤/课表/教师带教学生聚合）。
2. **`generic_rest`**：零代码通用 REST 适配器，通过 `GENERIC_ACTION_ROUTES_JSON` 即可匿名转发并映射任意企业 HTTP API。
3. **`mock_demo`**：内置多行业演示适配器（无需上游服务器即可验证全流程）。
