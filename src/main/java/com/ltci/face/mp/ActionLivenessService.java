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
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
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
 * <p>
 * 另提供逐帧流式会话（startStream / streamFrame，2026-12-31）：每来一帧就分析一次，
 * 一旦检测到完整动作立即判定通过并结束，不必让用户把动作反复做满整个固定窗口
 * （反复眨眼会把睁眼基线拉低，反而误判失败）。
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

    /** 流式会话最长取帧数（约 4.4 秒 @200ms）与有效期 */
    public static final int STREAM_MAX_FRAMES = 22;
    /** 流式会话至少收到这么多帧且动作成立才判通过，避免单帧噪声误过 */
    private static final int STREAM_MIN_FRAMES = 5;
    private static final long STREAM_TTL_MS = 30_000L;

    private final FaceEngine engine;
    private final Map<String, StreamState> streams = new ConcurrentHashMap<>();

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
        return evaluateAnalyzed(act, analyzed);
    }

    /** 对已逐帧分析好的结果做判定（批量与流式共用同一套阈值口径）。 */
    private ActionLivenessResult evaluateAnalyzed(String act, List<ActionFrame> analyzed) {
        // 逐帧静默活体必须先过；任何一帧翻拍/无人脸都直接拒，避免「动作是真人、中间换照片」的绕过
        for (int i = 0; i < analyzed.size(); i++) {
            ActionFrame f = analyzed.get(i);
            String reject = frameRejectReason(f, i + 1);
            if (reject != null) {
                return result(act, false, reject, frameRejectDetail(f, i + 1), analyzed);
            }
            if ("BLINK".equals(act) && (f.eyeOpenLeft() < 0 || f.eyeOpenRight() < 0)) {
                return result(act, false, "眼睛区域无法识别，请摘下墨镜、正视镜头重试", "eye roi unavailable", analyzed);
            }
        }

        if ("BLINK".equals(act)) {
            double[] opens = eyeOpens(analyzed);
            double baseline = percentile(opens, 0.75);
            if (baseline < EYE_BASELINE_MIN) {
                return result(act, false, "眼镜反光或光线影响眼睛识别，请摘下眼镜、正视镜头重试",
                        String.format("baseline=%.3f too low", baseline), analyzed);
            }
            int[] counts = blinkCounts(opens, baseline);
            int closed = counts[0], open = counts[1];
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

    // ------------------------------------------------------------------
    // 流式会话：逐帧判定，动作一旦成立立即结束
    // ------------------------------------------------------------------

    /** 新建流式活体会话：随机出题，返回 sessionId 与取帧参数。 */
    public Map<String, Object> startStream() {
        purgeStreams();
        boolean blink = ThreadLocalRandom.current().nextBoolean() && engine.supportsBlink();
        String action = blink ? "BLINK" : "SHAKE_HEAD";
        String prompt = blink ? "请对着镜头眨眨眼" : "请对着镜头左右摇摇头";
        String id = UUID.randomUUID().toString().replace("-", "");
        streams.put(id, new StreamState(id, action, System.currentTimeMillis() + STREAM_TTL_MS));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("sessionId", id);
        data.put("action", action);
        data.put("prompt", prompt);
        data.put("frames", 10);
        data.put("maxFrames", STREAM_MAX_FRAMES);
        data.put("intervalMs", 200);
        data.put("blinkSupported", engine.supportsBlink());
        return data;
    }

    /**
     * 流式送入一帧并立即判定。
     * 返回：{@code done=false, frame=<本帧指标>} 继续送下一帧；
     * {@code done=true, pass, action, reason, detail, frames=[全部逐帧指标]} 结束（通过或失败）。
     */
    public Map<String, Object> streamFrame(String sessionId, byte[] image) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("done", false);
        out.put("pass", false);
        purgeStreams();
        StreamState st = sessionId == null ? null : streams.get(sessionId);
        if (st == null) {
            out.put("done", true);
            out.put("action", "");
            out.put("reason", "活体会话已失效，请重新开始");
            out.put("detail", "session missing or expired");
            out.put("frames", List.of());
            return out;
        }
        synchronized (st) {
            if (st.frames.size() >= STREAM_MAX_FRAMES) {
                return finishStream(st, out, evaluateAnalyzed(st.action, st.frames));
            }
            ActionFrame f;
            try {
                f = engine.analyzeAction(image);
            } catch (Exception e) {
                log.warn("动作活体第 {} 帧分析失败: {}", st.frames.size() + 1, e.getMessage());
                f = ActionFrame.empty(0);
            }
            st.frames.add(f);
            int idx = st.frames.size();
            out.put("frame", frameMap(f));

            // 临时诊断：眨眼动作逐帧记录指标并存帧，定位「睁眼却判成闭眼」的基线过低问题
            if ("BLINK".equals(st.action)) {
                log.info(String.format("BLINK 帧%d yaw=%.3f eyeL=%.3f eyeR=%.3f faces=%d live=%s",
                        idx, f.yaw(), f.eyeOpenLeft(), f.eyeOpenRight(), f.faceCount(),
                        f.liveness() != null && f.liveness().live()));
                try {
                    java.io.File dir = new java.io.File("调试图/blink/" + st.id);
                    if (!dir.exists()) dir.mkdirs();
                    try (java.io.FileOutputStream fo = new java.io.FileOutputStream(
                            new java.io.File(dir, String.format("f%02d.jpg", idx)))) {
                        fo.write(image);
                    }
                } catch (Exception ignored) {
                }
            }

            // 硬性拒绝：与批量判定逐条一致
            String reject = frameRejectReason(f, idx);
            if (reject != null) {
                return finishStream(st, out, result(st.action, false, reject, frameRejectDetail(f, idx), st.frames));
            }
            if ("BLINK".equals(st.action) && (f.eyeOpenLeft() < 0 || f.eyeOpenRight() < 0)) {
                return finishStream(st, out, result(st.action, false,
                        "眼睛区域无法识别，请摘下墨镜、正视镜头重试", "eye roi unavailable", st.frames));
            }

            // 动作一旦成立立即通过，不等固定帧数（用户只需做一次动作）
            if (st.frames.size() >= STREAM_MIN_FRAMES) {
                ActionLivenessResult hit = detectAction(st.action, st.frames);
                if (hit != null) {
                    return finishStream(st, out, hit);
                }
            }
            if (st.frames.size() >= STREAM_MAX_FRAMES) {
                return finishStream(st, out, evaluateAnalyzed(st.action, st.frames));
            }
            return out;
        }
    }

    /**
     * 采集照「正脸」检查（2026-12-31）：动作通过后前端停留约 2 秒抓正脸照，
     * 期间逐帧调用本接口拿 yaw / 睁眼概率 / 静默活体，挑最正、睁眼、真人的一帧当采集照。
     * <p>
     * 无状态单帧分析：不参与动作判定，不签发令牌，也不写任何记录。
     * 返回 {@code face=true} 表示画面里正好一张脸；{@code yaw} 越小越接近正脸。
     */
    public Map<String, Object> checkFront(byte[] image) {
        ActionFrame f;
        try {
            f = engine.analyzeAction(image);
        } catch (Exception e) {
            log.warn("正脸检查分析失败: {}", e.getMessage());
            f = ActionFrame.empty(0);
        }
        Map<String, Object> out = new LinkedHashMap<>(frameMap(f));
        out.put("face", f.hasFace() && f.faceCount() == 1);
        return out;
    }

    /** 结束并清理会话（前端取消/关闭弹层时调用）。 */
    public boolean cancelStream(String sessionId) {
        if (sessionId == null) return false;
        StreamState st = streams.remove(sessionId);
        if (st != null) {
            synchronized (st) {
                st.closed = true;
            }
            return true;
        }
        return false;
    }

    /** 动作是否已完成：完成返回通过结果，未完成返回 null（继续取帧）。 */
    private ActionLivenessResult detectAction(String act, List<ActionFrame> analyzed) {
        if ("BLINK".equals(act)) {
            double[] opens = eyeOpens(analyzed);
            double baseline = percentile(opens, 0.75);
            // 早期帧全闭（用户一上来就闭眼）时基线会暂时偏低，先不拒，等后续睁眼帧把基线抬上来
            if (baseline < EYE_BASELINE_MIN) {
                return null;
            }
            int[] counts = blinkCounts(opens, baseline);
            int closed = counts[0], open = counts[1];
            if (closed >= 1 && open >= 2) {
                return result(act, true, "眨眼动作通过",
                        String.format("closed=%d open=%d baseline=%.3f closedEarly@frame=%d", closed, open, baseline, analyzed.size()),
                        analyzed);
            }
            return null;
        }
        double min = Double.MAX_VALUE, max = -Double.MAX_VALUE;
        for (ActionFrame f : analyzed) {
            min = Math.min(min, f.yaw());
            max = Math.max(max, f.yaw());
        }
        if (max >= YAW_SIDE && min <= -YAW_SIDE && (max - min) >= YAW_SPAN) {
            return result(act, true, "摇头动作通过",
                    String.format("yawMin=%.3f yawMax=%.3f span=%.3f early@frame=%d", min, max, max - min, analyzed.size()),
                    analyzed);
        }
        return null;
    }

    private Map<String, Object> finishStream(StreamState st, Map<String, Object> out, ActionLivenessResult r) {
        st.closed = true;
        streams.remove(st.id, st);
        out.put("done", true);
        out.put("pass", r.pass());
        out.put("action", r.action());
        out.put("reason", r.reason());
        out.put("detail", r.detail());
        out.put("frames", frameMaps(r));
        return out;
    }

    private void purgeStreams() {
        long now = System.currentTimeMillis();
        streams.entrySet().removeIf(e -> {
            StreamState s = e.getValue();
            return now > s.expiresAt || s.closed;
        });
    }

    private static final class StreamState {
        final String id;
        final String action;
        final long expiresAt;
        final List<ActionFrame> frames = new ArrayList<>();
        boolean closed;

        StreamState(String id, String action, long expiresAt) {
            this.id = id;
            this.action = action;
            this.expiresAt = expiresAt;
        }
    }

    // ------------------------------------------------------------------
    // 公共小工具
    // ------------------------------------------------------------------

    /** 单帧硬性拒绝原因：无人脸 / 静默活体不可用 / 静默活体判翻拍；没问题返回 null。 */
    private String frameRejectReason(ActionFrame f, int frameNo) {
        if (!f.hasFace() || f.faceCount() == 0) {
            return "第 " + frameNo + " 帧未检测到人脸，请保持本人与证件同框重试";
        }
        if (f.liveness() == null || !f.liveness().supported()) {
            return "活体服务暂不可用，请稍后重试";
        }
        if (!f.liveness().live()) {
            return switch (String.valueOf(f.liveness().label())) {
                case "PRINT_ATTACK" -> "疑似翻拍纸质照片，请本人现场持证件拍摄";
                case "REPLAY_ATTACK" -> "疑似翻拍手机或屏幕，请本人现场持证件拍摄";
                default -> "活体检测未通过，请本人现场持证件拍摄";
            };
        }
        return null;
    }

    private String frameRejectDetail(ActionFrame f, int frameNo) {
        if (!f.hasFace() || f.faceCount() == 0) return "no face @frame " + frameNo;
        if (f.liveness() == null || !f.liveness().supported()) return "liveness unsupported";
        if (!f.liveness().live()) return "liveness reject @frame " + frameNo;
        return "";
    }

    private static double[] eyeOpens(List<ActionFrame> analyzed) {
        double[] opens = new double[analyzed.size()];
        for (int i = 0; i < analyzed.size(); i++) {
            ActionFrame f = analyzed.get(i);
            opens[i] = Math.min(f.eyeOpenLeft(), f.eyeOpenRight());
        }
        return opens;
    }

    /** @return [closed, open] 计数 */
    private static int[] blinkCounts(double[] opens, double baseline) {
        int closed = 0, open = 0;
        for (double p : opens) {
            if (p <= EYE_CLOSED && p <= baseline - EYE_DROP) {
                closed++;
            } else if (p >= baseline - EYE_RECOVER) {
                open++;
            }
        }
        return new int[]{closed, open};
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

    /** 单帧指标转 Map。 */
    private static Map<String, Object> frameMap(ActionFrame f) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("faceCount", f.faceCount());
        m.put("yaw", Math.round(f.yaw() * 1000d) / 1000d);
        m.put("eyeOpenLeft", f.eyeOpenLeft() < 0 ? null : Math.round(f.eyeOpenLeft() * 1000d) / 1000d);
        m.put("eyeOpenRight", f.eyeOpenRight() < 0 ? null : Math.round(f.eyeOpenRight() * 1000d) / 1000d);
        m.put("live", f.liveness() != null && f.liveness().live());
        m.put("costMs", f.costMs());
        return m;
    }

    /** 把逐帧指标转成前端/留痕可读的 Map 列表。 */
    public static List<Map<String, Object>> frameMaps(ActionLivenessResult r) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ActionFrame f : r.frames()) {
            out.add(frameMap(f));
        }
        return out;
    }
}
