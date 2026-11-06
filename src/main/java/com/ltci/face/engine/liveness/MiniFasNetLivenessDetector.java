package com.ltci.face.engine.liveness;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import com.ltci.face.engine.ModelFiles;
import com.ltci.face.engine.model.LivenessResult;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.opencv.core.Mat;
import org.opencv.core.Size;
import org.opencv.imgproc.Imgproc;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.FloatBuffer;
import java.util.Map;

/**
 * 静默活体检测：MiniFASNetV2 + MiniFASNetV1SE 双模型融合。
 * <p>
 * 来源 minivision-ai/Silent-Face-Anti-Spoofing（Apache 2.0），ONNX 由官方 .pth 等价转换而来。
 * 单模型仅 1.7MB，纯 CPU 推理在 10ms 量级，适合护工上门签到的移动端场景。
 * <p>
 * 三分类输出顺序：0 = 纸质照片攻击，1 = 真人，2 = 屏幕翻拍/回放攻击。
 * <p>
 * 推理用 ONNX Runtime 而不是 OpenCV Dnn：openpnp 打包的 opencv 编译时关闭了 dnn 模块，
 * Dnn.readNetFromONNX 会抛 UnsatisfiedLinkError（已实测）。
 * <p>
 * <b>能力边界</b>：只覆盖 2D 呈现类攻击（打印照片、手机/平板屏幕翻拍、视频回放）。
 * 对 3D 面具、深度伪造、品质极高的屏幕不保证，需要动作配合或红外/3D 结构光。
 */
@Component
public class MiniFasNetLivenessDetector {

    private static final Logger log = LoggerFactory.getLogger(MiniFasNetLivenessDetector.class);

    /** 模型输入边长 */
    private static final int INPUT_SIZE = 80;
    private static final int PIXELS = INPUT_SIZE * INPUT_SIZE;

    private final String v2Path;
    private final String v1sePath;
    /** V2 官方裁剪倍率 2.7，V1SE 为 4.0 */
    private final double v2Scale;
    private final double v1seScale;
    /** 是否把像素归一到 [0,1]。实测该权重吃 0~255 原始值，归一化后全盘误判为翻拍 */
    private final boolean normalize;
    private final float liveThreshold;

    private OrtEnvironment env;
    private OrtSession sessionV2;
    private OrtSession sessionV1se;
    private String inputNameV2;
    private String inputNameV1se;
    private volatile boolean ready;

    public MiniFasNetLivenessDetector(
            @Value("${face.liveness.v2-model:models/MiniFASNetV2.onnx}") String v2Path,
            @Value("${face.liveness.v1se-model:models/MiniFASNetV1SE.onnx}") String v1sePath,
            @Value("${face.liveness.v2-scale:2.7}") double v2Scale,
            @Value("${face.liveness.v1se-scale:4.0}") double v1seScale,
            @Value("${face.liveness.normalize:false}") boolean normalize,
            @Value("${face.liveness.threshold:0.5}") float liveThreshold) {
        this.v2Path = v2Path;
        this.v1sePath = v1sePath;
        this.v2Scale = v2Scale;
        this.v1seScale = v1seScale;
        this.normalize = normalize;
        this.liveThreshold = liveThreshold;
    }

    @PostConstruct
    public void init() {
        try {
            long t0 = System.currentTimeMillis();
            env = OrtEnvironment.getEnvironment();
            sessionV2 = createSession(v2Path);
            sessionV1se = createSession(v1sePath);
            inputNameV2 = sessionV2.getInputNames().iterator().next();
            inputNameV1se = sessionV1se.getInputNames().iterator().next();
            ready = true;
            log.info("静默活体就绪: MiniFASNetV2 + V1SE, 输入={}, normalize={}, 阈值={}, 耗时={}ms",
                    inputNameV2, normalize, liveThreshold, System.currentTimeMillis() - t0);
        } catch (Exception e) {
            ready = false;
            log.error("活体模型加载失败，比对功能不受影响但无法防代打卡。模型: {} / {}", v2Path, v1sePath, e);
        }
    }

    private OrtSession createSession(String path) throws OrtException {
        OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
        opts.setIntraOpNumThreads(Math.max(1, Runtime.getRuntime().availableProcessors() / 2));
        opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
        return env.createSession(ModelFiles.stage(path), opts);
    }

    @PreDestroy
    public void close() {
        try {
            if (sessionV2 != null) {
                sessionV2.close();
            }
            if (sessionV1se != null) {
                sessionV1se.close();
            }
        } catch (OrtException e) {
            log.warn("关闭活体会话失败", e);
        }
    }

    public boolean isReady() {
        return ready;
    }

    /**
     * 对指定人脸框做活体判定。
     *
     * @param bgrImage BGR 图像
     * @param box      人脸框 [x, y, w, h]，必须与 bgrImage 同一坐标系
     */
    public LivenessResult predict(Mat bgrImage, int[] box) {
        if (!ready) {
            return LivenessResult.unsupported("活体模型未加载，请检查 models/ 下的 MiniFASNet*.onnx");
        }
        if (bgrImage == null || bgrImage.empty()) {
            return LivenessResult.unsupported("图片为空");
        }
        if (box == null || box.length < 4 || box[2] <= 0 || box[3] <= 0) {
            return LivenessResult.unsupported("未检测到人脸，无法做活体判定");
        }

        float[] pV2 = infer(sessionV2, inputNameV2, bgrImage, box, v2Scale);
        float[] pV1se = infer(sessionV1se, inputNameV1se, bgrImage, box, v1seScale);

        // 官方融合方式：两个模型 softmax 概率取均值
        float print = (pV2[0] + pV1se[0]) / 2f;
        float live = (pV2[1] + pV1se[1]) / 2f;
        float replay = (pV2[2] + pV1se[2]) / 2f;

        boolean isLive = live >= liveThreshold;
        String reason;
        if (isLive) {
            reason = "判定为真人";
        } else if (print >= replay) {
            reason = "疑似纸质照片翻拍，请本人正对摄像头";
        } else {
            reason = "疑似手机/屏幕翻拍或回放，请本人正对摄像头";
        }
        return LivenessResult.of(isLive, live, print, replay, reason);
    }

    /** 单个模型的推理，返回 3 类 softmax 概率。 */
    private float[] infer(OrtSession session, String inputName, Mat bgrImage, int[] box, double targetScale) {
        Mat crop = cropFace(bgrImage, box, targetScale);
        try {
            float[] input = toNchw(crop);
            long[] shape = {1, 3, INPUT_SIZE, INPUT_SIZE};
            try (OnnxTensor tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(input), shape);
                 OrtSession.Result result = session.run(Map.of(inputName, tensor))) {
                float[][] logits = (float[][]) result.get(0).getValue();
                return softmax(logits[0]);
            }
        } catch (OrtException e) {
            throw new IllegalStateException("活体推理失败: " + e.getMessage(), e);
        } finally {
            crop.release();
        }
    }

    /**
     * 像素转 NCHW float。模型按 BGR 训练，不能转 RGB。
     */
    private float[] toNchw(Mat crop) {
        byte[] px = new byte[PIXELS * 3];
        crop.get(0, 0, px);
        float[] out = new float[3 * PIXELS];
        float factor = normalize ? 1f / 255f : 1f;
        for (int i = 0; i < PIXELS; i++) {
            int b = i * 3;
            out[i] = (px[b] & 0xFF) * factor;
            out[PIXELS + i] = (px[b + 1] & 0xFF) * factor;
            out[2 * PIXELS + i] = (px[b + 2] & 0xFF) * factor;
        }
        return out;
    }

    /**
     * 按官方逻辑裁剪：以人脸框中心为心，边长乘以倍率，超出画面部分截断，再缩放到 80×80。
     */
    private Mat cropFace(Mat img, int[] box, double targetScale) {
        int srcH = img.rows();
        int srcW = img.cols();
        int x = box[0];
        int y = box[1];
        int bw = Math.max(1, box[2]);
        int bh = Math.max(1, box[3]);

        // 人脸本身比图还大时，倍率退化为尽量大的完整裁剪
        double scale = Math.min(Math.min((srcH - 1.0) / bh, (srcW - 1.0) / bw), targetScale);
        double newW = bw * scale;
        double newH = bh * scale;
        double cx = x + bw / 2.0;
        double cy = y + bh / 2.0;

        int x1 = (int) Math.max(0, Math.floor(cx - newW / 2));
        int y1 = (int) Math.max(0, Math.floor(cy - newH / 2));
        int x2 = (int) Math.min(srcW - 1, Math.ceil(cx + newW / 2));
        int y2 = (int) Math.min(srcH - 1, Math.ceil(cy + newH / 2));
        if (x2 <= x1) {
            x2 = Math.min(srcW - 1, x1 + 1);
        }
        if (y2 <= y1) {
            y2 = Math.min(srcH - 1, y1 + 1);
        }

        Mat sub = img.submat(y1, y2 + 1, x1, x2 + 1);
        Mat resized = new Mat();
        try {
            Imgproc.resize(sub, resized, new Size(INPUT_SIZE, INPUT_SIZE));
            return resized.clone();
        } finally {
            sub.release();
            resized.release();
        }
    }

    private float[] softmax(float[] logits) {
        float max = logits[0];
        for (float v : logits) {
            if (v > max) {
                max = v;
            }
        }
        float sum = 0;
        float[] e = new float[logits.length];
        for (int i = 0; i < logits.length; i++) {
            e[i] = (float) Math.exp(logits[i] - max);
            sum += e[i];
        }
        for (int i = 0; i < e.length; i++) {
            e[i] = sum == 0 ? 0 : e[i] / sum;
        }
        return e;
    }
}
