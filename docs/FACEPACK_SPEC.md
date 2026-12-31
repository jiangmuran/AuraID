# FacePack (`.facepack` / `.facepatch`) 标准规范 v1

AuraID 定义了一套跨平台、与具体业务完全解耦的人脸特征库存储与差分同步协议，包含 3 种标准产物：

1. **`.facepack`**：自包含的单文件 SQLite 3 数据库（全量分发、离线直导）
2. **`.facepatch`**：基于版本演进的差分增量补丁（UTF-8 JSON 或 Gzip 压缩 JSON）
3. **`manifest.json`**：静态 OTA 索引清单（可托管于任意 Nginx / OSS / S3 / GitHub Pages）

---

## 1. `.facepack` SQLite 结构

所有 `.facepack` 文件均以 `PRAGMA journal_mode=DELETE` 与 `VACUUM` 封装为干净单文件。

### 1.1 `pack_meta`（元信息表）

| Key | 示例值 | 说明 |
| --- | --- | --- |
| `format_version` | `"1"` | 协议主版本号 |
| `pack_id` | `"acme_staff"` | 特征库唯一标识（多库共存、补丁匹配依据） |
| `pack_name` | `"ACME 员工名录"` | UI 显示名称 |
| `description` | `"总部全员名录"` | 简介 |
| `revision` | `"12"` | 单调递增整数版本号，增量更新基线 |
| `model_id` | `"inspireface:Pikachu:4.0"` | **强校验模型指纹**，防止不同模型向量混用 |
| `model_name` | `"Pikachu"` | InspireFace 模型包名 |
| `embedding_dim` | `"512"` | 特征维度 |
| `recommended_threshold` | `"0.48"` | 推荐余弦阈值。用户未手动调过阈值时，App 采用当前库的该值（限定在 0.30 ~ 0.75，无效值按 0.48 处理） |
| `built_at` | `"2026-12-31T05:00:00Z"` | UTC 构建时间 |
| `schema_def` | `{...}` | 声明式 UI 展示规则 JSON（见第 2 节） |

### 1.2 `entities`（人员/实体表）

| Column | Type | 说明 |
| --- | --- | --- |
| `entity_id` | `TEXT PRIMARY KEY` | 业务主键（学号/工号/访客 ID） |
| `display_name` | `TEXT NOT NULL` | 主显示姓名 |
| `subtitle` | `TEXT` | 副标题（护照名/英文名/部门等） |
| `status_text` | `TEXT` | 状态摘要（如 `Studying`、`在职`、`VIP`） |
| `fields_json` | `TEXT NOT NULL` | 全部结构化字段 JSON 字典（键值均为字符串） |
| `avatar_webp` | `BLOB` | 可选 160×160 人脸居中裁剪 WebP 缩略图 |
| `content_hash` | `TEXT NOT NULL` | 实体全内容 SHA-256，用于精确差分 |
| `updated_at` | `TEXT` | 业务记录最后更新时间 |

### 1.3 `embeddings`（特征向量表，支持 1:N 一人多照）

| Column | Type | 说明 |
| --- | --- | --- |
| `embedding_id` | `TEXT PRIMARY KEY` | 特征唯一 ID（如 `E1001:primary`, `E1001:p1`） |
| `entity_id` | `TEXT NOT NULL` | 外键关联 `entities(entity_id)`（级联删除） |
| `vector` | `BLOB NOT NULL` | Little-Endian IEEE-754 `float32[512]`（2048 字节），**已做 L2 单位归一化** |
| `quality` | `REAL NOT NULL` | InspireFace 人脸质量分 `[0.0, 1.0]` |
| `source_hash` | `TEXT NOT NULL` | 源图 SHA-256，用于增量构建跳过未变照片 |
| `created_at` | `TEXT` | 提取时间 |

---

## 2. 声明式 UI 展示规则（`schema_def`）

App 端不硬编码业务字段，完全按 `pack_meta.schema_def` 动态渲染：

```json
{
  "primary_label": "name",
  "secondary_label": "english_name",
  "highlight_fields": [
    {"key": "status", "label": "状态", "kind": "status"},
    {"key": "department", "label": "部门"}
  ],
  "summary_fields": [
    {"key": "employee_id", "label": "工号"},
    {"key": "department", "label": "部门"},
    {"key": "title", "label": "职位"},
    {"key": "office", "label": "办公地点"}
  ],
  "sections": [
    {
      "title": "基本信息",
      "fields": [
        {"key": "employee_id", "label": "工号"},
        {"key": "name", "label": "姓名"}
      ]
    }
  ]
}
```

* `summary_fields`：渲染在识别成功后的底部 Bento 核心网格中（建议 4 ~ 8 项）。
* `sections`：上滑展开后的分组档案列表。任何不在 `sections` 里的 `fields_json` 原始字段也会自动归入底部“其他原始字段”，保证**所有信息均可查**。

---

## 3. `.facepatch` 差分补丁格式

文件支持明文 JSON 或 Gzip 压缩（客户端按魔数 `0x1F 0x8B` 自动解压）：

```json
{
  "format": "facepatch/1",
  "pack_id": "acme_staff",
  "model_id": "inspireface:Pikachu:4.0",
  "from_revision": 1,
  "to_revision": 2,
  "built_at": "2026-12-31T06:00:00Z",
  "meta_updates": { "revision": "2", "entity_count": "578" },
  "upsert_entities": [
    {
      "entity_id": "E1009",
      "display_name": "张三",
      "subtitle": "Zhang San",
      "status_text": "在职",
      "fields_json": "{\"id\":\"E1009\",\"name\":\"张三\"}",
      "avatar_webp_b64": "...",
      "content_hash": "...",
      "updated_at": "..."
    }
  ],
  "delete_entity_ids": ["E1002"],
  "upsert_embeddings": [
    {
      "embedding_id": "E1009:primary",
      "entity_id": "E1009",
      "vector_f32_b64": "...",
      "quality": 0.88,
      "source_hash": "...",
      "created_at": "..."
    }
  ],
  "delete_embedding_ids": []
}
```

客户端合入时必须在单个 SQLite 事务内校验 `pack_id`、`model_id` 与 `local_revision == from_revision`，全部成功后再原子提交并热重载内存向量矩阵。

实现客户端时注意：

* 补丁只携带照片有变化的特征。仅修改文字信息的人员只出现在 `upsert_entities` 中，其向量必须原样保留。
* 因此更新 `entities` 须使用 `UPDATE` 或 `ON CONFLICT DO UPDATE`，**不可使用 `INSERT OR REPLACE`**：后者会先删除旧行，并经外键级联删除该人员的全部向量。
* 若 `meta_updates` 含 `embedding_count`，提交前须核对 `embeddings` 实际条数；不一致时回滚，改为下载全量包。

---

## 4. `manifest.json` 静态 OTA 同步清单

```json
{
  "format": "facepack-manifest/1",
  "pack_id": "acme_staff",
  "pack_name": "ACME 员工名录",
  "model_id": "inspireface:Pikachu:4.0",
  "embedding_dim": 512,
  "latest_revision": 3,
  "updated_at": "2026-12-31T08:00:00Z",
  "entity_count": 580,
  "embedding_count": 560,
  "full_pack": {
    "file": "acme_staff.facepack",
    "sha256": "...",
    "size_bytes": 5242880
  },
  "patches": [
    {
      "from_revision": 1,
      "to_revision": 2,
      "file": "patch_1_to_2.facepatch",
      "sha256": "...",
      "size_bytes": 12480
    },
    {
      "from_revision": 2,
      "to_revision": 3,
      "file": "patch_2_to_3.facepatch",
      "sha256": "...",
      "size_bytes": 8910
    }
  ]
}
```

同步策略：
1. 若 `local_revision >= latest_revision`：无需更新。例外：版本号相同但本地特征条数少于 `embedding_count` 时，说明本地库已损坏，按第 3 条处理。
2. 若本地已有同 `pack_id` 且存在连续补丁链（且总补丁体积 < 全量包体积）：逐个下载、校验 SHA-256 并事务合入。
3. 否则：直接下载 `full_pack`，校验 SHA-256 后原子替换。
