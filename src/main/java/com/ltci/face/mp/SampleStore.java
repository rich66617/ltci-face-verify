package com.ltci.face.mp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 校准样本存档（<b>采集期工具，上线必须关闭</b>）。
 * <p>
 * 建档只存特征向量，但阈值校准必须拿原图重跑——目标 FAR 反推阈值时要反复调相似度计算，
 * 只有特征没有原图就没法重算，也没法核对"这张到底是不是拍糊了"。
 * <p>
 * 所以采集阶段把原图另存一份到 {@code 校准样本/{编号}/{姿态}.jpg}，
 * 目录结构直接对齐 {@code CalibrationRunner} 的读取约定，跑校准不用再手工整理。
 * <p>
 * <b>合规提醒</b>：这是真实人脸照片，属于敏感个人信息。仅限内部采集期使用，
 * 采集完成或上线前必须删除（{@link #purge()}），且该目录已在 .gitignore 中。
 */
@Component
public class SampleStore {

    private static final Logger log = LoggerFactory.getLogger(SampleStore.class);

    /**
     * 采集姿态。现在每人只采一张正脸 —— 库里一人只有一份特征，多拍只会覆盖，
     * 留着多姿态只会让采集进度永远显示"没拍完"。
     * <p>
     * 历史目录里可能还有 side/glasses 等旧文件，{@link #progress()} 会把它们算进 files，
     * 不影响新采集。
     */
    public static final List<String> POSES = List.of("front");

    private final boolean enabled;
    private final Path dir;
    /**
     * 同名是否保留多张。建档页走覆盖语义（重拍替换答案），校准采集页走追加语义
     * （一个人要 5~10 张不同光线角度，覆盖掉就白拍了）。
     */
    private final boolean keepAll;

    public SampleStore(@Value("${face.mp.sample-dir:}") String dir,
                       @Value("${face.mp.sample-keep-all:false}") boolean keepAll) {
        this.enabled = dir != null && !dir.isBlank();
        this.dir = this.enabled ? Paths.get(dir) : null;
        this.keepAll = keepAll;
        if (this.enabled) {
            log.warn("校准样本存档已开启，真实人脸原图会落到 {}（同名追加={}）—— 仅限采集期使用，上线前必须置空 face.mp.sample-dir",
                    this.dir.toAbsolutePath(), keepAll);
        }
    }

    public boolean enabled() {
        return enabled;
    }

    /**
     * 保存一张样本原图。
     *
     * @param userId 编号（P01 / 真实 userId）
     * @param pose   姿态，非法值归到 other，避免路径穿越
     * @param bytes  原始文件字节
     * @return 保存后的相对路径，未开启或失败返回 null
     */
    public String save(String userId, String pose, byte[] bytes, String originalName) {
        return save(userId, pose, bytes, originalName, !keepAll);
    }

    /**
     * 保存一张样本原图。
     *
     * @param overwrite true = 同名覆盖（建档重拍替换）；false = 同姿态追加，落成 front2.jpg、front3.jpg
     */
    public String save(String userId, String pose, byte[] bytes, String originalName, boolean overwrite) {
        if (!enabled || bytes == null || bytes.length == 0) {
            return null;
        }
        try {
            String safeUser = safeSegment(userId, "UNKNOWN");
            String safePose = POSES.contains(pose) ? pose : "other";
            Path userDir = dir.resolve(safeUser);
            Files.createDirectories(userDir);
            String ext = extOf(originalName);
            Path target;
            if (overwrite) {
                // 建档场景：同一姿态重拍就该替换，否则校准会重复计入同一个人的同一角度
                target = userDir.resolve(safePose + ext);
            } else {
                // 校准采集场景：每人要多张不同光线/角度，同名不能互相覆盖
                target = nextFree(userDir, safePose, ext);
            }
            Files.write(target, bytes);
            return dir.relativize(target).toString().replace('\\', '/');
        } catch (IOException e) {
            log.error("校准样本保存失败 uid={} pose={}：{}", userId, pose, e.getMessage());
            return null;
        }
    }

    /** 该编号下已存的原图张数，采集页用来提示「已拍几张、还差几张」。 */
    public long count(String userId) {
        if (!enabled) {
            return 0;
        }
        Path userDir = dir.resolve(safeSegment(userId, "UNKNOWN"));
        if (!Files.isDirectory(userDir)) {
            return 0;
        }
        try (Stream<Path> fs = Files.list(userDir)) {
            return fs.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().matches(".*\\.(?i)(jpg|jpeg|png|webp|bmp)$"))
                    .count();
        } catch (IOException e) {
            return 0;
        }
    }

    /** front.jpg 占了就找 front2.jpg、front3.jpg…… 避开已存在的文件名，绝不覆盖。 */
    private static Path nextFree(Path userDir, String pose, String ext) {
        Path first = userDir.resolve(pose + ext);
        if (!Files.exists(first)) {
            return first;
        }
        for (int i = 2; i < 1000; i++) {
            Path p = userDir.resolve(pose + i + ext);
            if (!Files.exists(p)) {
                return p;
            }
        }
        return userDir.resolve(pose + "_" + System.currentTimeMillis() + ext);
    }

    /** 采集进度：每人已拍几种姿态。页面据此提示"还差谁、还差哪个角度"。 */
    public Map<String, Object> progress() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", enabled);
        if (!enabled) {
            out.put("hint", "未开启样本存档（face.mp.sample-dir 为空），原图不会落盘");
            return out;
        }
        List<Map<String, Object>> people = new ArrayList<>();
        try (Stream<Path> dirs = Files.list(dir)) {
            dirs.filter(Files::isDirectory).sorted().forEach(d -> {
                List<String> poses = new ArrayList<>();
                long files = 0;
                try (Stream<Path> fs = Files.list(d)) {
                    List<Path> list = fs.filter(Files::isRegularFile).toList();
                    // 目录里所有图片都算（历史测试可能放的是 obama.jpg 这类非规范命名，
                    // 校准工具照样会读，只统计规范命名会显示成 0 张，反而误导）
                    files = list.stream()
                            .filter(p -> p.getFileName().toString().matches(".*\\.(?i)(jpg|jpeg|png|webp|bmp)$"))
                            .count();
                    list.stream()
                            .map(p -> p.getFileName().toString().replaceAll("\\.[^.]+$", ""))
                            .filter(POSES::contains)
                            .sorted((a, b) -> POSES.indexOf(a) - POSES.indexOf(b))
                            .forEach(poses::add);
                } catch (IOException ignored) {
                    // 单个目录读失败不影响其他人
                }
                Map<String, Object> one = new LinkedHashMap<>();
                one.put("id", d.getFileName().toString());
                one.put("count", poses.size());
                one.put("files", files);
                one.put("poses", poses);
                one.put("missing", POSES.stream().filter(p -> !poses.contains(p)).toList());
                people.add(one);
            });
        } catch (IOException e) {
            out.put("error", e.getMessage());
        }
        out.put("dir", dir.toAbsolutePath().toString());
        out.put("people", people);
        out.put("peopleCount", people.size());
        out.put("posesRequired", POSES);
        return out;
    }

    /** 删除全部样本图。上线前调用一次，或手工删目录。 */
    public int purge() {
        if (!enabled || !Files.exists(dir)) {
            return 0;
        }
        int n = 0;
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted((a, b) -> b.getNameCount() - a.getNameCount()).toList()) {
                if (!p.equals(dir) && Files.deleteIfExists(p)) {
                    n++;
                }
            }
        } catch (IOException e) {
            log.error("样本清理失败：{}", e.getMessage());
        }
        log.warn("已删除 {} 个样本文件（{}）", n, dir.toAbsolutePath());
        return n;
    }

    private static String safeSegment(String s, String dft) {
        if (s == null || s.isBlank()) {
            return dft;
        }
        // 留中文、字母数字和 . _ -；/ \ : * ? 等一律剔掉，杜绝 ../ 之类的路径穿越
        String v = s.trim().replaceAll("[^\\u4e00-\\u9fa5A-Za-z0-9._-]", "_");
        return v.isBlank() ? dft : v;
    }

    private static String extOf(String name) {
        if (name == null) {
            return ".jpg";
        }
        String n = name.toLowerCase();
        for (String e : new String[]{".jpg", ".jpeg", ".png", ".webp", ".bmp"}) {
            if (n.endsWith(e)) {
                return e;
            }
        }
        return ".jpg";
    }
}
