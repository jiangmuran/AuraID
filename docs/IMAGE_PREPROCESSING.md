# 跨系统图片预处理标准指南

不同业务系统（教务系统、HR 门户、护照扫描件、门禁闸机抓拍、微信收集自拍）导出的人脸照片质量参差不齐。**人脸识别 80% 的准确率差距来自底库照片质量，而非模型本身。**

本文档给出适用于所有系统的标准化预处理流程与质量红线。

---

## 1. 常见底库“杀手”与对应处理

| 来源系统 | 常见问题 | AuraID `facepack preprocess` 自动处理 |
| --- | --- | --- |
| 手机自拍 / 微信上传 | EXIF 旋转标记导致图片横着或倒着 | 自动执行 `ImageOps.exif_transpose` 摆正像素 |
| 证件照抠图 / 网页头像 | RGBA 透明通道直接转 BGR 变纯黑背景、CMYK 印刷色偏色 | 自动合成浅灰底并统一转为标准 8-bit RGB |
| 老旧 ERP / 校园库 | 120×150 极小缩略图导致小脸漏检 | 短边 `< 320px` 自动 Lanczos 放大；长边 `> 1280px` 等比压缩 |
| 护照扫描 / 逆光室内 | 脸部过暗、对比度低 | 可选 `--normalize-lighting` 在 LAB 空间做温和 CLAHE 亮度均衡 |
| 合影 / 证件全页扫描 | 一张图里出现多张脸或人脸过小 | 自动检测人脸像素尺寸与人数，按面积×置信度选主脸并标记 `multi_face` |
| 虚焦 / 运动模糊 | 特征漂移、误认率上升 | 计算人脸框内拉普拉斯清晰度与 InspireFace 质量分，输出问题清单 |

---

## 2. 一键批量预处理与质检

```bash
facepack preprocess \
  --input-dir ./raw_photos \
  --output-dir ./clean_photos \
  --min-side 320 \
  --max-side 1024 \
  --min-face-px 64 \
  --min-quality 0.45 \
  --min-sharpness 25 \
  --normalize-lighting \
  --report ./dist/preprocess_report.json
```

如果原始照片是**全身照或大背景生活照**（人脸只占画面的 10%），可以加上 `--crop-portrait 512`，自动以人脸为中心留出 2 倍头肩边距裁剪成标准 `512×512` 肖像图：

```bash
facepack preprocess \
  --input-dir ./raw_fullbody \
  --output-dir ./clean_portraits \
  --crop-portrait 512 \
  --report ./dist/preprocess_report.json
```

---

## 3. 如何读懂质检报告（`preprocess_report.json`）

报告会把所有非 `ok` 的图片归类到 `issues` 数组中：

* **`corrupt`**：文件损坏、截断或非图片（如 HTML 404 错误页被保存成了 `.jpg`）→ 必须重新拉取源图。
* **`no_face`**：未检测到人脸（常见于背影、严重遮挡、漫画头像）→ 人工替换正面照。
* **`multi_face`**：图中检测到 2 张及以上人脸 → 默认选面积最大的人脸，但**强烈建议人工复核是否选对本人**。
* **`too_small`**：人脸宽/高 `< 64px` → 建议换更清晰原图。
* **`low_quality` / `too_blurry`**：人脸质量分 `< 0.45` 或严重失焦 → 可先入库但建议补充一张清晰照。

---

## 4. 进阶提分技巧：一人多照（Multi-Embedding）

`.facepack` 的 `embeddings` 表原生支持 **1 对多**（同一 `entity_id` 对应多条特征向量）。对于以下人群，录入 2~3 张照片可将现场识别率提升至接近 100%：

1. **平时戴眼镜、证件照没戴眼镜**（或反之）；
2. **证件照年代较久**（发型、妆容、胖瘦变化大）；
3. **长期在逆光/强室外环境下识别**。

### 录入方式

* **CSV**：在 `photo_files` 列用分号分隔：
  ```csv
  E1001,林知夏,...,E1001_id.jpg;E1001_glasses.jpg;E1001_casual.jpg
  ```
* **JSON**：传数组：
  ```json
  {"id": "E1001", "name": "林知夏", "photo_files": ["E1001_id.jpg", "E1001_glasses.jpg"]}
  ```
* **文件夹模式**：直接把多张照片放到同一个子目录 `photos/E1001/` 下即可。

---

## 5. 底库采集黄金标准（给采集人员）

如果可以控制源头拍照，遵循这 5 条即可让识别稳如泰山：
1. 正面平视镜头，双眼睁开、无墨镜与口罩遮挡；
2. 脸部受光均匀，避免强逆光（背对窗户）或阴阳脸；
3. 人脸区域像素不低于 `160×160`；
4. 不要使用强磨皮/大眼瘦脸美颜滤镜（会严重扭曲五官几何特征）；
5. 导出格式优先标准 sRGB JPEG（质量 ≥ 85）或 PNG。
