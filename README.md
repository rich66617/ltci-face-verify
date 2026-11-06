# 长护险 · 人脸认证验证（本地验证版）

护工上门服务身份核验的算法验证工程。**1:1 比对**：拿现场抓拍和档案底图比，不是 1:N 检索。

> 状态：本地验证通过（含静默活体），等待内部试用确认后再合入 `ltci-ruo-yi` 主仓库。
> 本目录独立于主仓库，不参与 `git` 跟踪，**未经全员确认不得提交到 GitHub**。

---

## 一、怎么跑

**方式一（推荐）**：双击 `启动.bat`，浏览器自动打开 http://127.0.0.1:8090

**方式二**：命令行

```bash
java -jar target/ltci-face-demo-1.0.0.jar --server.port=8090
```

首次构建：

```bash
mvn package -DskipTests
```

> 端口写死 8090 是故意的。部分环境会注入端口变量导致默认配置被覆盖，命令行显式指定最稳。

### 手机上打开（给领导演示用这个）

双击 `启动.bat`，黑窗口里会打印两行地址：

```
PC    : http://127.0.0.1:8090
Phone : http://192.168.124.5:8090
```

手机连**和电脑同一个 Wi-Fi**（或电脑开热点给手机连），浏览器输 Phone 那行地址即可。
手机访问根路径会自动跳到 `m.html`，不用记子路径。

手机版和桌面版是两套页面，共用同一套接口：

| | 桌面版 `index.html` | 手机版 `m.html` |
|---|---|---|
| 布局 | 左右双栏 | 单列，拇指可及 |
| 选图 | 拖拽 / 点选本地文件 | **直接调后置摄像头**，也可从相册选（HEIC 自动转 JPEG） |
| 上传前处理 | 原图直传 | **原图直传**，不在手机上解码压缩 |
| 结果 | 双图并排 + 指标行 | 大号分数 + 通过/不通过双格 |

> **为什么手机端不做压缩**：安卓 QQ / UC / 微信内置浏览器的 X5 内核，在大图上做 canvas
> 导出（`toBlob` / `toDataURL`）会静默失败或超时，页面只能报"图片读取失败"。
> 改由服务端 `Imgcodecs.imdecode` 解码后按 `face.max-side` 缩放，链路只有一条，浏览器差异全部绕开。
> 服务端已实测：5460×6822（37 MP）单张 1.6 MB，完整比对 533 ms。
> EXIF 方向也已实测会被自动转正（Orientation=6/8 都能正确检出人脸），安卓侧躺存储的照片无需处理。

**打不开的三种排查**，按顺序看：

1. **`.bat` 里没打印 Phone 那行** → 电脑没连网，或只有虚拟网卡（VMware 的 `172.x`）。连上 Wi-Fi 重开。
2. **手机和电脑不在同一网段** → 手机上看 Wi-Fi 详情里的 IP，前三段要和 Phone 地址一致（`192.168.124.x`）。不一致就是连了不同 Wi-Fi，或者路由器开了 AP 隔离。
3. **同网段仍打不开** → Windows 防火墙拦了 Java。首次启动会弹「是否允许访问网络」，要勾**专用网络**再点允许；已经点过拒绝的，到「Windows 防火墙 → 允许应用通过防火墙」里把 `java.exe` 勾上。

> 演示现场如果没 Wi-Fi，用手机开热点给笔记本连，`.bat` 里会显示手机热点分配的地址，手机自己也能访问。

## 二、实测结果

用公开人物照片与公开攻击样本验证（`samples/`），比对阈值 0.363、活体阈值 0.5：

| 场景 | 余弦相似度 | 人脸比对 | 活体 | 总体判定 | 耗时 |
|---|---|---|---|---|---|
| 奥巴马的**两张不同照片** | 0.7437 | 一致 | 真人 0.9999 / 0.9591 | **通过** | 320 ms |
| 奥巴马 vs 拜登 | 0.1167 | 不一致 | 真人 / 真人 | 不通过 | 308 ms |
| 真人 vs 打印照片 | 0.1941 | 不一致 | **照片攻击 0.0768** | 不通过 | 137 ms |
| 真人 vs **同一人的屏幕翻拍** | 0.5888 | 一致 | **屏幕翻拍 0.0135** | **不通过** | 121 ms |

最后一行是这套系统存在的意义：**只做人脸比对时它会放行（0.5888 > 0.363），加上活体才拦住。**

活体模型单帧判定结果：

| 样本 | 类型 | 活体概率 | 打印攻击 | 翻拍攻击 | 判定 |
|---|---|---|---|---|---|
| image_T1 | 真人 | **0.9999** | 0.0000 | 0.0001 | 真人 ✓ |
| obama | 真人 | **0.9999** | 0.0001 | 0.0000 | 真人 ✓ |
| image_F1 | 打印照片 | 0.0768 | **0.4653** | 0.4579 | 打印攻击 ✓ |
| image_F2 | 屏幕翻拍 | 0.0135 | 0.0028 | **0.9837** | 翻拍攻击 ✓ |

## 三、接口

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/face/info` | 引擎状态、阈值、许可证 |
| POST | `/api/face/analyze` | 单张分析：人脸框、质量、活体、特征维度（form: `file`） |
| POST | `/api/face/liveness` | 单独做一次活体判定（form: `file`），便于现场调试 |
| POST | `/api/face/compare` | 1:1 比对 + 活体双闸门（form: `file1`, `file2`） |

响应统一 `{code, msg, data}`，`code=0` 成功，`code=1` 为业务失败（如未检测到人脸），
此时 `data` 仍会带上质量信息，便于前端提示。

`compare` 关键字段：

```json
{
  "cosine": 0.5888,          // 余弦相似度
  "distance": 0.4112,        // 1 - cosine
  "matchPass": true,         // 人脸比对的结论
  "livenessPass": false,     // 活体的结论
  "pass": false,             // 两者都过才算通过
  "conclusion": "人脸一致，但检出非活体（疑似照片或屏幕翻拍）",
  "threshold": 0.363,
  "livenessThreshold": 0.5,
  "engine": "opencv-sface",
  "costMs": 121,
  "left":  { "faceCount": 1, "box": [x,y,w,h], "quality": {...},
             "liveness": { "label": "REPLAY_ATTACK", "liveScore": 0.0135,
                           "printScore": 0.0028, "replayScore": 0.9837 } },
  "right": { ... }
}
```

`liveness.label` 取值：`LIVE` / `PRINT_ATTACK` / `REPLAY_ATTACK` / `UNSUPPORTED`。

### 小程序端接口（`/api/face/mp/**`）

上面这组是调试接口，`code=0` 表示成功。业务用的是下面这组，遵守小程序端约定 `code=200` 为成功，
可直接复用 `utils/request.js` 的 `upload()`：

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/face/mp/status` | 引擎状态 + 该用户是否已建档 + 库内人数 |
| POST | `/api/face/mp/enroll` | **建档 / 换底照**，三道闸：单张脸 → 活体 → 画质 |
| POST | `/api/face/mp/verify` | **现场核验**，支持 1~3 帧投票，必须带 `bizId` |
| POST | `/api/face/mp/verify-video` | **视频认证**，服务端抽 8 帧取最优 3 帧判定，带重复视频拦截 |
| GET | `/api/face/mp/records` | 核验历史（倒序），服务重启后仍能读到 |
| GET | `/api/face/mp/progress` | 采集进度：每人拍了哪些姿态、还缺什么 |
| DELETE | `/api/face/mp/enroll` | 删档（注销 / 撤回同意） |
| DELETE | `/api/face/mp/samples` | 清空校准样本原图，**上线前必须执行** |

业务页面（手机端，直接打开）：

| 页面 | 用途 |
|---|---|
| `/enroll.html` | 建档采集，拍一张即可（底照只存一张，多拍会互相覆盖） |
| `/verify.html` | 现场核验，连拍 3 帧 + 业务单号留痕 |
| `/worker.html` | 护工到岗核验，场景固定 WORKER，只给结论不给调试分数 |
| `/assessor.html` | 评估员 / 巡查员签到，两人各拍一张，绑同一个评估单号，两次调用都记 ASSESSOR |
| `/video.html` | 参保人视频认证，录 3~5 秒，服务端抽帧判定 |
| `/index.html` | 算法调试台，双图对比与活体调试 |

完整的流程、接口参数、表结构见 **`人脸流程与表结构.md`**。

视频抽帧有两套后端：装了 ffmpeg 优先用 ffmpeg（兼容 H.265 与各厂商封装），
没装则用内置的 jcodec（纯 Java，只认 H.264，但零依赖、开箱能跑）。
OpenCV 那条路走不通——openpnp 的包把 videoio 一起裁掉了，和 dnn 模块同一个坑。
实测耗时、去重效果与取舍理由见 **`参数实验结果.md`** 第五节。

## 四、阈值校准（必做，上线前）

官方默认阈值 0.363 是通用场景的，**不能直接用于验收**。用护工真实照片重算：

1. 建目录，每人一个子目录，每人 5~10 张（覆盖不同光线、角度、是否戴帽）：

```
校准样本/
  张三/  1.jpg 2.jpg 3.jpg
  李四/  1.jpg 2.jpg 3.jpg
  王五/  1.jpg 2.jpg 3.jpg
```

2. 双击 `校准阈值.bat`，或命令行：

```bash
java -jar target/ltci-face-demo-1.0.0.jar \
     --calibrate.enabled=true \
     --calibrate.genuine-dir=校准样本 \
     --spring.main.web-application-type=none
```

3. 输出推荐阈值 + FAR/FRR + EER，并在 `校准报告/<时间戳>/` 下生成 `report.md`、`pairs.csv`、`roc.csv`。

原理：同一人内部的组合算「同人分数」，不同人之间的组合算「异人分数」，
按目标 FAR（默认 1e-3）取阈值；推荐值不直接落在某个真实分数上，而是取
「最高异人分」与「最低同人分」的中点，留出裕量。

**样本量要求**：FAR=1e-3 的分辨率需要至少 1000 对异人（约 30 人 × 7 张）。
样本不足时工具会明确告警，此时结论**只能内部参考，不能写进验收材料**。
当前 `校准样本/` 里只有 4 人 5 张（自检用），跑出来「推荐阈值 0.502」不具参考价值。

## 五、工程结构

```
src/main/java/com/ltci/face/
├── FaceDemoApplication.java
├── engine/
│   ├── FaceEngine.java              # 引擎抽象，业务只依赖它
│   ├── OpenCvSFaceEngine.java       # 当前实现：YuNet + SFace + MiniFASNet
│   ├── ModelFiles.java              # 模型路径处理（含中文路径暂存）
│   ├── liveness/
│   │   └── MiniFasNetLivenessDetector.java  # 静默活体，双模型融合
│   └── model/                       # FaceAnalysis / FaceQuality / LivenessResult
├── calibrate/CalibrationRunner.java # 阈值校准，--calibrate.enabled=true 时启用
└── web/
    ├── FaceController.java          # 接口，含上传诊断日志
    └── FaceExceptionHandler.java    # 统一异常 → JSON（含上传超限）

src/main/resources/static/
├── index.html     # 桌面版：双栏拖拽上传，手机 UA 访问时自动跳转
├── m.html         # 手机版：单列 + 摄像头拍照 + 原图直传 + HEIC 转换
└── vendor/
    └── heic2any.min.js  # MIT，安卓「高效照片」HEIC → JPEG，按需懒加载

models/          # ONNX 模型，不进 git（用 下载模型.bat 拉）
samples/         # 测试照片（公开人物），为免肖像权争议仍不进 git
校准样本/        # 真实护工照片，含个人信息，不进 git
校准报告/        # 校准产物
预览图/          # 手机端效果截图，不进 git
```

`FaceEngine` 是这套设计的关键——业务层不碰任何算法库。将来换 SeetaFace6 只新增一个
`SeetaFace6Engine implements FaceEngine`，再用 `@ConditionalOnProperty` 切开关，业务代码零改动。

## 六、技术选型说明

当前：**YuNet（检测）+ SFace（识别）+ MiniFASNetV2/V1SE（静默活体）**，全部 **Apache 2.0**，
权重明确可商用。

| 方案 | 许可证 | 活体 | 精度 | 备注 |
|---|---|---|---|---|
| **YuNet + SFace + MiniFASNet（当前）** | Apache 2.0 | 有 | LFW 99.60 | 可立刻跑，许可证最干净 |
| SeetaFace6 | BSD-3 | 有（含口罩/质量） | 官方称 99.99 | 生产候选，需网盘取模型 + 编译 C++ |
| InsightFace buffalo_l | 代码 MIT / 权重**仅非商用** | 无 | LFW 99.83 | 正规项目勿用，需付费授权 |

模型 SHA-256（与上游公布值一致，可复核）：

```
MiniFASNetV2.onnx    b32929adc2d9c34b9486f8c4c7bc97c1b69bc0ea9befefc380e4faae4e463907
MiniFASNetV1SE.onnx  ebab7f90c7833fbccd46d3a555410e78d969db5438e169b6524be444862b3676
```

## 七、踩过的坑（部署时一定会遇到）

1. **OpenCV 的 C++ 层在 Windows 打不开中文路径**。报 `Can't read ONNX file`。
   `ModelFiles.stage()` 会自动把模型复制到 `%TEMP%/ltci-face-models/` 再加载。
2. **openpnp 的 opencv 包编译时关掉了 dnn 模块**。`Dnn.readNetFromONNX` 直接抛
   `UnsatisfiedLinkError: readNetFromONNX_0`。所以活体推理改用 **ONNX Runtime**，
   YuNet/SFace 仍走 OpenCV 的专用类（不受影响）。
3. **活体模型不能把像素归一化到 [0,1]**。上游两份参考实现写法不一致，实测该权重吃
   **0~255 原始值**；归一化后所有输入（包括真人）都被判成「屏幕翻拍 95%」。
   配置项 `face.liveness.normalize` 默认 false，**不要改**。
4. **YuNet 输出是 CV_32F**，用 `double[]` 接收会抛 `Mat data type is not compatible: 5`。
5. **`mvn spring-boot:run` 在此环境会端口冲突**，且运行中的 jar 被占用会导致 `package` 失败。
   先停服务再打包。
6. **detector 非线程安全**：`inputSize` 是实例状态，已加锁串行。高并发应改线程本地实例。
7. **不要在手机端做 canvas 压缩**（v1.2 已移除）。安卓 QQ / UC / 微信的 X5 内核在大图上
   导出会失败或超时，表现为"图片读取失败"，且无法从页面判断原因。现在统一原图直传，
   服务端 `imdecode` → `max-side` 缩放。前端只负责预览，预览失败也不影响上传。
8. **上传失败必须返回 JSON**。容器层拦截（请求体超限）时默认返回 HTML 500，前端
   `resp.json()` 直接抛错只能显示"网络异常"。`FaceExceptionHandler` 统一兜成 `{code,msg,data}`；
   前端也加了 `content-type` 判断，非 JSON 时显示 HTTP 状态码。
9. **安卓相册的照片可能是 HEIC（「高效照片」）**。现状：拍照拿到的是 JPEG，相册里那张是
   `ftypheic`，浏览器和 OpenCV 都解不了，报"图片无法解码"。三层处理：
   - 前端读前 12 字节判断真实格式（`file.type` 在手机上经常是空的，不可信）；
   - 命中 HEIC 就懒加载 `heic2any`（MIT，1.3 MB，内含 libheif 的 JS 版）转成 JPEG 再上传，
     实测 1280×854 约 700 ms；12 MP 手机会慢几倍，页面有"正在转换"提示；
   - 真机若转换失败，明确提示改用「拍照」按钮，不再只丢一句"核验失败"。
   **AVIF 仍不支持**，会直接提示。
10. **OpenCV 这个包没有编译 WebP**（`getBuildInformation` 里只有 JPEG/PNG/TIFF/JPEG2000）。
   所以加了 TwelveMonkeys `imageio-webp` 作为 `ImageIO` 兜底解码器，OpenCV 失败后再试一次。

## 八、已知边界

1. **活体只覆盖 2D 呈现类攻击**：打印照片、手机/平板屏幕翻拍、视频回放。
   **不覆盖 3D 面具、深度伪造、品质极高的屏幕**。高安全场景需叠加动作配合（眨眼/转头）
   或红外/3D 结构光硬件。这一条在验收说明里必须写清楚。
2. **活体误拒**：fas 系列偏保守，逆光、过曝、画面糊时可能把真人判成翻拍。
   业务上必须设计「重试 + 人工复核」兜底，不能一次失败就判不合格。
3. **阈值未用真实数据校准**。见第四节。
4. **jar 213MB**。其中 ONNX Runtime 聚合包约 90MB（含三平台 native）、OpenCV 约 120MB。
   生产部署按平台换成 `win-x64` / `linux-x64` classifier 可降到 40MB 以内。
5. **单人比对约 120~320ms**（纯 CPU）。生产机需按并发压测，必要时用对象池横向扩实例。

## 九、下一步

- [x] 接 MiniFASNet 静默活体，补上防代打卡分支
- [x] 阈值校准工具（FAR/FRR/EER + 报告）
- [ ] 用真实护工照片跑校准（需 ≥20 人 / 100 对样本）
- [ ] 评估 SeetaFace6 接入（质量评估 + 口罩识别对上门场景价值大）
- [ ] 设计 `ltci_face_record` 表：只存特征向量（AES 加密）+ 比对结果，**不存原图**
- [ ] 全员确认后合入 `ltci-ruo-yi`，新增 `ruoyi-ltci-face` 模块

## 十、合规

- 人脸属于《个人信息保护法》第 28 条敏感个人信息，需**单独同意**，不能塞进统一隐私协议。
- **不落原图，只存特征向量**并加密。这条在监管检查里必查。
- 全程内网推理，图像不出服务器。
- `校准样本/` 里是真人照片，已在 `.gitignore` 中排除，**不要提交**。
