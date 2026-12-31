# AuraID 调试与排障手册

当你在新手机、新业务库或新环境下接入 AuraID 时，按本文档的 4 个维度即可在几分钟内定位任何问题。

---

## 1. 先在电脑端隔离“底库问题”还是“手机端问题”

不要一上来就靠肉眼猜手机端为什么没认出某人，先用电脑端 CLI 做两项确定性检查：

### 1.1 检查同库区分度（防撞脸、定阈值）

```bash
facepack verify dist/your_pack.facepack --top-k 10
```

健康底库的典型参考指标（Pikachu-t4.0，500 人规模）：
* 不同人余弦中位数（`median`）：约 `0.04 ~ 0.08`
* 99 分位（`p99`）：约 `0.30 ~ 0.36`
* 99.9 分位（`p99_9`）：约 `0.40 ~ 0.46`
* 如果 `closest_pairs` 里出现 `> 0.65` 的两个不同 ID，通常是**同一人重复建档**或**双胞胎**。

### 1.2 用现场照片离线比对

用手机拍一张待识别人的现场照片传到电脑，运行：

```bash
facepack test-match dist/your_pack.facepack ./live_test.jpg
```

* 如果电脑端直接命中且 `cosine >= 0.55` → 底库与模型完全健康，问题在手机端环境/阈值；
* 如果电脑端也只有 `0.30` 左右 → 检查底库原图是否过期、过度美颜、多人脸选错，或按 [IMAGE_PREPROCESSING.md](IMAGE_PREPROCESSING.md) 补录一张近期照。

---

## 2. 手机端内置「实时性能遥测」模式

在 AuraID App 中打开：右上角 **特征库与同步 → 识别引擎参数 → 显示实时性能遥测**。

返回相机后，画面会出现两项实时调试信息：
1. **左上角状态条**：`30 FPS · 480x640 r90° · Track 11.2ms · Feat 16.4ms · Best 0.72`
   * `r90°` / `r270°`：CameraX 传感器旋转角（正常后摄为 `r90°`，前摄为 `r270°`）。
   * `Track`：每帧轻量跟踪耗时（正常 6~18 ms）。
   * `Feat`：单次 512 维特征提取耗时（仅对新脸/未命中脸触发，正常 12~30 ms）。
   * `Best`：当前画面中检测到的人脸与特征库比对出的**最高原始余弦分**（即使未超过阈值也会显示！）。
2. **人脸框上方铭牌**：
   * 未命中时显示 `未匹配 · cos 0.39`，一眼判断差多少到阈值；
   * 命中时始终显示余弦相似度（如 `0.74`），无需开启遥测。它不是百分比，也不代表“正确的概率”，请对照阈值判断。

---

## 3. 阈值调节建议

| 场景 | 推荐阈值 | 说明 |
| --- | --- | --- |
| 门禁 / 高安全核验 | `0.52 ~ 0.58` | 极低误认率，要求光线良好、正对镜头 |
| 校园 / 企业日常点名（默认） | `0.48` | InspireFace 官方推荐平衡点 |
| 逆光 / 远距离 / 证件照年代较久 | `0.42 ~ 0.45` | 明显提升召回率（建议配合 500 人以内规模） |

---

## 4. 常见排障清单

### Q1：人脸框出现但位置旋转 90° 或完全不跟手
* **原因**：InspireFace 的 `CAMERA_ROTATION_90` / `CAMERA_ROTATION_270` 方向与 Android CameraX `rotationDegrees` 相反，且返回矩形位于**未旋转原图坐标系**。
* AuraID v1.0.1+ 已在 [InspireFaceEngine.kt](../android/app/src/main/java/com/auraid/app/engine/InspireFaceEngine.kt) 中完整修正 0°/90°/180°/270° 旋转映射，并在 [CameraPreview.kt](../android/app/src/main/java/com/auraid/app/ui/camera/CameraPreview.kt) 中将 `Preview` 与 `ImageAnalysis` 统一锁定 4:3 画幅。
* 如遇极少数特殊平板/外接 USB 摄像头角度异常，打开遥测查看 `rXX°` 与 `logcat` 即可确认。

### Q2：导入 `.facepack` 时提示“模型不兼容”
* 检查建库时是否误用了其他模型（如 `Megatron` 或原生 InsightFace `buffalo_l`）。
* 本 App 内置模型为 `inspireface:Pikachu:4.0`，建库请保持默认 `--model-name Pikachu`。

### Q3：局域网在线 OTA 同步连不上
1. 确认手机与电脑在同一 Wi-Fi，且电脑防火墙放行对应端口（默认 `8080`）；
2. 在手机浏览器直接打开 `http://<电脑IP>:8080/manifest.json`，确认能看到 JSON 内容；
3. AuraID 的 `network_security_config.xml` 已允许局域网明文 HTTP 调试，生产环境建议使用 HTTPS 托管。

### Q4：查看 Android 端原生日志（ADB）

```bash
adb logcat -s InspireFaceEngine AndroidRuntime
```
