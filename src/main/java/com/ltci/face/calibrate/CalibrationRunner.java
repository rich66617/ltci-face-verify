package com.ltci.face.calibrate;

import com.ltci.face.engine.FaceEngine;
import com.ltci.face.engine.model.FaceAnalysis;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * 阈值校准工具：用自己的真实照片算出适合本场景的比对阈值。
 * <p>
 * 用法（不启动 Web 服务）：
 * <pre>
 * java -jar ltci-face-demo.jar --calibrate.enabled=true \
 *      --calibrate.genuine-dir=校准样本 --spring.main.web-application-type=none
 * </pre>
 * 目录约定：
 * <pre>
 * 校准样本/
 *   张三/  a.jpg b.jpg c.jpg     ← 同一个人的多张照片，两两配对算「同人分数」
 *   李四/  d.jpg e.jpg
 *   王五/  f.jpg
 * </pre>
 * 不同人目录之间两两配对算「异人分数」。照片越多越准，建议每人 5~10 张、覆盖不同光线与角度。
 * <p>
 * 输出：按 FAR 目标选阈值，同时给出该阈值下的 FRR，并写出 CSV 与报告。
 */
@Component
@ConditionalOnProperty(name = "calibrate.enabled", havingValue = "true")
public class CalibrationRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(CalibrationRunner.class);

    private static final List<String> EXT = Arrays.asList(".jpg", ".jpeg", ".png", ".bmp", ".webp");

    private final FaceEngine engine;
    private final String genuineDir;
    private final String outDir;
    private final double targetFar;
    private final int maxPairsPerPerson;
    private final double currentThreshold;

    public CalibrationRunner(FaceEngine engine,
                             @Value("${calibrate.genuine-dir:校准样本}") String genuineDir,
                             @Value("${calibrate.out-dir:校准报告}") String outDir,
                             @Value("${calibrate.target-far:0.001}") double targetFar,
                             @Value("${calibrate.max-pairs-per-person:300}") int maxPairsPerPerson,
                             @Value("${face.match-threshold:0.363}") double currentThreshold) {
        this.engine = engine;
        this.genuineDir = genuineDir;
        this.outDir = outDir;
        this.targetFar = targetFar;
        this.maxPairsPerPerson = maxPairsPerPerson;
        this.currentThreshold = currentThreshold;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        if (!engine.isReady()) {
            System.out.println("[失败] 人脸引擎未就绪，请检查模型文件");
            return;
        }

        long t0 = System.currentTimeMillis();
        Map<String, List<Path>> persons = collectPersons(Paths.get(genuineDir));
        long multiPhoto = persons.values().stream().filter(v -> v.size() >= 2).count();
        if (persons.size() < 2 || multiPhoto < 1) {
            System.out.println("[失败] 至少需要 2 个人，且其中至少 1 人有 2 张以上照片。当前: "
                    + persons.size() + " 人，其中多人照片的 " + multiPhoto + " 人");
            printLayoutHint();
            return;
        }

        System.out.println("读取样本: " + persons.size() + " 人, " + persons.values().stream().mapToInt(List::size).sum() + " 张");
        Map<Path, float[]> embeddings = new LinkedHashMap<>();
        Map<Path, Boolean> liveMap = new LinkedHashMap<>();
        int failed = 0;
        for (Map.Entry<String, List<Path>> e : persons.entrySet()) {
            for (Path p : e.getValue()) {
                try {
                    FaceAnalysis a = engine.analyze(Files.readAllBytes(p));
                    if (!a.hasFace()) {
                        failed++;
                        continue;
                    }
                    embeddings.put(p, a.embedding());
                    liveMap.put(p, a.liveness() != null && a.liveness().live());
                } catch (Exception ex) {
                    failed++;
                    log.debug("读取失败 {}", p, ex);
                }
            }
        }
        System.out.println("有效人脸: " + embeddings.size() + " 张" + (failed > 0 ? "，跳过 " + failed + " 张（无人脸或读取失败）" : ""));

        List<Double> genuine = new ArrayList<>();
        List<Double> impostor = new ArrayList<>();
        buildPairs(persons, embeddings, genuine, impostor);

        if (genuine.isEmpty() || impostor.isEmpty()) {
            System.out.println("[失败] 有效配对不足：同人 " + genuine.size() + " 对，异人 " + impostor.size() + " 对");
            printLayoutHint();
            return;
        }

        Result r = analyse(genuine, impostor, targetFar);
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        Path dir = Paths.get(outDir, stamp);
        Files.createDirectories(dir);
        writePairs(dir.resolve("pairs.csv"), genuine, impostor);
        writeRoc(dir.resolve("roc.csv"), r);
        writeReport(dir.resolve("report.md"), persons, embeddings, liveMap, genuine, impostor, r);

        printSummary(persons, embeddings, liveMap, genuine, impostor, r, dir, System.currentTimeMillis() - t0);
    }

    /** 收集人员 → 图片列表。有子目录按子目录分人，没有则按文件名前缀分（仅便于快速自测）。 */
    private Map<String, List<Path>> collectPersons(Path root) throws IOException {
        Map<String, List<Path>> persons = new TreeMap<>();
        if (!Files.isDirectory(root)) {
            return persons;
        }
        List<Path> subDirs;
        try (Stream<Path> s = Files.list(root)) {
            subDirs = s.filter(Files::isDirectory).sorted().toList();
        }
        if (!subDirs.isEmpty()) {
            for (Path d : subDirs) {
                List<Path> imgs = listImages(d);
                // 单人只有 1 张照片时不产生同人配对，但仍可参与异人配对，所以不丢弃
                if (!imgs.isEmpty()) {
                    persons.put(d.getFileName().toString(), imgs);
                }
            }
            return persons;
        }
        // 没有子目录：按文件名第一个 '-' 之前的部分当人名，只适合快速自测
        Map<String, List<Path>> byPrefix = new TreeMap<>();
        for (Path p : listImages(root)) {
            String name = p.getFileName().toString();
            int dot = name.lastIndexOf('.');
            String base = dot > 0 ? name.substring(0, dot) : name;
            int dash = base.indexOf('-');
            String person = dash > 0 ? base.substring(0, dash) : base;
            byPrefix.computeIfAbsent(person, k -> new ArrayList<>()).add(p);
        }
        persons.putAll(byPrefix);
        if (!persons.isEmpty()) {
            System.out.println("[提示] 样本目录无子目录，已按文件名前缀分人，仅供快速自测；正式校准请每人一个子目录");
        }
        return persons;
    }

    private List<Path> listImages(Path dir) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(Files::isRegularFile)
                    .filter(p -> EXT.contains(suffix(p)))
                    .sorted()
                    .toList();
        }
    }

    private String suffix(Path p) {
        String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
        int i = n.lastIndexOf('.');
        return i < 0 ? "" : n.substring(i);
    }

    private void buildPairs(Map<String, List<Path>> persons,
                            Map<Path, float[]> embeddings,
                            List<Double> genuine,
                            List<Double> impostor) {
        // 同人：同一人内部的组合
        for (List<Path> imgs : persons.values()) {
            List<Path> ok = imgs.stream().filter(embeddings::containsKey).toList();
            int count = 0;
            outer:
            for (int i = 0; i < ok.size(); i++) {
                for (int j = i + 1; j < ok.size(); j++) {
                    genuine.add((double) engine.cosine(embeddings.get(ok.get(i)), embeddings.get(ok.get(j))));
                    if (++count >= maxPairsPerPerson) {
                        break outer;
                    }
                }
            }
        }
        // 异人：不同人之间抽样组合，控制规模
        List<String> names = new ArrayList<>(persons.keySet());
        for (int a = 0; a < names.size(); a++) {
            for (int b = a + 1; b < names.size(); b++) {
                List<Path> pa = persons.get(names.get(a)).stream().filter(embeddings::containsKey).toList();
                List<Path> pb = persons.get(names.get(b)).stream().filter(embeddings::containsKey).toList();
                int count = 0;
                outer:
                for (Path x : pa) {
                    for (Path y : pb) {
                        impostor.add((double) engine.cosine(embeddings.get(x), embeddings.get(y)));
                        if (++count >= maxPairsPerPerson) {
                            break outer;
                        }
                    }
                }
            }
        }
    }

    /** 按 FAR 目标选阈值，并给出完整 ROC 点。 */
    private Result analyse(List<Double> genuine, List<Double> impostor, double targetFar) {
        List<Double> g = new ArrayList<>(genuine);
        List<Double> im = new ArrayList<>(impostor);
        g.sort(Comparator.naturalOrder());
        im.sort(Comparator.naturalOrder());

        TreeMap<Double, double[]> roc = new TreeMap<>();
        List<Double> candidates = new ArrayList<>();
        candidates.addAll(g);
        candidates.addAll(im);
        candidates.sort(Comparator.naturalOrder());

        for (double t : candidates) {
            if (!roc.containsKey(t)) {
                roc.put(t, new double[]{far(t, im), frr(t, g)});
            }
        }

        // 边界值：FAR 不超过目标的最小候选阈值
        double boundary = Double.NaN;
        for (Map.Entry<Double, double[]> e : roc.entrySet()) {
            if (e.getValue()[0] <= targetFar) {
                boundary = e.getKey();
                break;
            }
        }
        if (Double.isNaN(boundary)) {
            // 样本太少，目标 FAR 根本达不到（例如异人对数不足 1000），退化为最保守的取值
            boundary = roc.lastKey();
        }

        // 推荐值不直接取边界（边界正好落在某个真实分数上，一个人稍微变化就会误判），
        // 而是取「最高的异人分数」与边界的中点，留出裕量
        double maxImpAbove = Double.NEGATIVE_INFINITY;
        for (double s : im) {
            if (s < boundary && s > maxImpAbove) {
                maxImpAbove = s;
            }
        }
        double recommended = Double.isInfinite(maxImpAbove) ? boundary : (maxImpAbove + boundary) / 2;
        recommended = Math.round(recommended * 1000d) / 1000d;

        double far = far(recommended, im);
        double frr = frr(recommended, g);
        double accuracy = (g.size() * (1 - frr) + im.size() * (1 - far)) / (g.size() + im.size());

        // EER：FAR 与 FRR 最接近的点
        double eer = 1;
        double eerThreshold = 0;
        for (Map.Entry<Double, double[]> e : roc.entrySet()) {
            double gap = Math.abs(e.getValue()[0] - e.getValue()[1]);
            if (gap < eer) {
                eer = gap;
                eerThreshold = e.getKey();
            }
        }

        double meanG = g.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        double meanI = im.stream().mapToDouble(Double::doubleValue).average().orElse(0);

        return new Result(recommended, far, frr, accuracy, eerThreshold, eer,
                meanG, min(g), max(g), meanI, min(im), max(im), roc, g.size(), im.size());
    }

    private double far(double t, List<Double> impostor) {
        if (impostor.isEmpty()) {
            return 0;
        }
        int fp = 0;
        for (double s : impostor) {
            if (s >= t) {
                fp++;
            }
        }
        return (double) fp / impostor.size();
    }

    private double frr(double t, List<Double> genuine) {
        if (genuine.isEmpty()) {
            return 0;
        }
        int fn = 0;
        for (double s : genuine) {
            if (s < t) {
                fn++;
            }
        }
        return (double) fn / genuine.size();
    }

    private double min(List<Double> v) {
        return v.isEmpty() ? 0 : v.get(0);
    }

    private double max(List<Double> v) {
        return v.isEmpty() ? 0 : v.get(v.size() - 1);
    }

    private void printSummary(Map<String, List<Path>> persons, Map<Path, float[]> embeddings,
                              Map<Path, Boolean> liveMap, List<Double> genuine, List<Double> impostor,
                              Result r, Path dir, long costMs) {
        System.out.println();
        System.out.println("========== 校准结果 ==========");
        System.out.printf("样本: %d 人 / %d 张有效人脸, 同人 %d 对, 异人 %d 对, 耗时 %.1fs%n",
                persons.size(), embeddings.size(), genuine.size(), impostor.size(), costMs / 1000.0);
        System.out.printf("同人相似度: 均值 %.4f, 范围 [%.4f, %.4f]%n", r.meanGenuine, r.minGenuine, r.maxGenuine);
        System.out.printf("异人相似度: 均值 %.4f, 范围 [%.4f, %.4f]%n", r.meanImpostor, r.minImpostor, r.maxImpostor);
        System.out.println();
        System.out.printf("目标 FAR <= %.4f  ->  推荐阈值 %.4f%n", targetFar, r.threshold);
        System.out.printf("   该阈值下 FAR=%.4f  FRR=%.4f  准确率=%.4f%n", r.far, r.frr, r.accuracy);
        System.out.printf("   EER=%.4f（阈值 %.4f）%n", r.eer, r.eerThreshold);
        long needed = Math.round(1 / targetFar);
        if (impostor.size() < needed) {
            System.out.printf("   [警告] 异人仅 %d 对，FAR 最小分辨率约 %.3f，撑不起 FAR=%.4f 的结论；"
                    + "要下这个结论至少需要 %d 对异人（约 30 人 × 7 张）%n",
                    impostor.size(), 1.0 / impostor.size(), targetFar, needed);
        }
        System.out.printf("   当前配置阈值 %.3f 与之相差 %+.4f%n", currentThreshold, r.threshold - currentThreshold);
        long liveCount = liveMap.values().stream().filter(Boolean::booleanValue).count();
        if (!liveMap.isEmpty()) {
            System.out.printf("活体: %d/%d 张通过（这些样本都是真人照片，未通过说明活体阈值偏严或照片质量不足）%n",
                    liveCount, liveMap.size());
        }
        System.out.println();
        System.out.println("建议写入 application.yml：");
        System.out.printf("  face:%n    match-threshold: %.3f%n", r.threshold);
        System.out.println();
        System.out.println("详细报告: " + dir.toAbsolutePath());
        System.out.println("==============================");
    }

    private void printLayoutHint() {
        System.out.println();
        System.out.println("请按下面的目录结构放照片后重试：");
        System.out.println("  校准样本/");
        System.out.println("    张三/  1.jpg 2.jpg 3.jpg");
        System.out.println("    李四/  1.jpg 2.jpg 3.jpg");
        System.out.println("    王五/  1.jpg 2.jpg 3.jpg");
        System.out.println("每人 5~10 张，覆盖不同光线/角度/是否戴帽，效果最好。");
    }

    private void writePairs(Path file, List<Double> genuine, List<Double> impostor) throws IOException {
        StringBuilder sb = new StringBuilder("type,cosine\n");
        for (double v : genuine) {
            sb.append("genuine,").append(String.format(Locale.ROOT, "%.6f", v)).append('\n');
        }
        for (double v : impostor) {
            sb.append("impostor,").append(String.format(Locale.ROOT, "%.6f", v)).append('\n');
        }
        Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
    }

    private void writeRoc(Path file, Result r) throws IOException {
        StringBuilder sb = new StringBuilder("threshold,far,frr\n");
        for (Map.Entry<Double, double[]> e : r.roc.entrySet()) {
            sb.append(String.format(Locale.ROOT, "%.6f,%.6f,%.6f%n", e.getKey(), e.getValue()[0], e.getValue()[1]));
        }
        Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
    }

    private void writeReport(Path file, Map<String, List<Path>> persons, Map<Path, float[]> embeddings,
                             Map<Path, Boolean> liveMap, List<Double> genuine, List<Double> impostor,
                             Result r) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("# 人脸比对阈值校准报告\n\n");
        sb.append("生成时间: ").append(LocalDateTime.now()).append("\n\n");
        sb.append("## 样本\n\n");
        sb.append("| 人员 | 提交张数 | 有效人脸 |\n|---|---|---|\n");
        for (Map.Entry<String, List<Path>> e : persons.entrySet()) {
            long ok = e.getValue().stream().filter(embeddings::containsKey).count();
            sb.append("| ").append(e.getKey()).append(" | ").append(e.getValue().size())
                    .append(" | ").append(ok).append(" |\n");
        }
        sb.append("\n同人配对 ").append(genuine.size()).append(" 对，异人配对 ").append(impostor.size()).append(" 对。\n\n");

        sb.append("## 分布\n\n");
        sb.append(String.format(Locale.ROOT, "| 指标 | 均值 | 最小值 | 最大值 |%n|---|---|---|---|%n"));
        sb.append(String.format(Locale.ROOT, "| 同人 | %.4f | %.4f | %.4f |%n", r.meanGenuine, r.minGenuine, r.maxGenuine));
        sb.append(String.format(Locale.ROOT, "| 异人 | %.4f | %.4f | %.4f |%n", r.meanImpostor, r.minImpostor, r.maxImpostor));

        sb.append("\n## 结论\n\n");
        sb.append(String.format(Locale.ROOT, "- 目标 FAR ≤ %.4f，推荐阈值 **%.3f**%n", targetFar, r.threshold));
        sb.append(String.format(Locale.ROOT, "- 该阈值下 FAR = %.4f，FRR = %.4f，准确率 = %.4f%n", r.far, r.frr, r.accuracy));
        sb.append(String.format(Locale.ROOT, "- EER = %.4f（阈值 %.3f）%n", r.eer, r.eerThreshold));
        long needed = Math.round(1 / targetFar);
        if (r.impostorCount < needed) {
            sb.append(String.format(Locale.ROOT,
                    "- **样本不足**：异人 %d 对，FAR 最小分辨率约 %.3f，不足以支撑 FAR=%.4f 的结论（需 %d 对）%n",
                    r.impostorCount, 1.0 / r.impostorCount, targetFar, needed));
        }
        sb.append(String.format(Locale.ROOT, "- 当前配置阈值 %.3f%n", currentThreshold));
        long liveCount = liveMap.values().stream().filter(Boolean::booleanValue).count();
        if (!liveMap.isEmpty()) {
            sb.append("- 活体通过 ").append(liveCount).append("/").append(liveMap.size()).append(" 张\n");
        }
        sb.append("\n> 说明：样本量越大结论越可靠。低于 20 人 / 100 对时，结果只能作为参考，不能写进验收材料。\n");
        Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
    }

    /** 校准计算结果。 */
    private record Result(double threshold, double far, double frr, double accuracy,
                          double eerThreshold, double eer,
                          double meanGenuine, double minGenuine, double maxGenuine,
                          double meanImpostor, double minImpostor, double maxImpostor,
                          TreeMap<Double, double[]> roc, int genuineCount, int impostorCount) {
    }
}
