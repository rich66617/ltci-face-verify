package com.ltci.face.engine;

import com.ltci.face.engine.liveness.MiniFasNetLivenessDetector;
import com.ltci.face.engine.model.FaceAnalysis;
import com.ltci.face.engine.model.FaceQuality;
import com.ltci.face.engine.model.LivenessResult;
import jakarta.annotation.PostConstruct;
import nu.pattern.OpenCV;
import org.opencv.core.Core;
import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.core.MatOfByte;
import org.opencv.core.MatOfDouble;
import org.opencv.core.Size;
import org.opencv.imgcodecs.Imgcodecs;
import org.opencv.imgproc.Imgproc;
import org.opencv.objdetect.FaceDetectorYN;
import org.opencv.objdetect.FaceRecognizerSF;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;
import javax.imageio.ImageIO;

/**
 * YuNet（检测）+ SFace（识别）+ MiniFASNet（静默活体）实现。
 * <p>
 * 三个模型均为 Apache 2.0，可商用：YuNet / SFace 来自 OpenCV Zoo，
 * MiniFASNet 来自 minivision-ai/Silent-Face-Anti-Spoofing。
 * <p>
 * 不依赖本地安装 OpenCV，native 由 org.openpnp:opencv 提供。
 * <p>
 * 能力边界：活体只覆盖 2D 呈现类攻击（打印照片、屏幕翻拍、视频回放），
 * 不覆盖 3D 面具与深度伪造，高安全场景仍需叠加动作配合或专用硬件。
 */
@Component
public class OpenCvSFaceEngine implements FaceEngine {

    private static final Logger log = LoggerFactory.getLogger(OpenCvSFaceEngine.class);

    /** YuNet 输出列数：bbox(4) + 5 个关键点(10) + score(1) */
    private static final int YUNET_COLS = 15;

    static {
        // 解压并加载 jar 内置的 native 库，只需执行一次
        OpenCV.loadLocally();
    }

    private final String yunetPath;
    private final String sfacePath;
    private final float detectThreshold;
    private final int maxSide;
    private final int minFaceWidth;
    private final double minBrightness;
    private final double maxBrightness;
    private final double minSharpness;
    private final MiniFasNetLivenessDetector livenessDetector;

    private FaceDetectorYN detector;
    private FaceRecognizerSF recognizer;
    private volatile boolean ready;
    /** detector 的 inputSize 是实例状态，必须串行调用 */
    private final Object detectLock = new Object();

    public OpenCvSFaceEngine(
            @Value("${face.yunet-model}") String yunetPath,
            @Value("${face.sface-model}") String sfacePath,
            @Value("${face.detect-threshold:0.7}") float detectThreshold,
            @Value("${face.max-side:1280}") int maxSide,
            @Value("${face.min-face-width:80}") int minFaceWidth,
            @Value("${face.quality.min-brightness:40}") double minBrightness,
            @Value("${face.quality.max-brightness:220}") double maxBrightness,
            @Value("${face.quality.min-sharpness:60}") double minSharpness,
            MiniFasNetLivenessDetector livenessDetector) {
        this.yunetPath = yunetPath;
        this.sfacePath = sfacePath;
        this.detectThreshold = detectThreshold;
        this.maxSide = maxSide;
        this.minFaceWidth = minFaceWidth;
        this.minBrightness = minBrightness;
        this.maxBrightness = maxBrightness;
        this.minSharpness = minSharpness;
        this.livenessDetector = livenessDetector;
    }

    @PostConstruct
    public void init() {
        try {
            String yunet = ModelFiles.stage(yunetPath);
            String sface = ModelFiles.stage(sfacePath);
            long t0 = System.currentTimeMillis();
            detector = FaceDetectorYN.create(yunet, "", new Size(320, 320), detectThreshold, 0.3f, 5000);
            recognizer = FaceRecognizerSF.create(sface, "");
            ready = true;
            log.info("人脸引擎就绪: YuNet={}, SFace={}, 活体={}, 耗时={}ms",
                    yunet, sface, livenessDetector.isReady() ? "MiniFASNet(V2+V1SE)" : "未加载",
                    System.currentTimeMillis() - t0);
        } catch (Exception e) {
            ready = false;
            log.error("人脸引擎初始化失败，模型路径: {} / {}", yunetPath, sfacePath, e);
        }
    }

    @Override
    public String name() {
        return "opencv-sface";
    }

    @Override
    public boolean isReady() {
        return ready;
    }

    @Override
    public boolean supportsLiveness() {
        return livenessDetector.isReady();
    }

    @Override
    public FaceAnalysis analyze(byte[] imageBytes) {
        long t0 = System.currentTimeMillis();
        if (!ready) {
            throw new IllegalStateException("人脸引擎未就绪，请检查模型文件是否存在于 models/ 目录");
        }
        if (imageBytes == null || imageBytes.length == 0) {
            return FaceAnalysis.empty(System.currentTimeMillis() - t0);
        }

        Mat src = decode(imageBytes);
        long tDecode = System.currentTimeMillis();
        if (src == null || src.empty()) {
            // 与"图里没有人脸"区分开：手机端上传 HEIC/AVIF 或损坏文件时，这条提示能直接定位问题
            String fmt = ImageFormat.describe(imageBytes);
            String msg;
            if (fmt.startsWith("HEIC") || fmt.startsWith("AVIF")) {
                msg = "这张是 " + fmt + " 格式（手机「高效照片」），服务端暂时不支持；"
                        + "请点「拍照」重拍，或把手机相机格式改成 JPEG（兼容性最佳）";
            } else {
                msg = "图片无法解码（服务端识别为 " + fmt + "，" + imageBytes.length
                        + " 字节；头部 " + ImageFormat.hexHead(imageBytes, 8) + "）";
            }
            throw new IllegalArgumentException(msg);
        }

        /*
         * 两级检测：先按长边 640 过一遍，正常近照一次就检出，检测耗时从 ~150ms 掉到 ~40ms；
         * 640 检不到（离得远、脸小、逆光）再上 maxSide 重试，保住检出率。
         *
         * 之前是直接拿 maxSide(1280) 当检测分辨率，等于用最贵的分辨率做最简单的判断 ——
         * 实测检测占到总耗时六成以上（147ms / 274ms），而 YuNet 只有 232KB，跑这么大纯属浪费。
         */
        int firstSide = Math.min(640, maxSide);
        int[] sides = firstSide < maxSide ? new int[]{firstSide, maxSide} : new int[]{maxSide};

        Mat work = null;
        double scale = 1.0;
        Mat faces = new Mat();
        int faceCount = 0;
        int usedSide = firstSide;
        long tDetect;
        try {
            for (int level = 0; level < sides.length; level++) {
                int side = sides[level];
                int maxDim = Math.max(src.cols(), src.rows());
                boolean nativeRes = maxDim <= side;
                if (nativeRes) {
                    // 原图本身就比目标小，直接用它，不放大（放大只会变慢且不增信息）
                    work = src;
                    scale = 1.0;
                } else {
                    scale = (double) side / maxDim;
                    work = new Mat();
                    Imgproc.resize(src, work, new Size(Math.round(src.cols() * scale), Math.round(src.rows() * scale)));
                }

                synchronized (detectLock) {
                    detector.setInputSize(new Size(work.cols(), work.rows()));
                    detector.detect(work, faces);
                }
                faceCount = faces.rows();
                usedSide = side;

                if (faceCount > 0) break;
                if (nativeRes) break;   // 已经是原图分辨率还检不到，再试更大没有意义

                if (work != src) work.release();
                work = null;
            }
            tDetect = System.currentTimeMillis();

            if (faceCount == 0) {
                faces.release();
                log.info("两级检测均未检出人脸 {}x{} 检测={}ms（{} → {}）",
                        src.cols(), src.rows(), tDetect - tDecode, sides[0], sides[sides.length - 1]);
                return FaceAnalysis.empty(System.currentTimeMillis() - t0);
            }

            int bestIdx = pickLargest(faces);

            double[] row = new double[YUNET_COLS];
            float[] frow = new float[YUNET_COLS];
            faces.get(bestIdx, 0, frow);
            for (int i = 0; i < YUNET_COLS; i++) {
                row[i] = frow[i];
            }

            int boxX = (int) Math.round(row[0] / scale);
            int boxY = (int) Math.round(row[1] / scale);
            int boxW = (int) Math.round(row[2] / scale);
            int boxH = (int) Math.round(row[3] / scale);
            float score = (float) row[14];

            // 活体判定用 work 坐标系下的原始框，避免缩放换算误差
            int[] workBox = {(int) row[0], (int) row[1], (int) row[2], (int) row[3]};

            // 朝向判定：YuNet 的 5 个关键点是右眼、左眼、鼻尖、左右嘴角。
            // 正脸两眼间距约占脸宽 0.46、鼻尖几乎在两眼中点；侧脸/半张脸时一只眼几乎看不见，
            // 眼距掉到 0.3 以下，鼻尖明显偏向一侧（实测侧脸 0.07 / 0.225）。用它拦侧脸建档。
            double eyeDist = Math.hypot(row[4] - row[6], row[5] - row[7]);
            double eyeRatio = row[2] > 0 ? eyeDist / row[2] : 1;
            double noseRatio = row[2] > 0 ? Math.abs(row[8] - (row[4] + row[6]) / 2.0) / row[2] : 0;
            FaceQuality quality = evaluate(work, workBox, boxW, faceCount, eyeRatio, noseRatio);

            LivenessResult liveness = livenessDetector.predict(work, workBox);
            long tLive = System.currentTimeMillis();

            Mat faceRow = faces.row(bestIdx);
            Mat aligned = new Mat();
            recognizer.alignCrop(work, faceRow, aligned);

            Mat feat = new Mat();
            recognizer.feature(aligned, feat);
            float[] embedding = new float[feat.cols()];
            feat.get(0, 0, embedding);

            aligned.release();
            feat.release();
            faceRow.release();
            faces.release();

            // 耗时拆解：换 GPU 之前得先知道时间花在哪一段。
            // 大图 JPEG 解码是 libjpeg 在 CPU 上干的活，换显卡一点帮不上。
            long tEnd = System.currentTimeMillis();
            log.info("耗时拆解 {}x{} 检测分辨率={} 解码={}ms 检测={}ms 活体={}ms 特征={}ms 合计={}ms",
                    src.cols(), src.rows(), usedSide, tDecode - t0, tDetect - tDecode,
                    tLive - tDetect, tEnd - tLive, tEnd - t0);

            return new FaceAnalysis(faceCount, new int[]{boxX, boxY, boxW, boxH}, score, quality,
                    embedding, liveness, System.currentTimeMillis() - t0);
        } finally {
            if (work != null && work != src) {
                work.release();
            }
            src.release();
        }
    }

    @Override
    public float cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length) {
            throw new IllegalArgumentException("特征向量为空或维度不一致");
        }
        double dot = 0, na = 0, nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        if (na == 0 || nb == 0) {
            return 0f;
        }
        return (float) (dot / (Math.sqrt(na) * Math.sqrt(nb)));
    }

    @Override
    public LivenessResult liveness(byte[] imageBytes) {
        if (!livenessDetector.isReady()) {
            return LivenessResult.unsupported("活体模型未加载，请检查 models/ 下的 MiniFASNet*.onnx");
        }
        FaceAnalysis a = analyze(imageBytes);
        if (!a.hasFace()) {
            return LivenessResult.unsupported("未检测到人脸，无法做活体判定");
        }
        return a.liveness() != null ? a.liveness() : LivenessResult.unsupported("活体判定未返回结果");
    }

    private Mat decode(byte[] imageBytes) {
        Mat buf = new Mat(1, imageBytes.length, CvType.CV_8UC1);
        try {
            buf.put(0, 0, imageBytes);
            Mat mat = Imgcodecs.imdecode(buf, Imgcodecs.IMREAD_COLOR);
            if (mat != null && !mat.empty()) {
                return mat;
            }
        } finally {
            buf.release();
        }
        // OpenCV 未编译 WebP：安卓相册/QQ 保存的图经常是 WebP，这里用 ImageIO + 插件兜底
        return decodeWithImageIO(imageBytes);
    }

    /** ImageIO 兜底（含 TwelveMonkeys 的 WebP 解码器），结果统一转成 CV_8UC3 BGR。 */
    private Mat decodeWithImageIO(byte[] imageBytes) {
        long t0 = System.currentTimeMillis();
        try (ByteArrayInputStream in = new ByteArrayInputStream(imageBytes)) {
            BufferedImage bi = ImageIO.read(in);
            if (bi == null) {
                return null;
            }
            int w = bi.getWidth();
            int h = bi.getHeight();
            Mat mat = new Mat(h, w, CvType.CV_8UC3);
            byte[] row = new byte[w * 3];
            int[] px = new int[w];
            for (int y = 0; y < h; y++) {
                bi.getRGB(0, y, w, 1, px, 0, w);
                for (int x = 0; x < w; x++) {
                    int c = px[x];
                    row[x * 3] = (byte) (c & 0xFF);
                    row[x * 3 + 1] = (byte) ((c >> 8) & 0xFF);
                    row[x * 3 + 2] = (byte) ((c >> 16) & 0xFF);
                }
                mat.put(y, 0, row);
            }
            log.info("OpenCV 解码失败，已用 ImageIO 兜底解析成功: {}x{}, {}ms, 格式={}",
                    w, h, System.currentTimeMillis() - t0, ImageFormat.describe(imageBytes));
            return mat;
        } catch (Exception e) {
            log.warn("ImageIO 兜底解码失败: {}（格式={}）", e.getMessage(), ImageFormat.describe(imageBytes));
            return null;
        }
    }

    private int pickLargest(Mat faces) {
        int best = 0;
        double bestArea = -1;
        float[] row = new float[YUNET_COLS];
        for (int i = 0; i < faces.rows(); i++) {
            faces.get(i, 0, row);
            double area = (double) row[2] * row[3];
            if (area > bestArea) {
                bestArea = area;
                best = i;
            }
        }
        return best;
    }

    private FaceQuality evaluate(Mat bgr, int[] box, int faceWidth, int faceCount,
                                 double eyeRatio, double noseRatio) {
        List<String> warnings = new ArrayList<>();

        // 亮度和清晰度都在人脸 ROI 上算，不看整图。
        // 实测（参数实验结果.md）：整图均值会被背景拖累——脸缩到 30% 贴黑底时整图亮度只有 6，
        // 11/11 被判"画面偏暗"，而 ROI 亮度是 124，完全正常。老人家里背景暗就会被这么误拒。
        double brightness = roiBrightness(bgr, box);
        double sharpness = roiSharpness(bgr, box);

        if (brightness < minBrightness) {
            warnings.add("画面偏暗，请移到光线充足处");
        } else if (brightness > maxBrightness) {
            warnings.add("逆光或过曝，请正对光源");
        }
        if (sharpness < minSharpness) {
            warnings.add("画面模糊，请保持手机稳定");
        }
        if (faceWidth < minFaceWidth) {
            warnings.add("人脸偏小，请靠近一些");
        }
        if (faceCount > 1) {
            warnings.add("检测到多张人脸，已取最大的一张");
        }

        // 侧脸/半张脸朝向判定：眼距占脸宽太低（一只眼看不见）或鼻尖明显偏离两眼中点。
        // 正脸实测 0.46 / 0.03，侧脸实测 0.07 / 0.225，阈值取中间留余量。
        if (eyeRatio < 0.30 || noseRatio > 0.13) {
            warnings.add("请正对镜头，拍完整正脸（不能侧脸或半张脸）");
        }

        // 脸被画面边缘裁切（半张脸）： YuNet 会把残缺的脸也检出来，光靠亮度/锐度/脸宽挡不住，
        // 必须在框贴边时拒掉。判定用 work 坐标系：框离任一边的距离小于脸框宽的 6% 即视为被裁。
        // 侧脸只要整张脸还在画面里，框四边都有余量，不会被这条误伤。
        int bw = box[2], bh = box[3];
        int margin = (int) (Math.min(bw, bh) * 0.06);
        if (box[0] <= margin || box[1] <= margin
                || bgr.cols() - (box[0] + bw) <= margin
                || bgr.rows() - (box[1] + bh) <= margin) {
            warnings.add("只拍到半张脸，请把整张脸都拍进画面");
        }

        return new FaceQuality(brightness, sharpness, faceWidth, warnings);
    }

    /** 人脸框（带 20% 余量），裁不出来就返回整图 */
    private Mat faceRoi(Mat bgr, int[] box) {
        int pad = (int) (box[2] * 0.2);
        int x = Math.max(0, box[0] - pad);
        int y = Math.max(0, box[1] - pad);
        int w = Math.min(bgr.cols() - x, box[2] + pad * 2);
        int h = Math.min(bgr.rows() - y, box[3] + pad * 2);
        if (w <= 4 || h <= 4) {
            return null;
        }
        return bgr.submat(y, y + h, x, x + w);
    }

    private double roiBrightness(Mat bgr, int[] box) {
        Mat roi = faceRoi(bgr, box);
        if (roi == null) {
            return 0;
        }
        Mat gray = new Mat();
        Imgproc.cvtColor(roi, gray, Imgproc.COLOR_BGR2GRAY);
        double v = Core.mean(gray).val[0];
        gray.release();
        return v;
    }

    /** 裁出人脸框（带 20% 余量）缩到 128×128 后算拉普拉斯方差 */
    private double roiSharpness(Mat bgr, int[] box) {
        Mat roi = faceRoi(bgr, box);
        if (roi == null) {
            return 0;
        }
        Mat fixed = new Mat();
        Imgproc.resize(roi, fixed, new Size(128, 128), 0, 0, Imgproc.INTER_LINEAR);
        Mat gray = new Mat();
        Imgproc.cvtColor(fixed, gray, Imgproc.COLOR_BGR2GRAY);
        Mat lap = new Mat();
        Imgproc.Laplacian(gray, lap, CvType.CV_64F);
        MatOfDouble mu = new MatOfDouble();
        MatOfDouble sigma = new MatOfDouble();
        Core.meanStdDev(lap, mu, sigma);
        double v = sigma.get(0, 0)[0] * sigma.get(0, 0)[0];
        fixed.release();
        gray.release();
        lap.release();
        mu.release();
        sigma.release();
        return v;
    }
}
