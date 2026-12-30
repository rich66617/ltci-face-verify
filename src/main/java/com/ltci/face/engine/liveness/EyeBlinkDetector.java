package com.ltci.face.engine.liveness;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import com.ltci.face.engine.ModelFiles;
import org.opencv.core.Mat;
import org.opencv.core.Size;
import org.opencv.imgproc.Imgproc;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.nio.FloatBuffer;
import java.util.Map;

/**
 * 睁眼/闭眼微分类器（PINTO0309/OCEC，MIT）。
 * <p>
 * 输入是紧裁的 RGB 眼部小图，官方训练尺寸 24x40（高x宽），输出 sigmoid 的「睁眼概率」，
 * 官方 F1 约 0.994、CPU 单次推理 &lt;1ms。项目里 YuNet 只给 5 个关键点（双眼中心、鼻尖、两嘴角），
 * 没有上下眼睑，单靠 5 点算 EAR 判不了眨眼，所以用这个微分类器补上。
 * <p>
 * 预处理与官方 demo_ocec.py 一致：BGR→RGB、resize 到模型 H/W、/255、NCHW float32，不做均值方差归一化。
 */
@Component
public class EyeBlinkDetector {

    private static final Logger log = LoggerFactory.getLogger(EyeBlinkDetector.class);

    private final String modelPath;
    private OrtEnvironment env;
    private OrtSession session;
    private String inputName;
    private int height;
    private int width;
    private volatile boolean ready;

    public EyeBlinkDetector(
            @Value("${face.blink.model:models/ocec_s.onnx}") String modelPath) {
        this.modelPath = modelPath;
    }

    @PostConstruct
    public void init() {
        OrtSession.SessionOptions opts = null;
        try {
            String staged = ModelFiles.stage(modelPath);
            env = OrtEnvironment.getEnvironment();
            opts = new OrtSession.SessionOptions();
            opts.setIntraOpNumThreads(1);
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
            session = env.createSession(staged, opts);
            inputName = session.getInputNames().iterator().next();
            long[] shape = ((ai.onnxruntime.TensorInfo) session.getInputInfo().get(inputName).getInfo()).getShape();
            height = (int) shape[2];
            width = (int) shape[3];
            ready = true;
            log.info("眨眼模型就绪: {} 输入={}x{}x{}x{}", staged, shape[0], shape[1], height, width);
        } catch (Exception e) {
            ready = false;
            log.error("眨眼模型加载失败，动作活体中的「眨眼」不可用。模型: {}", modelPath, e);
        } finally {
            if (opts != null) {
                try {
                    opts.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    @PreDestroy
    public void close() {
        try {
            if (session != null) {
                session.close();
            }
        } catch (Exception ignored) {
        }
    }

    public boolean isReady() {
        return ready;
    }

    /**
     * 对眼部 BGR 小图判睁眼概率，返回 [0,1]，越大越可能是睁眼。
     * 官方口径：&gt;= 0.5 睁眼、&lt; 0.5 闭眼。
     */
    public float openProbability(Mat bgrEye) {
        if (!ready || bgrEye == null || bgrEye.empty()) {
            return -1f;
        }
        Mat rgb = new Mat();
        Mat resized = new Mat();
        try {
            Imgproc.cvtColor(bgrEye, rgb, Imgproc.COLOR_BGR2RGB);
            Imgproc.resize(rgb, resized, new Size(width, height), 0, 0, Imgproc.INTER_LINEAR);
            byte[] data = new byte[width * height * 3];
            resized.get(0, 0, data);
            float[] chw = new float[data.length];
            for (int i = 0; i < width * height; i++) {
                chw[i] = (data[i * 3] & 0xff) / 255f;
                chw[width * height + i] = (data[i * 3 + 1] & 0xff) / 255f;
                chw[2 * width * height + i] = (data[i * 3 + 2] & 0xff) / 255f;
            }
            try (OnnxTensor tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(chw),
                    new long[]{1, 3, height, width})) {
                try (OrtSession.Result r = session.run(Map.of(inputName, tensor))) {
                    Object v = r.get(0).getValue();
                    if (v instanceof float[][] arr) {
                        return arr[0][0];
                    }
                    if (v instanceof float[] arr) {
                        return arr[0];
                    }
                    return -1f;
                }
            }
        } catch (Exception e) {
            log.warn("眨眼推理失败: {}", e.getMessage());
            return -1f;
        } finally {
            rgb.release();
            resized.release();
        }
    }
}
