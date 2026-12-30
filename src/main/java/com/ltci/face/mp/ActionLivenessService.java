package com.ltci.face.mp;

import com.ltci.face.engine.FaceEngine;
import com.ltci.face.engine.model.ActionFrame;
import com.ltci.face.engine.model.ActionLivenessResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 采集页动作活体：随机下发「眨眨眼」或「摇摇头」，连续多帧逐帧验静默活体 + 动作完成。
 * <p>
 * 设计口径：
 * <ul>
 *   <li>每帧都必须检出人脸且通过 MiniFASNet 静默活体，防止拿打印照/屏幕翻拍糊弄动作；</li>
 *   <li>眨眼靠 OCEC 眼部微分类器判睁眼概率，摇摇头靠 YuNet 5 点的鼻尖横向偏移；</li>
 *   <li>用于小程序人脸采集建档与真实照片采集页的「通过才存图」：通过后由服务端发一次性令牌，
 *       /enroll(source=SELF) 验令牌才落盘；本身不写身份核验结论；</li>
 *   <li>模型不可用时明确返回不支持，不假装通过。</li>
 * </ul>
 */
@Service
public class ActionLivenessService {

    private static final Logger log = LoggerFactory.getLogger(ActionLivenessService.class);

    /**
     * 眨眼判据（2026-12-30 按库里 10 张真实戴眼镜人脸校准）：
     * 取每帧双眼睁眼概率的较小值（双眼都睁才算睁），以本序列 75 分位作为该人「睁眼基线」；
     * 只有相对基线明显闭合、且绝对值低于 EYE_CLOSED 才算一次眨眼。
     * 戴眼镜/反光导致基线本身偏低时直接拒识要求摘眼镜，绝不把静态误判当成眨眼放行。
     */
    private static final double EYE_CLOSED = 0.30;
    private static final double EYE_BASELINE_MIN = 0.55;
    private static final double EYE_DROP = 0.40;
    private static final double EYE_RECOVER = 0.15;
    /** 摇头判定阈值：鼻尖相对两眼中点的归一化横向偏移（真实正脸最大约 0.12，故取更高避免误判） */
    private static final double YAW_SIDE = 0.15;
    private static final double YAW_SPAN = 0.30;

    private final FaceEngine engine;

    public ActionLivenessService(FaceEngine engine) {
        this.engine = engine;
    }

    /** 随机出一个动作，返回动作码与给前端的提示文案。 */
    public Map<String, Object> challenge() {
        boolean blink = ThreadLocalRandom.current().nextBoolean() && engine.supportsBlink();
        String action = blink ? "BLINK" : "SHAKE_HEAD";
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("action", action);
        data.put("prompt", blink ? "请对着镜头眨眨眼" : "请对着镜头左右摇摇头");
        data.put("frames", 10);
        data.put("intervalMs", 280);
        data.put("blinkSupported", engine.supportsBlink());
        return data;
    }

    /** 对连续帧做动作活体判定。 */
    public ActionLivenessResult evaluate(String action, List<byte[]> frames) {
        String act = action == null ? "" : action.toUpperCase();
        if (!"BLINK".equals(act) && !"SHAKE_HEAD".equals(act)) {
            return new ActionLivenessResult(act, false, "动作类型无效，请重新开始", "bad action", List.of());
        }
        if ("BLINK".equals(act) && !engine.supportsBlink()) {
            return new ActionLivenessResult(act, false, "眨眼模型不可用，请重新获取动作", "blink unsupported", List.of());
        }
        if (frames == null || frames.size() < 6) {
            return new ActionLivenessResult(act, false, "采集帧数不足，请保持面向镜头重试", "frames=" + (frames == null ? 0 : frames.size()), List.of());
        }

        List<ActionFrame> analyzed = new ArrayList<>();
        for (int i = 0; i < frames.size(); i++) {
            try {
                analyzed.add(engine.analyzeAction(frames.get(i)));
            } catch (Exception e) {
                log.warn("动作活体第 {} 帧分析失败: {}", i + 1, e.getMessage());
                analyzed.add(ActionFrame.empty(0));
            }
        }

        // 逐帧静默活体必须先过；任何一帧翻拍/无人脸都直接拒，避免「动作是真人、中间换照片」的绕过
        for (int i = 0; i < analyzed.size(); i++) {
            ActionFrame f = analyzed.get(i);
            if (!f.hasFace() || f.faceCount() == 0) {
                return result(act, false, "第 " + (i + 1) + " 帧未检测到人脸，请保持本人与证件同框重试", "no face @frame " + (i + 1), analyzed);
            }
            if (f.liveness() == null || !f.liveness().supported()) {
                return result(act, false, "活体服务暂不可用，请稍后重试", "liveness unsupported", analyzed);
            }
            if (!f.liveness().live()) {
                String reason = switch (String.valueOf(f.liveness().label())) {
                    case "PRINT_ATTACK" -> "疑似翻拍纸质照片，请本人现场持证件拍摄";
                    case "REPLAY_ATTACK" -> "疑似翻拍手机或屏幕，请本人现场持证件拍摄";
                    default -> "活体检测未通过，请本人现场持证件拍摄";
                };
                return result(act, false, reason, "liveness reject @frame " + (i + 1), analyzed);
            }
        }

        if ("BLINK".equals(act)) {
            double[] opens = new double[analyzed.size()];
            for (int i = 0; i < analyzed.size(); i++) {
                ActionFrame f = analyzed.get(i);
                if (f.eyeOpenLeft() < 0 || f.eyeOpenRight() < 0) {
                    return result(act, false, "眼睛区域无法识别，请摘下墨镜、正视镜头重试", "eye roi unavailable", analyzed);
                }
                // 双眼都睁才算睁眼：任一只眼闭合或遮挡，本帧都不能当作睁眼基线
                opens[i] = Math.min(f.eyeOpenLeft(), f.eyeOpenRight());
            }
            double baseline = percentile(opens, 0.75);
            if (baseline < EYE_BASELINE_MIN) {
                return result(act, false, "眼镜反光或光线影响眼睛识别，请摘下眼镜、正视镜头重试",
                        String.format("baseline=%.3f too low", baseline), analyzed);
            }
            int open = 0, closed = 0;
            for (double p : opens) {
                if (p <= EYE_CLOSED && p <= baseline - EYE_DROP) {
                    closed++;
                } else if (p >= baseline - EYE_RECOVER) {
                    open++;
                }
            }
            if (closed >= 1 && open >= 2) {
                return result(act, true, "眨眼动作通过",
                        String.format("closed=%d open=%d baseline=%.3f", closed, open, baseline), analyzed);
            }
            return result(act, false, "未检测到完整眨眼动作，请睁眼后明显眨一下再试",
                    String.format("closed=%d open=%d baseline=%.3f", closed, open, baseline), analyzed);
        }

        // SHAKE_HEAD：左右两侧都要转到，防止只偏一下头或预先摆好姿势
        double min = Double.MAX_VALUE, max = -Double.MAX_VALUE;
        for (ActionFrame f : analyzed) {
            min = Math.min(min, f.yaw());
            max = Math.max(max, f.yaw());
        }
        if (max >= YAW_SIDE && min <= -YAW_SIDE && (max - min) >= YAW_SPAN) {
            return result(act, true, "摇头动作通过",
                    String.format("yawMin=%.3f yawMax=%.3f span=%.3f", min, max, max - min), analyzed);
        }
        return result(act, false, "未检测到完整左右摇头动作，请明显向左再向右转头重试",
                String.format("yawMin=%.3f yawMax=%.3f span=%.3f", min, max, max - min), analyzed);
    }

    private static double percentile(double[] values, double q) {
        double[] sorted = values.clone();
        java.util.Arrays.sort(sorted);
        int idx = (int) Math.min(sorted.length - 1, Math.max(0, Math.ceil(q * sorted.length) - 1));
        return sorted[idx];
    }

    private ActionLivenessResult result(String action, boolean pass, String reason, String detail, List<ActionFrame> frames) {
        log.info("动作活体 {} pass={} detail={} frames={}", action, pass, detail, frames.size());
        return new ActionLivenessResult(action, pass, reason, detail, frames);
    }

    /** 把逐帧指标转成前端/留痕可读的 Map 列表。 */
    public static List<Map<String, Object>> frameMaps(ActionLivenessResult r) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ActionFrame f : r.frames()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("faceCount", f.faceCount());
            m.put("yaw", Math.round(f.yaw() * 1000d) / 1000d);
            m.put("eyeOpenLeft", f.eyeOpenLeft() < 0 ? null : Math.round(f.eyeOpenLeft() * 1000d) / 1000d);
            m.put("eyeOpenRight", f.eyeOpenRight() < 0 ? null : Math.round(f.eyeOpenRight() * 1000d) / 1000d);
            m.put("live", f.liveness() != null && f.liveness().live());
            m.put("costMs", f.costMs());
            out.add(m);
        }
        return out;
    }
}
