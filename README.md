# AuraID

**一套基于 InsightFace / InspireFace 的通用离线人脸特征库（`.facepack` / `.facepatch`）标准与 Apple 风格 Android 实时识别应用。**

AuraID 将“数据采集与预处理 → 标准化特征打包 → 差分增量同步 → 手机端低功耗离线实时识别”解耦成一套通用框架：

* **业务彻底解耦**：App 不写死任何业务字段。通过 `.facepack` 内的声明式 `schema_def`，导入学校库即展示学号/国籍/课程/中介/学费，导入企业库即展示工号/部门/职位，导入访客库即展示来访单位与有效期。
* **跨端特征 100% 同源**：Python 建库工具与 Android App 共用完全一致的 **InspireFace (`Pikachu-t4.0`)** 权重（实测向量余弦一致性 `0.9999999`，最大绝对误差 `0.0`）。
* **极轻性能、完全离线**：纯 CPU 实时运行 `LIGHT_TRACK` 跟踪 + 按 `trackId` 懒提特征 + 内存连续矩阵 1:N 线性检索（耗时与特征条数成正比；2.1 GHz 服务器 CPU 单线程实测 500 条约 0.25 ms、5,000 条约 2.6 ms，手机请以实机为准），不依赖云端与旗舰芯片。
* **差分增量更新**：支持纯离线导入 `.facepack`（全量）与 `.facepatch`（增量补丁），也支持对接任意静态 HTTP/HTTPS `manifest.json` 实现零后端一键差分 OTA 同步。
* **Apple 设计语言**：暗夜光学取景、精密四角对焦框、弹簧物理动画、毛玻璃档案卡与 iOS 分组列表（无胶囊堆砌），支持后摄补光灯、多脸切换与全量名录搜索。

---

## 目录结构

```text
AuraID/
├── README.md                     # 本说明文档
├── LICENSE                       # Apache-2.0
├── docs/
│   ├── UNIFIED_DATA_STANDARD.md  # AuraID v2 统一跨行业数据标准规范 (`aura-schema/2` & `aura-response/2`)
│   ├── FACEPACK_SPEC.md          # .facepack / .facepatch / manifest.json 完整规范
│   ├── IMAGE_PREPROCESSING.md    # 多系统图片预处理标准与质检指南
│   ├── WORKER_AND_ACTIONS.md     # 远程网关协议规范与可选参考实现指南
│   └── DEBUGGING.md              # 端到端调试手册（阈值调优、旋转校准、ADB 日志、OTA 联调）
├── worker/                       # 可选 Serverless 边缘网关参考实现（纯通用 generic_rest + mock_demo，可替换为任意后端）
├── examples/
│   ├── employee_roster/          # 企业员工 CSV + 自定义 schema.json 示例（含一人多照）
│   ├── campus_roster/            # 校园学生 JSON + schema.json 示例
│   └── visitor_pass/             # 极简访客 JSON（零 schema 自动推断）
├── facepack/                     # 可安装 Python 工具包 (`facepack` CLI)
│   ├── pyproject.toml
│   ├── facepack/
│   │   ├── preprocess.py         # EXIF 纠正、色彩/分辨率标准化、CLAHE 补光、清晰度与质量质检
│   │   ├── builder.py            # 通用建库（支持 CSV / JSON / 文件夹、一人多照、增量缓存）
│   │   ├── patcher.py            # 差分补丁生成、事务合入、静态 OTA manifest 维护
│   │   ├── diagnostics.py        # 同库防撞检验 (`verify`) 与单图离线识别调试 (`test-match`)
│   │   └── cli.py                # 统一命令行入口
│   └── tests/
└── android/                      # Kotlin + Jetpack Compose + CameraX + InspireFace Android 工程
    ├── gradlew
    └── app/src/main/java/com/auraid/app/
        ├── data/                 # FacePackStore (SQLite + 内存矩阵检索 + 补丁合入) & OtaSyncClient
        ├── engine/               # InspireFaceEngine (NV21 直通 + 旋转校准 + LIGHT_TRACK)
        ├── ui/                   # Apple 风格主题、对焦框、毛玻璃档案卡、特征库管理与名录页
        └── viewmodel/
```

---

## 快速开始（5 分钟跑通）

### 第一步：安装 `facepack` Python 工具链

建议使用 Python 3.10 ~ 3.12（支持 `uv` 或 `venv`）：

```bash
python3 -m venv .venv
source .venv/bin/activate
pip install -e ./facepack
```

验证安装：

```bash
facepack --help
```

### 第二步：预处理源照片（强烈推荐）

来自 HR 系统、校园教务、证件扫描仪或手机自拍的原图常存在 EXIF 旋转、透明 PNG、过小缩略图、逆光过暗或多人合影等问题。先用标准化预处理命令清洗并生成质检报告：

```bash
facepack preprocess \
  --input-dir ./raw_photos \
  --output-dir ./clean_photos \
  --normalize-lighting \
  --report ./dist/preprocess_report.json
```

> 详细的各行业图片预处理标准与质检阈值见 [docs/IMAGE_PREPROCESSING.md](docs/IMAGE_PREPROCESSING.md)。

### 第三步：打包通用特征库（`.facepack`）

`facepack build` 支持 **3 种输入模式**，适配几乎所有现有业务系统：

#### 模式 A：CSV + 自定义展示模板（适合 HR / ERP / Excel 导出）

```bash
facepack build \
  --manifest examples/employee_roster/employees.csv \
  --photos-dir ./clean_photos \
  --schema examples/employee_roster/schema.json \
  --pack-id acme_staff \
  --pack-name "ACME 员工名录" \
  --output dist/acme_staff.facepack \
  --ota-manifest dist/manifest.json \
  --report dist/build_report.json
```

> 在 CSV 的 `photo_files` 列用 `;` 分隔多张照片（如 `E1001_front.jpg;E1001_glasses.jpg`），即可自动为同一个人注册多条特征向量，显著提升戴眼镜/侧脸识别率。

#### 模式 B：JSON + 自定义模板（适合数据库脚本导出）

```bash
facepack build \
  --manifest examples/campus_roster/students.json \
  --photos-dir ./clean_photos \
  --schema examples/campus_roster/schema.json \
  --pack-id campus_2026 \
  --pack-name "2026 在读名录" \
  --output dist/campus_2026.facepack \
  --ota-manifest dist/manifest.json
```

#### 模式 C：零配置文件夹模式（快速验证，无需 JSON/CSV）

按 `photos/<人名或ID>/*.jpg`（或 `photos/<人名>.jpg`）放好照片，直接打包：

```bash
facepack build \
  --photos-dir ./photos \
  --pack-id quick_demo \
  --pack-name "快速演示库" \
  --output dist/quick_demo.facepack
```

### 第四步：差分增量更新（`.facepatch`）

当名单或照片发生日常变动时，传入 `--base` 指向上一版 `.facepack`：

1. 未换照人员直接复用缓存向量，构建耗时从数十秒降至 **1 秒内**；
2. 自动生成仅包含增/改/删记录的压缩补丁 `.facepatch`（变动几人时通常仅 **几 KB ~ 几十 KB**）；
3. 自动更新 `manifest.json`：

```bash
facepack build \
  --manifest ./data/latest_roster.json \
  --photos-dir ./clean_photos \
  --schema ./schema.json \
  --base dist/campus_2026_v1.facepack \
  --output dist/campus_2026.facepack \
  --patch-out dist/patch_1_to_2.facepatch \
  --ota-manifest dist/manifest.json
```

也可以随时对任意两版特征库手动生成或测试合入补丁：

```bash
facepack diff v1.facepack v2.facepack -o patch_1_to_2.facepatch
facepack apply v1.facepack patch_1_to_2.facepatch
```

---

## Android App 编译与使用

### 编译 APK

环境要求：JDK 17+（推荐 JDK 21）、Android SDK（含 `android-37.2` 或在 `android/app/build.gradle.kts` 中对齐你的已安装 SDK 版本）。

```bash
cd android
./gradlew assembleRelease
```

产物位于 `android/app/build/outputs/apk/release/app-release.apk`（R8 压缩后约 39 MB，无需手动下载模型文件，InspireFace Android AAR 会自动拉取与 Python 端比特一致的 `Pikachu-t4.0`）。

### 手机端导入与更新（3 种方式）

1. **App 内直接导入**：打开 AuraID → 右上角进入「特征库与同步」→「导入特征库或补丁」，选择 `.facepack` 或 `.facepatch`（App 自动按文件头区分全量 SQLite 与增量补丁）。
2. **微信 / 文件管理器一键打开或分享**：直接点击 `.facepack` / `.facepatch` 选择「用 AuraID 打开」，或通过系统分享菜单发送给 **AuraID**。
3. **局域网 / HTTPS 一键差分同步**：
   * 在电脑端执行 `facepack serve ./dist --port 8080`，终端会打印局域网地址如 `http://192.168.x.x:8080/manifest.json`；
   * 在 App「在线差分同步」中填入该地址并点击「检查并同步更新」，App 会按本地版本号顺序拉取 `.facepatch` 校验 SHA-256 并热刷新内存特征矩阵。

---

## 质量检查与调试命令

```bash
# 1. 查看特征库元信息与人脸质量分分布
facepack inspect dist/acme_staff.facepack

# 2. 检查库内不同人之间的相似度分布，排查撞脸/重复建档并校准阈值
facepack verify dist/acme_staff.facepack

# 3. 用手机拍一张现场照片，在电脑端直接验证 Top-5 匹配与余弦分数
facepack test-match dist/acme_staff.facepack ./test_selfie.jpg

# 4. 启动本地静态 OTA 测试服务器
facepack serve dist/ --port 8080
```

更多排查指南（ADB 日志、手机端实时遥测开关、相机旋转与画幅对齐、弱光补光、阈值标定）请阅读：
* [docs/FACEPACK_SPEC.md](docs/FACEPACK_SPEC.md) — 通用文件格式规范
* [docs/IMAGE_PREPROCESSING.md](docs/IMAGE_PREPROCESSING.md) — 跨系统图片预处理与质检规范
* [docs/DEBUGGING.md](docs/DEBUGGING.md) — 完整调试与排障手册

---

## 隐私与安全声明

* 本仓库仅包含通用框架代码、合成示例数据与文档，**不包含任何真实人员隐私、照片或凭证**。
* 请确保在生产部署中将真实 `*.facepack`、`*.facepatch`、`photos/`、数据库配置文件保留在私有环境内，切勿提交到公开仓库。
* AuraID Android 客户端的所有推理与特征比对均在本地设备完成，摄像头画面永不上传服务器。

## 致谢与协议

* 人脸检测、跟踪与识别引擎基于 [InsightFace](https://github.com/deepinsight/insightface) 与 [InspireFace](https://github.com/HyperInspire/InspireFace)。
* 本项目采用 [Apache-2.0 License](LICENSE) 开源。
