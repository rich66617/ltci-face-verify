package com.ltci.face.web;

import com.ltci.face.engine.FaceEngine;
import com.ltci.face.engine.ImageFormat;
import com.ltci.face.engine.model.FaceAnalysis;
import com.ltci.face.engine.model.LivenessResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/face")
public class FaceController {

    private static final Logger log = LoggerFactory.getLogger(FaceController.class);

    private final FaceEngine engine;
    private final float matchThreshold;
    private final float livenessThreshold;

    public FaceController(FaceEngine engine,
                          @Value("${face.match-threshold:0.363}") float matchThreshold,
                          @Value("${face.liveness.threshold:0.5}") float livenessThreshold) {
        this.engine = engine;
        this.matchThreshold = matchThreshold;
        this.livenessThreshold = livenessThreshold;
    }

    @GetMapping("/info")
    public Map<String, Object> info() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("engine", engine.name());
        data.put("ready", engine.isReady());
        data.put("supportsLiveness", engine.supportsLiveness());
        data.put("matchThreshold", matchThreshold);
        data.put("livenessThreshold", livenessThreshold);
        data.put("license", "Apache-2.0 (YuNet + SFace, OpenCV Zoo; MiniFASNet, minivision-ai)");
        // 本机 OpenCV 编译进来的图片编解码器：手机上传失败时用来区分"格式不支持"还是"文件有问题"
        Map<String, String> codecs = new LinkedHashMap<>();
        for (String line : org.opencv.core.Core.getBuildInformation().split("\\R")) {
            String t = line.trim();
            for (String key : new String[]{"JPEG", "PNG", "WebP", "AVIF", "TIFF"}) {
                if (t.startsWith(key + ":") || t.startsWith(key + " ")) {
                    codecs.put(key, t);
                }
            }
        }
        data.put("imageCodecs", codecs);
        return ok(data);
    }

    @PostMapping("/analyze")
    public Map<String, Object> analyze(@RequestParam("file") MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) {
            return fail("请选择图片");
        }
        FaceAnalysis r = engine.analyze(file.getBytes());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("faceCount", r.faceCount());
        data.put("box", r.box());
        data.put("detectScore", r.detectScore());
        data.put("quality", r.quality());
        data.put("embeddingDim", r.embedding() == null ? 0 : r.embedding().length);
        data.put("liveness", livenessMap(r.liveness()));
        data.put("costMs", r.costMs());
        if (!r.hasFace()) {
            return fail("未检测到人脸", data);
        }
        return ok(data);
    }

    /**
     * 单独做一次活体判定，便于现场调试与留痕排查。
     */
    @PostMapping("/liveness")
    public Map<String, Object> liveness(@RequestParam("file") MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) {
            return fail("请选择图片");
        }
        long t0 = System.currentTimeMillis();
        LivenessResult r = engine.liveness(file.getBytes());
        Map<String, Object> data = livenessMap(r);
        data.put("threshold", livenessThreshold);
        data.put("costMs", System.currentTimeMillis() - t0);
        if (!r.supported()) {
            return fail(r.reason(), data);
        }
        return ok(data);
    }

    @PostMapping("/compare")
    public Map<String, Object> compare(@RequestParam("file1") MultipartFile file1,
                                       @RequestParam("file2") MultipartFile file2) throws IOException {
        if (file1 == null || file1.isEmpty() || file2 == null || file2.isEmpty()) {
            return fail("请同时选择两张图片");
        }

        long t0 = System.currentTimeMillis();
        logUpload("file1", file1);
        logUpload("file2", file2);
        FaceAnalysis a = engine.analyze(file1.getBytes());
        FaceAnalysis b = engine.analyze(file2.getBytes());
        boolean livenessSupported = engine.supportsLiveness();

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("engine", engine.name());
        data.put("threshold", matchThreshold);
        data.put("left", brief(a));
        data.put("right", brief(b));
        data.put("livenessSupported", livenessSupported);
        data.put("livenessThreshold", livenessThreshold);

        if (!a.hasFace() || !b.hasFace()) {
            data.put("pass", false);
            data.put("matchPass", false);
            data.put("livenessPass", false);
            data.put("cosine", null);
            data.put("costMs", System.currentTimeMillis() - t0);
            String msg = !a.hasFace() ? "左侧图片未检测到人脸" : "右侧图片未检测到人脸";
            return fail(msg, data);
        }

        float cosine = engine.cosine(a.embedding(), b.embedding());
        boolean matchPass = cosine >= matchThreshold;

        // 活体：任一张被判定为非活体即不通过。引擎不支持活体时不做否决，但会在返回里标明
        boolean livenessPass = !livenessSupported
                || (a.liveness() != null && a.liveness().live() && b.liveness() != null && b.liveness().live());
        boolean pass = matchPass && livenessPass;

        data.put("cosine", round(cosine));
        data.put("distance", round(1 - cosine));
        data.put("matchPass", matchPass);
        data.put("livenessPass", livenessPass);
        data.put("pass", pass);
        data.put("costMs", System.currentTimeMillis() - t0);

        String conclusion;
        if (!matchPass) {
            conclusion = "判定为不同人";
        } else if (!livenessPass) {
            conclusion = "人脸一致，但检出非活体（疑似照片或屏幕翻拍）";
        } else {
            conclusion = "验证通过：同一人且为活体";
        }
        data.put("conclusion", conclusion);
        return ok(data);
    }

    /**
     * 手机端上传排查用：记录文件名、客户端声明的类型、大小、真实格式与头部字节。
     * 手机浏览器给的 type 经常是 octet-stream 或空，只有真实格式才可信。
     */
    private void logUpload(String tag, MultipartFile file) {
        if (file == null) {
            log.warn("{} 未收到", tag);
            return;
        }
        try {
            byte[] buf = new byte[16];
            int n;
            try (java.io.InputStream in = file.getInputStream()) {
                n = in.readNBytes(buf, 0, buf.length);
            }
            byte[] head = java.util.Arrays.copyOf(buf, Math.max(n, 0));
            log.info("{} 收到 name={} type={} size={} 真实格式={} 头部={}", tag,
                    file.getOriginalFilename(), file.getContentType(), file.getSize(),
                    ImageFormat.describe(head), ImageFormat.hexHead(head, 8));
        } catch (IOException e) {
            log.warn("{} 读取头部失败: {}", tag, e.getMessage());
        }
    }

    private Map<String, Object> livenessMap(LivenessResult r) {
        if (r == null) {
            return null;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("supported", r.supported());
        m.put("live", r.live());
        m.put("label", r.label());
        m.put("liveScore", round(r.liveScore()));
        m.put("printScore", round(r.printScore()));
        m.put("replayScore", round(r.replayScore()));
        m.put("reason", r.reason());
        return m;
    }

    private Map<String, Object> brief(FaceAnalysis r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("faceCount", r.faceCount());
        m.put("box", r.box());
        m.put("detectScore", round(r.detectScore()));
        m.put("quality", r.quality());
        m.put("embeddingDim", r.embedding() == null ? 0 : r.embedding().length);
        m.put("liveness", livenessMap(r.liveness()));
        m.put("costMs", r.costMs());
        return m;
    }

    private double round(double v) {
        return Math.round(v * 10000d) / 10000d;
    }

    private Map<String, Object> ok(Object data) {
        return wrap(0, "ok", data);
    }

    private Map<String, Object> fail(String msg) {
        return wrap(1, msg, null);
    }

    private Map<String, Object> fail(String msg, Object data) {
        return wrap(1, msg, data);
    }

    private Map<String, Object> wrap(int code, String msg, Object data) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("msg", msg);
        m.put("data", data);
        return m;
    }
}
