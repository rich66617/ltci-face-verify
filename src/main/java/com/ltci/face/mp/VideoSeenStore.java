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
import java.util.ArrayList;
import java.util.List;

/**
 * 视频去重台账。
 * <p>
 * <b>为什么必须有这张表：</b>参保人是"每月认证一次"，骗保最省事的办法不是伪造人脸，
 * 而是<b>把上个月那段视频再传一次</b> —— 同一段画面、同一个人、活体分也很高，
 * 任何单帧活体模型都判成真人。逐帧比对也拦不住，因为画面里确实是本人。
 * 能拦住的只有"这段视频我们见过"。
 * <p>
 * 两层判定：
 * <ul>
 *   <li>同一 userId + 文件哈希相同 → 原样重传，直接拒</li>
 *   <li>同一 userId + 画面哈希汉明距离 ≤ 5 → 重新编码/裁剪后重传，直接拒</li>
 *   <li>不同 userId + 画面哈希相同 → 不拒，只标记。可能是同一个人换了编号，也可能是代拍团伙，
 *       这种事交给人去看，不要让算法下结论</li>
 * </ul>
 * <b>不存视频本身</b>，只存 16 位哈希：既满足去重，又不额外增加一份人脸视频的存储责任。
 * <p>
 * 正式环境换 {@code ltci_face_video_seen} 表，并按 userId + 月份分区（参保人一年 12 次，量会累积）。
 */
@Component
public class VideoSeenStore {

    private static final Logger log = LoggerFactory.getLogger(VideoSeenStore.class);

    /** 画面哈希的汉明距离门槛。≥6 bit 差异一般是换了场景或换了人，≤5 视为同一段画面。 */
    private static final int DUP_HAMMING = 5;

    /**
     * @param pass 那次核验的结论。留着的意义：被拒的视频也记，防止"换个编号再传一次"
     */
    public record Seen(String at, String userId, String scene, String bizId,
                       String videoHash, String frameHash, double durationSec, boolean pass) {
    }

    private final Path file;
    private final List<Seen> seen = new ArrayList<>();

    public VideoSeenStore(@Value("${face.mp.video-seen-file:face-video-seen.tsv}") String file) {
        this.file = Paths.get(file);
    }

    @jakarta.annotation.PostConstruct
    void load() {
        if (!Files.exists(file)) {
            return;
        }
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            synchronized (seen) {
                for (String line : lines) {
                    if (line.isBlank() || line.startsWith("#")) {
                        continue;
                    }
                    String[] p = line.split("\t", -1);
                    if (p.length < 8) {
                        continue;
                    }
                    seen.add(new Seen(p[0], p[1], p[2], p[3], p[4], p[5],
                            dbl(p[6]), "PASS".equals(p[7])));
                }
            }
            log.info("视频去重台账已加载 {} 条", seen.size());
        } catch (IOException e) {
            log.error("视频去重台账读取失败，本次启动按空台账处理：{}", e.getMessage());
        }
    }

    /**
     * 查是否重复。
     *
     * @param videoHash 文件哈希，可为 null
     * @param frameHash 画面哈希，可为 null
     * @return 命中的历史记录；没命中返回 null
     */
    public Seen find(String userId, String videoHash, String frameHash) {
        synchronized (seen) {
            for (Seen s : seen) {
                if (!userId.equals(s.userId())) {
                    continue;
                }
                if (videoHash != null && videoHash.equals(s.videoHash())) {
                    return s;
                }
                if (frameHash != null && FrameHash.hamming(frameHash, s.frameHash()) <= DUP_HAMMING) {
                    return s;
                }
            }
        }
        return null;
    }

    /** 同一个画面出现在别人名下。不拒，只提示。 */
    public Seen findOtherUser(String userId, String frameHash) {
        if (frameHash == null) {
            return null;
        }
        synchronized (seen) {
            for (Seen s : seen) {
                if (!userId.equals(s.userId())
                        && FrameHash.hamming(frameHash, s.frameHash()) <= DUP_HAMMING) {
                    return s;
                }
            }
        }
        return null;
    }

    public void record(Seen e) {
        synchronized (seen) {
            seen.add(e);
        }
        String line = String.join("\t",
                e.at(), safe(e.userId()), safe(e.scene()), safe(e.bizId()),
                safe(e.videoHash()), safe(e.frameHash()),
                String.format("%.1f", e.durationSec()),
                e.pass() ? "PASS" : "FAIL") + System.lineSeparator();
        try {
            Path abs = file.toAbsolutePath();
            Path parent = abs.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            if (!Files.exists(abs)) {
                Files.writeString(abs, "# 时间\tuserId\tscene\tbizId\t视频哈希\t画面哈希\t时长秒\t结果"
                        + System.lineSeparator(), StandardCharsets.UTF_8);
            }
            Files.writeString(abs, line, StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException ex) {
            log.error("视频去重台账写入失败：{}", ex.getMessage());
        }
    }

    public int size() {
        synchronized (seen) {
            return seen.size();
        }
    }

    private static double dbl(String s) {
        try {
            return Double.parseDouble(s);
        } catch (Exception e) {
            return 0;
        }
    }

    private static String safe(String s) {
        return (s == null || s.isBlank()) ? "-" : s.replace('\t', ' ').replace('\n', ' ').trim();
    }
}
