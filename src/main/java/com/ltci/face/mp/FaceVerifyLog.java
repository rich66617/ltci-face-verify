package com.ltci.face.mp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 核验留痕。
 * <p>
 * 人脸核验的结论直接决定待遇发放，事后一定有人来问"这个人哪年哪月哪次核验没通过、为什么"。
 * 所以每次核验都要落一条，<b>无论通过与否</b>。日志文件（logback）会滚动、会被清，
 * 不能当审计凭据，所以单独落 TSV。
 * <p>
 * 三个字段是这套留痕的核心，缺了任何一个都无法回答"这次核验是给谁办的什么业务"：
 * <ul>
 *   <li>{@code scene} —— 场景：ASSESSOR 评估员/巡查员签到 / WORKER 护工上门 / INSURED 生存认证。
 *       评估员和巡查员共用 ASSESSOR，靠 userId 关联人员表区分岗位，不再单开一个场景</li>
 *   <li>{@code bizId} —— 业务单据号：评估单号 / 服务工单号 / 认证批次号。
 *       只记 userId 不记单据，事后无法把核验结果和具体那次服务关联起来</li>
 *   <li>{@code operator} —— 发起核验的人（评估员/护工），参保人自助认证时为 SELF</li>
 * </ul>
 * 正式环境换成 {@code ltci_face_verify_log} 表，并随主库一起做备份与保留期管理。
 */
@Component
public class FaceVerifyLog {

    private static final Logger log = LoggerFactory.getLogger(FaceVerifyLog.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.systemDefault());

    /**
     * 一条核验记录。
     *
     * @param pass       最终结论（比对通过 且 活体通过）
     * @param cosine     余弦相似度，未比对时为 null
     * @param scene      业务场景
     * @param bizId      业务单据号
     * @param reason     不通过的原因（直接给审计和客服看的中文）
     * @param source     采集方式：PHOTO 现场拍照 / VIDEO 视频认证。事后要分开统计通过率，
     *                   视频的误拒率明显高于照片，混在一起看会得出错误结论
     * @param videoHash  视频文件哈希（仅 VIDEO），用来追查"这段视频是不是又传了一次"
     * @param duplicate  是否因重复视频被直接拒绝（没进比对就有结论，所以要单独标出来，
     *                   否则统计通过率时会把它算成"识别失败"，归因就错了）
     */
    public record Entry(String at, String userId, String scene, String bizId, String operator,
                        boolean pass, Double cosine, Double threshold, String livenessLabel,
                        Double liveScore, String qualityWarn, String reason, long costMs,
                        String source, String videoHash, boolean duplicate) {

        /** 兼容老调用方（只有照片核验时的写法）。 */
        public Entry(String at, String userId, String scene, String bizId, String operator,
                     boolean pass, Double cosine, Double threshold, String livenessLabel,
                     Double liveScore, String qualityWarn, String reason, long costMs) {
            this(at, userId, scene, bizId, operator, pass, cosine, threshold, livenessLabel,
                    liveScore, qualityWarn, reason, costMs, "PHOTO", null, false);
        }
    }

    private final Path file;
    /** 内存里留最近 N 条供页面展示，不用于审计（审计读文件）。 */
    private final List<Entry> recent = new ArrayList<>();
    private static final int RECENT_MAX = 200;

    public FaceVerifyLog(@Value("${face.mp.verify-log-file:face-verify-log.tsv}") String file) {
        this.file = Paths.get(file);
    }

    /**
     * 启动时把已有留痕读回内存。
     * <p>
     * 不做这一步，服务一重启页面上的核验记录就全空了，而文件里明明有——
     * 审计问"上周那次核验呢"，现场看到空白会直接怀疑数据丢了。
     * 只读最近 {@link #RECENT_MAX} 条用于展示，完整历史仍以文件为准。
     */
    @jakarta.annotation.PostConstruct
    void load() {
        if (!Files.exists(file)) {
            return;
        }
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            List<Entry> parsed = new ArrayList<>();
            int bad = 0;
            for (String line : lines) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                Entry e = parse(line);
                if (e == null) {
                    bad++;
                } else {
                    parsed.add(e);
                }
            }
            int from = Math.max(0, parsed.size() - RECENT_MAX);
            synchronized (recent) {
                for (int i = parsed.size() - 1; i >= from; i--) {
                    recent.add(parsed.get(i));
                }
            }
            log.info("核验留痕已加载 {} 条（文件共 {} 条{}）", recent.size(), parsed.size(),
                    bad > 0 ? "，跳过 " + bad + " 条损坏记录" : "");
        } catch (IOException e) {
            log.error("核验留痕读取失败，页面记录区将以空列表开始：{}", e.getMessage());
        }
    }

    private static Entry parse(String line) {
        String[] p = line.split("\t", -1);
        if (p.length < 13) {
            return null;
        }
        // 后三列是后加的，老记录没有，按 PHOTO / 无哈希 / 非重复处理
        String source = p.length > 13 && !p[13].isBlank() ? p[13] : "PHOTO";
        String videoHash = p.length > 14 && !"-".equals(p[14]) ? p[14] : null;
        boolean duplicate = p.length > 15 && "DUP".equals(p[15]);
        return new Entry(p[0], p[1], p[2], p[3], p[4], "PASS".equals(p[5]),
                dblOrNull(p[6]), dblOrNull(p[7]), p[8], dblOrNull(p[9]), p[10], p[11], longOrZero(p[12]),
                source, videoHash, duplicate);
    }

    private static Double dblOrNull(String s) {
        if (s == null || s.isBlank() || "-".equals(s)) {
            return null;
        }
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static long longOrZero(String s) {
        try {
            return Long.parseLong(s.trim());
        } catch (Exception e) {
            return 0L;
        }
    }

    public void append(Entry e) {
        synchronized (recent) {
            recent.add(0, e);
            if (recent.size() > RECENT_MAX) {
                recent.remove(recent.size() - 1);
            }
        }
        String line = String.join("\t",
                e.at(),
                safe(e.userId()),
                safe(e.scene()),
                safe(e.bizId()),
                safe(e.operator()),
                e.pass() ? "PASS" : "FAIL",
                e.cosine() == null ? "-" : String.format("%.4f", e.cosine()),
                e.threshold() == null ? "-" : String.format("%.4f", e.threshold()),
                safe(e.livenessLabel()),
                e.liveScore() == null ? "-" : String.format("%.4f", e.liveScore()),
                safe(e.qualityWarn()),
                safe(e.reason()),
                String.valueOf(e.costMs()),
                safe(e.source()),
                safe(e.videoHash()),
                e.duplicate() ? "DUP" : "-") + System.lineSeparator();
        try {
            Path abs = file.toAbsolutePath();
            Path parent = abs.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            if (!Files.exists(abs)) {
                Files.writeString(abs, "# 时间\tuserId\tscene\tbizId\toperator\t结果\tcosine\t阈值\t活体标签\t活体分\t画质告警\t原因\t耗时ms\t采集方式\t视频哈希\t重复"
                        + System.lineSeparator(), StandardCharsets.UTF_8);
            }
            Files.writeString(abs, line, StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException ex) {
            log.error("核验留痕写入失败：{}", ex.getMessage());
        }
    }

    /** 某人的最近记录（倒序）。 */
    public List<Entry> list(String userId, int limit) {
        List<Entry> out = new ArrayList<>();
        synchronized (recent) {
            for (Entry e : recent) {
                if (userId == null || userId.isBlank() || userId.equals(e.userId())) {
                    out.add(e);
                    if (out.size() >= limit) {
                        break;
                    }
                }
            }
        }
        return out;
    }

    /** 已建档总人数无法从这里得到，但可以看核验量。 */
    public int size() {
        synchronized (recent) {
            return recent.size();
        }
    }

    public static String now() {
        return TS.format(Instant.now());
    }

    private static String safe(String s) {
        return (s == null || s.isBlank()) ? "-" : s.replace('\t', ' ').replace('\n', ' ').trim();
    }
}
