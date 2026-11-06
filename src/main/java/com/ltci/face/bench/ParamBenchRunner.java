package com.ltci.face.bench;

import com.ltci.face.engine.ModelFiles;
import nu.pattern.OpenCV;
import org.opencv.core.*;
import org.opencv.imgcodecs.Imgcodecs;
import org.opencv.imgproc.Imgproc;
import org.opencv.objdetect.FaceDetectorYN;
import org.opencv.objdetect.FaceRecognizerSF;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;

/**
 * 参数实验工具，两组实验：
 *
 * 1. detect —— 同一批图做成暗光 / 逆光 / 模糊 / 小脸 / 侧脸 / 倾斜 / 低分辨率等变体，
 *    在多个 detect-threshold 下跑 YuNet，看检出率和人脸宽度，用来定「检测阈值」。
 * 2. width —— 把同一张图等比缩小再贴回原画布，制造不同人脸宽度，分别提取特征与原始特征比对，
 *    看「脸宽掉到多少相似度开始崩」，用来定 min-face-width。
 *
 * 只读样本、只写报告，不改线上数据。
 *
 * 用法（web 不启动，跑完退出）：
 *   java -jar target/ltci-face-demo-1.0.0.jar \
 *     --bench.enabled=true --spring.main.web-application-type=none \
 *     --bench.dir=samples --bench.out=参数实验结果.md --bench.mode=all
 */
@Component
@ConditionalOnProperty(name = "bench.enabled", havingValue = "true")
public class ParamBenchRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(ParamBenchRunner.class);

    private static final List<String> EXTS = List.of(".jpg", ".jpeg", ".png", ".bmp", ".webp");

    static {
        OpenCV.loadLocally();
    }

    @Value("${face.yunet-model}")
    private String yunetModel;

    @Value("${face.sface-model}")
    private String sfaceModel;

    @Value("${bench.dir:samples}")
    private String benchDir;

    @Value("${bench.out:参数实验结果.md}")
    private String benchOut;

    @Value("${bench.mode:all}")
    private String benchMode;

    @Value("${bench.max-side:1280}")
    private int maxSide;

    @Value("${bench.thresholds:0.9,0.8,0.7,0.6,0.5,0.4,0.3}")
    private String thresholdsRaw;

    /** 与 application.yml 的 face.min-face-width 对齐，用于判断"小脸被拦"的比例 */
    @Value("${face.min-face-width:80}")
    private int minFaceWidth;

    @Value("${face.quality.min-brightness:40}")
    private double minBrightness;

    @Value("${face.quality.max-brightness:220}")
    private double maxBrightness;

    @Value("${face.quality.min-sharpness:60}")
    private double minSharpness;

    /** 脸宽实验用的缩放档位 */
    @Value("${bench.width-scales:0.12,0.16,0.20,0.25,0.30,0.40,0.50,0.70,1.0}")
    private String widthScalesRaw;

    private static final List<String> CONDS = List.of(
            "normal", "dark", "backlight", "blur", "small", "side", "tilt", "lowres",
            "very_dark", "very_blur", "tiny", "extreme_side", "combo");

    @Override
    public void run(ApplicationArguments args) throws Exception {
        List<Path> files = listImages(Paths.get(benchDir));
        if (files.isEmpty()) {
            log.error("目录 {} 下没有可用图片，退出", benchDir);
            return;
        }
        String yunet = ModelFiles.stage(yunetModel);

        List<Mat> bases = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (Path p : files) {
            Mat src = Imgcodecs.imread(p.toString());
            if (src == null || src.empty()) {
                continue;
            }
            bases.add(toStandard(src));
            names.add(p.getFileName().toString());
        }

        StringBuilder sb = new StringBuilder();
        sb.append("# 检测参数实验\n\n");
        sb.append("- 样本：").append(bases.size()).append(" 张（统一缩到长边 ").append(maxSide).append("）\n");
        sb.append("- 判定口径：检出到人脸 **且** 人脸宽度 ≥ ").append(minFaceWidth).append("px 记为可用\n");
        sb.append("- 每种条件由同一批图做变换得到，条件之间可比\n\n");

        boolean doDetect = !"width".equalsIgnoreCase(benchMode);
        boolean doWidth = !"detect".equalsIgnoreCase(benchMode);

        if (doDetect) {
            detectExperiment(sb, yunet, bases);
            qualityExperiment(sb, yunet, bases);
        }
        if (doWidth) {
            widthExperiment(sb, yunet, ModelFiles.stage(sfaceModel), bases, names);
        }

        sb.append("\n## 结论怎么用\n\n");
        sb.append("- **检测阈值**：如果各档检出率几乎一致，说明阈值不是瓶颈，别为了「优化」而调它\n");
        sb.append("- **最小脸宽**：脸宽实验里相似度开始明显下滑的那个宽度，就是 min-face-width 的下限\n");
        sb.append("- 小脸掉下来要改的是引导（提示靠近、把脸放进框），不是把宽度阈值一降再降\n");

        Path out = Paths.get(benchOut);
        Files.writeString(out, sb.toString(), StandardCharsets.UTF_8);
        log.info("报告已写入 {}（控制台中文可能乱码，看文件即可）", out.toAbsolutePath());
    }

    // ==================== 实验一：各条件下的检出 ====================

    private void detectExperiment(StringBuilder sb, String yunet, List<Mat> bases) {
        List<Float> thresholds = parseFloats(thresholdsRaw, true);
        int total = bases.size();

        Map<String, int[]> ok = new LinkedHashMap<>();
        Map<String, int[]> det = new LinkedHashMap<>();
        Map<String, double[]> wSum = new LinkedHashMap<>();
        Map<String, double[]> sSum = new LinkedHashMap<>();
        for (String c : CONDS) {
            ok.put(c, new int[thresholds.size()]);
            det.put(c, new int[thresholds.size()]);
            wSum.put(c, new double[thresholds.size()]);
            sSum.put(c, new double[thresholds.size()]);
        }

        for (int ti = 0; ti < thresholds.size(); ti++) {
            float th = thresholds.get(ti);
            FaceDetectorYN detector = FaceDetectorYN.create(yunet, "", new Size(320, 320), th, 0.3f, 5000);
            for (Mat base : bases) {
                for (String cond : CONDS) {
                    Mat img = variant(base, cond);
                    Mat faces = new Mat();
                    detector.setInputSize(new Size(img.cols(), img.rows()));
                    detector.detect(img, faces);
                    if (faces.rows() > 0) {
                        det.get(cond)[ti]++;
                        float[] row = new float[15];
                        faces.get(pickLargest(faces), 0, row);
                        wSum.get(cond)[ti] += row[2];
                        sSum.get(cond)[ti] += row[14];
                        if (row[2] >= minFaceWidth) {
                            ok.get(cond)[ti]++;
                        }
                    }
                    faces.release();
                    img.release();
                }
            }
            log.info("检测实验：阈值 {} 完成", th);
        }

        sb.append("## 一、各条件检出情况\n\n");
        sb.append("### 可用率（检出且脸宽 ≥ ").append(minFaceWidth).append("px）\n\n");
        header(sb, thresholds);
        for (String c : CONDS) {
            sb.append("| ").append(cnName(c)).append(" |");
            for (int i = 0; i < thresholds.size(); i++) {
                sb.append(" ").append(ok.get(c)[i]).append("/").append(total)
                        .append(" (").append(pct(ok.get(c)[i], total)).append(") |");
            }
            sb.append("\n");
        }

        sb.append("\n### 只看检出（不卡宽度）\n\n");
        header(sb, thresholds);
        for (String c : CONDS) {
            sb.append("| ").append(cnName(c)).append(" |");
            for (int i = 0; i < thresholds.size(); i++) {
                sb.append(" ").append(det.get(c)[i]).append("/").append(total).append(" |");
            }
            sb.append("\n");
        }

        sb.append("\n### 平均脸宽 / 平均置信度（阈值 0.6 档）\n\n");
        int i06 = thresholds.indexOf(0.6f);
        sb.append("| 条件 | 平均脸宽 | 平均置信度 | 检出率 |\n|---|---|---|---|\n");
        for (String c : CONDS) {
            int d = det.get(c)[Math.max(0, i06)];
            double aw = d == 0 ? 0 : wSum.get(c)[Math.max(0, i06)] / d;
            double asc = d == 0 ? 0 : sSum.get(c)[Math.max(0, i06)] / d;
            sb.append("| ").append(cnName(c)).append(" | ").append(Math.round(aw)).append("px | ")
                    .append(String.format("%.3f", asc)).append(" | ")
                    .append(pct(d, total)).append(" |\n");
        }
        sb.append("\n");
    }

    // ==================== 实验三：质量闸会拦掉哪些条件 ====================

    private void qualityExperiment(StringBuilder sb, String yunet, List<Mat> bases) {
        FaceDetectorYN detector = FaceDetectorYN.create(yunet, "", new Size(320, 320), 0.6f, 0.3f, 5000);

        sb.append("## 二、画质闸：各条件会被哪道闸拦下\n\n");
        sb.append("当前阈值：亮度 ").append((int) minBrightness).append("~").append((int) maxBrightness)
                .append("，清晰度 ≥ ").append((int) minSharpness)
                .append("，脸宽 ≥ ").append(minFaceWidth).append("px\n\n");
        sb.append("| 条件 | 平均亮度 | 平均清晰度 | 平均脸宽 | 亮度不过 | 清晰度不过 | 脸宽不过 |\n");
        sb.append("|---|---|---|---|---|---|---|\n");

        for (String cond : CONDS) {
            double bSum = 0, sSum = 0, wSum = 0;
            int dim = 0, blurry = 0, small = 0, n = 0;
            for (Mat base : bases) {
                Mat img = variant(base, cond);
                float[] row = detectRow(detector, img);
                if (row != null) {
                    n++;
                    wSum += row[2];
                    double[] q = qualityOf(img);
                    bSum += q[0];
                    sSum += q[1];
                    if (q[0] < minBrightness || q[0] > maxBrightness) {
                        dim++;
                    }
                    if (q[1] < minSharpness) {
                        blurry++;
                    }
                    if (row[2] < minFaceWidth) {
                        small++;
                    }
                }
                img.release();
            }
            if (n == 0) {
                sb.append("| ").append(cnName(cond)).append(" | - | - | - | 全部未检出 | | |\n");
                continue;
            }
            sb.append("| ").append(cnName(cond)).append(" | ")
                    .append(Math.round(bSum / n)).append(" | ")
                    .append(Math.round(sSum / n)).append(" | ")
                    .append(Math.round(wSum / n)).append("px | ")
                    .append(dim).append("/").append(n).append(" | ")
                    .append(blurry).append("/").append(n).append(" | ")
                    .append(small).append("/").append(n).append(" |\n");
        }
        sb.append("\n");

        // 对照：整图算清晰度 vs 人脸 ROI（统一缩到 128）算清晰度
        sb.append("### 清晰度算法对照：整图 vs 人脸 ROI\n\n");
        sb.append("整图拉普拉斯方差受背景和分辨率影响；ROI 版本先裁脸再固定缩到 128×128，只反映脸部细节。\n\n");
        sb.append("| 条件 | 整图清晰度 | ROI 清晰度 | 整图<" + (int) minSharpness + " | ROI<" + (int) minSharpness + " |\n");
        sb.append("|---|---|---|---|---|\n");
        for (String cond : CONDS) {
            double gSum = 0, rSum = 0;
            int gBad = 0, rBad = 0, n = 0;
            for (Mat base : bases) {
                Mat img = variant(base, cond);
                float[] row = detectRow(detector, img);
                if (row != null) {
                    n++;
                    double g = qualityOf(img)[1];
                    double r = roiSharpness(img, row);
                    gSum += g;
                    rSum += r;
                    if (g < minSharpness) {
                        gBad++;
                    }
                    if (r < minSharpness) {
                        rBad++;
                    }
                }
                img.release();
            }
            if (n == 0) {
                continue;
            }
            sb.append("| ").append(cnName(cond)).append(" | ")
                    .append(Math.round(gSum / n)).append(" | ")
                    .append(Math.round(rSum / n)).append(" | ")
                    .append(gBad).append("/").append(n).append(" | ")
                    .append(rBad).append("/").append(n).append(" |\n");
        }
        sb.append("\n");

        // 亮度同样的问题：整图均值被背景拖累
        sb.append("### 亮度对照：整图均值 vs 人脸 ROI 均值\n\n");
        sb.append("整图亮度在暗背景下会被拉低，导致明明是正常室内光照也被判\"画面偏暗\"。\n\n");
        sb.append("| 条件 | 整图亮度 | ROI 亮度 | 整图<" + (int) minBrightness + " | ROI<" + (int) minBrightness + " |\n");
        sb.append("|---|---|---|---|---|\n");
        for (String cond : CONDS) {
            double gSum = 0, rSum = 0;
            int gBad = 0, rBad = 0, n = 0;
            for (Mat base : bases) {
                Mat img = variant(base, cond);
                float[] row = detectRow(detector, img);
                if (row != null) {
                    n++;
                    double g = Core.mean(img).val[0];
                    double r = roiBrightness(img, row);
                    gSum += g;
                    rSum += r;
                    if (g < minBrightness) {
                        gBad++;
                    }
                    if (r < minBrightness) {
                        rBad++;
                    }
                }
                img.release();
            }
            if (n == 0) {
                continue;
            }
            sb.append("| ").append(cnName(cond)).append(" | ")
                    .append(Math.round(gSum / n)).append(" | ")
                    .append(Math.round(rSum / n)).append(" | ")
                    .append(gBad).append("/").append(n).append(" | ")
                    .append(rBad).append("/").append(n).append(" |\n");
        }
        sb.append("\n");

    }

    private double roiBrightness(Mat img, float[] row) {
        int[] box = {(int) row[0], (int) row[1], (int) row[2], (int) row[3]};
        int pad = (int) (box[2] * 0.2);
        int x = Math.max(0, box[0] - pad);
        int y = Math.max(0, box[1] - pad);
        int w = Math.min(img.cols() - x, box[2] + pad * 2);
        int h = Math.min(img.rows() - y, box[3] + pad * 2);
        if (w <= 4 || h <= 4) {
            return 0;
        }
        Mat roi = img.submat(y, y + h, x, x + w);
        Mat gray = new Mat();
        Imgproc.cvtColor(roi, gray, Imgproc.COLOR_BGR2GRAY);
        double v = Core.mean(gray).val[0];
        gray.release();
        return v;
    }

    /** 裁出人脸区域（带 20% 余量）再缩到 128×128，算拉普拉斯方差 */
    private double roiSharpness(Mat img, float[] row) {
        int pad = (int) (row[2] * 0.2);
        int x = Math.max(0, (int) row[0] - pad);
        int y = Math.max(0, (int) row[1] - pad);
        int w = Math.min(img.cols() - x, (int) row[2] + pad * 2);
        int h = Math.min(img.rows() - y, (int) row[3] + pad * 2);
        if (w <= 4 || h <= 4) {
            return 0;
        }
        Mat roi = img.submat(y, y + h, x, x + w);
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

    /** 与 OpenCvSFaceEngine.evaluate 保持同样的算法：灰度均值 + 拉普拉斯方差 */
    private double[] qualityOf(Mat bgr) {
        Mat gray = new Mat();
        Imgproc.cvtColor(bgr, gray, Imgproc.COLOR_BGR2GRAY);
        double brightness = Core.mean(gray).val[0];
        Mat lap = new Mat();
        Imgproc.Laplacian(gray, lap, CvType.CV_64F);
        MatOfDouble mu = new MatOfDouble();
        MatOfDouble sigma = new MatOfDouble();
        Core.meanStdDev(lap, mu, sigma);
        double sharpness = sigma.get(0, 0)[0] * sigma.get(0, 0)[0];
        gray.release();
        lap.release();
        mu.release();
        sigma.release();
        return new double[]{brightness, sharpness};
    }

    // ==================== 实验二：脸宽 vs 相似度 ====================

    private void widthExperiment(StringBuilder sb, String yunet, String sface, List<Mat> bases, List<String> names) {
        List<Float> scales = parseFloats(widthScalesRaw, false);
        FaceDetectorYN detector = FaceDetectorYN.create(yunet, "", new Size(320, 320), 0.6f, 0.3f, 5000);
        FaceRecognizerSF recognizer = FaceRecognizerSF.create(sface, "");

        Map<Float, double[]> cosSum = new LinkedHashMap<>();
        Map<Float, double[]> widthAvg = new LinkedHashMap<>();
        Map<Float, int[]> hit = new LinkedHashMap<>();
        Map<Float, double[]> minCos = new LinkedHashMap<>();
        for (Float s : scales) {
            cosSum.put(s, new double[1]);
            widthAvg.put(s, new double[1]);
            hit.put(s, new int[1]);
            minCos.put(s, new double[]{1.0});
        }

        int valid = 0;
        for (Mat base : bases) {
            float[] refRow = detectRow(detector, base);
            if (refRow == null) {
                continue;
            }
            Mat refFeat = featureOf(recognizer, base, refRow);
            if (refFeat == null) {
                continue;
            }
            valid++;
            for (Float s : scales) {
                Mat shrunk = shrinkOntoCanvas(base, s);
                float[] row = detectRow(detector, shrunk);
                if (row != null) {
                    hit.get(s)[0]++;
                    widthAvg.get(s)[0] += row[2];
                    Mat f = featureOf(recognizer, shrunk, row);
                    if (f != null) {
                        double cos = recognizer.match(refFeat, f, FaceRecognizerSF.FR_COSINE);
                        cosSum.get(s)[0] += cos;
                        minCos.get(s)[0] = Math.min(minCos.get(s)[0], cos);
                    }
                    if (f != null) {
                        f.release();
                    }
                }
                shrunk.release();
            }
            refFeat.release();
        }
        sb.append("## 三、脸宽 vs 相似度（同人自比，基准是未缩小的原图）\n\n");
        sb.append("有效样本 ").append(valid).append(" 张。缩得越小脸越窄，看相似度在哪一档掉下去。\n\n");
        sb.append("| 缩放 | 平均脸宽 | 检出率 | 平均相似度 | 最差相似度 | SFace 阈值 0.363 |\n");
        sb.append("|---|---|---|---|---|---|\n");
        for (Float s : scales) {
            int h = hit.get(s)[0];
            double aw = h == 0 ? 0 : widthAvg.get(s)[0] / h;
            double ac = h == 0 ? 0 : cosSum.get(s)[0] / h;
            double mn = h == 0 ? 0 : minCos.get(s)[0];
            sb.append("| ").append(String.format("%.2f", s)).append("× | ")
                    .append(Math.round(aw)).append("px | ")
                    .append(pct(h, valid)).append(" | ")
                    .append(String.format("%.4f", ac)).append(" | ")
                    .append(String.format("%.4f", mn)).append(" | ")
                    .append(ac >= 0.363 ? "过" : "**不过**").append(" |\n");
        }
        sb.append("\n");
    }

    /** 缩小后贴在原尺寸黑底中央，保证画布尺寸不变、只有脸变小 */
    private Mat shrinkOntoCanvas(Mat base, float scale) {
        int w = Math.max(1, Math.round(base.cols() * scale));
        int h = Math.max(1, Math.round(base.rows() * scale));
        Mat tiny = new Mat();
        Imgproc.resize(base, tiny, new Size(w, h), 0, 0, Imgproc.INTER_AREA);
        Mat canvas = Mat.zeros(base.size(), base.type());
        int x = (base.cols() - w) / 2, y = (base.rows() - h) / 2;
        tiny.copyTo(canvas.submat(y, y + h, x, x + w));
        tiny.release();
        return canvas;
    }

    private float[] detectRow(FaceDetectorYN detector, Mat img) {
        Mat faces = new Mat();
        detector.setInputSize(new Size(img.cols(), img.rows()));
        detector.detect(img, faces);
        if (faces.rows() == 0) {
            faces.release();
            return null;
        }
        float[] row = new float[15];
        faces.get(pickLargest(faces), 0, row);
        faces.release();
        return row;
    }

    private Mat featureOf(FaceRecognizerSF recognizer, Mat img, float[] row) {
        Mat faces = new Mat(1, 15, CvType.CV_32F);
        faces.put(0, 0, row);
        Mat aligned = new Mat();
        recognizer.alignCrop(img, faces.row(0), aligned);
        Mat feat = new Mat();
        recognizer.feature(aligned, feat);
        aligned.release();
        faces.release();
        return feat.empty() ? null : feat;
    }

    private static int pickLargest(Mat faces) {
        int best = 0;
        double bestArea = -1;
        for (int i = 0; i < faces.rows(); i++) {
            float[] r = new float[15];
            faces.get(i, 0, r);
            double area = (double) r[2] * r[3];
            if (area > bestArea) {
                bestArea = area;
                best = i;
            }
        }
        return best;
    }

    // ==================== 变体生成 ====================

    private Mat variant(Mat base, String cond) {
        Mat out = new Mat();
        switch (cond) {
            case "normal" -> base.copyTo(out);
            case "dark" -> Core.convertScaleAbs(base, out, 0.32, 5);
            case "very_dark" -> Core.convertScaleAbs(base, out, 0.12, 0);
            case "backlight" -> Core.convertScaleAbs(base, out, 0.45, 115);
            case "blur" -> Imgproc.GaussianBlur(base, out, new Size(5, 5), 0);
            case "very_blur" -> Imgproc.GaussianBlur(base, out, new Size(13, 13), 0);
            case "small" -> out = scaleOnCanvas(base, 0.30f);
            case "tiny" -> out = scaleOnCanvas(base, 0.12f);
            case "side" -> out = perspective(base, 0.22);
            case "extreme_side" -> out = perspective(base, 0.45);
            case "tilt" -> {
                Mat m = Imgproc.getRotationMatrix2D(new Point(base.cols() / 2.0, base.rows() / 2.0), 16, 1.0);
                Imgproc.warpAffine(base, out, m, base.size(),
                        Imgproc.INTER_LINEAR, Core.BORDER_CONSTANT, new Scalar(0, 0, 0));
                m.release();
            }
            case "lowres" -> {
                int longSide = Math.max(base.cols(), base.rows());
                double s = 240.0 / longSide;
                Mat smallMat = new Mat();
                Imgproc.resize(base, smallMat, new Size(Math.round(base.cols() * s), Math.round(base.rows() * s)));
                Imgproc.resize(smallMat, out, base.size(), 0, 0, Imgproc.INTER_LINEAR);
                smallMat.release();
            }
            // 最接近真实最差场景：暗 + 糊 + 远（脸缩小）
            case "combo" -> {
                Mat step = new Mat();
                Core.convertScaleAbs(base, step, 0.25, 0);
                Mat blurred = new Mat();
                Imgproc.GaussianBlur(step, blurred, new Size(7, 7), 0);
                out = scaleOnCanvas(blurred, 0.45f);
                step.release();
                blurred.release();
            }
            default -> base.copyTo(out);
        }
        return out;
    }

    private Mat scaleOnCanvas(Mat base, float scale) {
        return shrinkOntoCanvas(base, scale);
    }

    private Mat perspective(Mat base, double squeeze) {
        double w = base.cols(), h = base.rows();
        MatOfPoint2f src = new MatOfPoint2f(
                new Point(0, 0), new Point(w, 0), new Point(w, h), new Point(0, h));
        MatOfPoint2f dst = new MatOfPoint2f(
                new Point(w * squeeze, 0), new Point(w, 0), new Point(w, h), new Point(w * squeeze, h));
        Mat m = Imgproc.getPerspectiveTransform(src, dst);
        Mat out = new Mat();
        Imgproc.warpPerspective(base, out, m, base.size());
        src.release();
        dst.release();
        m.release();
        return out;
    }

    /** 统一到 maxSide 长边，与线上 analyze() 的处理一致 */
    private Mat toStandard(Mat src) {
        int longSide = Math.max(src.cols(), src.rows());
        if (longSide <= maxSide) {
            return src;
        }
        Mat out = new Mat();
        double s = (double) maxSide / longSide;
        Imgproc.resize(src, out, new Size(Math.round(src.cols() * s), Math.round(src.rows() * s)));
        return out;
    }

    // ==================== 报告辅助 ====================

    private void header(StringBuilder sb, List<Float> thresholds) {
        sb.append("| 条件 |");
        for (Float t : thresholds) {
            sb.append(" ").append(String.format("%.1f", t)).append(" |");
        }
        sb.append("\n|---|");
        for (int i = 0; i < thresholds.size(); i++) {
            sb.append("---|");
        }
        sb.append("\n");
    }

    private static String pct(int n, int total) {
        return total == 0 ? "0%" : Math.round(100.0 * n / total) + "%";
    }

    private static String cnName(String c) {
        return switch (c) {
            case "normal" -> "正常";
            case "dark" -> "暗光(0.32)";
            case "very_dark" -> "极暗(0.12)";
            case "backlight" -> "逆光/过曝";
            case "blur" -> "模糊5×5";
            case "very_blur" -> "严重模糊13×13";
            case "small" -> "小脸(缩30%)";
            case "tiny" -> "极小脸(缩12%)";
            case "side" -> "侧脸(压22%)";
            case "extreme_side" -> "大侧脸(压45%)";
            case "tilt" -> "倾斜16°";
            case "lowres" -> "低分辨率240";
            case "combo" -> "复合:暗+糊+远";
            default -> c;
        };
    }

    private List<Float> parseFloats(String raw, boolean desc) {
        List<Float> list = new ArrayList<>();
        for (String s : raw.split(",")) {
            String v = s.trim();
            if (!v.isEmpty()) {
                list.add(Float.parseFloat(v));
            }
        }
        if (desc) {
            list.sort(Comparator.reverseOrder());
        } else {
            list.sort(Comparator.naturalOrder());
        }
        return list;
    }

    private static List<Path> listImages(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(Files::isRegularFile)
                    .filter(p -> EXTS.stream().anyMatch(e ->
                            p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(e)))
                    .sorted()
                    .toList();
        }
    }
}
