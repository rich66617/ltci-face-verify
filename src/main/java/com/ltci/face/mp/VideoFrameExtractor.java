package com.ltci.face.mp;

import org.jcodec.api.awt.AWTFrameGrab;
import org.jcodec.common.io.NIOUtils;
import org.jcodec.common.io.SeekableByteChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 视频抽帧。核验链路里唯一需要"读懂视频"的地方。
 * <p>
 * <b>为什么不用 OpenCV 的 VideoCapture：</b>本项目用的 openpnp opencv 包在编译时裁掉了 videoio，
 * jar 里的 native 库连 avcodec 符号都没有，一调用就 UnsatisfiedLinkError（和 dnn 模块同一个坑）。
 * 所以视频解码只能走外部工具或纯 Java 解码器。
 * <p>
 * <b>两个后端，各有取舍：</b>
 * <ul>
 *   <li><b>ffmpeg（首选，装了就用）</b>——兼容所有编码，H.265、各种手机厂商的私有封装都能解。
 *       代价是部署机多一个依赖。配置 {@code face.video.ffmpeg} 指定路径，或放进 {@code tools/ffmpeg/bin/}。</li>
 *   <li><b>jcodec（内置兜底，纯 Java）</b>——不装任何东西就能跑，但只认 H.264。
 *       微信小程序、iPhone、主流安卓录出来的 mp4 基本都是 H.264，所以日常够用；
 *       碰到 H.265 会明确报"编码不支持"，而不是静默失败。</li>
 * </ul>
 * 两个后端产出的帧格式一致（JPEG 字节），上层不感知用的是哪一个。
 * <p>
 * <b>不留原视频：</b>临时文件用完即删。视频里是真人，属于敏感个人信息，
 * 留下来就是多一份泄露面，审计要的只是"当时画面经过什么判定"，不是视频本身。
 */
@Component
public class VideoFrameExtractor {

    private static final Logger log = LoggerFactory.getLogger(VideoFrameExtractor.class);

    /**
     * jcodec 顺序解码的时长上限（秒）。生存认证录 1 分钟，而 jcodec 是纯 Java 逐帧解，
     * 1 分钟 720p 要解 1500 帧，单请求会拖到分钟级直至前端超时。超过这个时长且没装 ffmpeg，
     * 直接给明确提示，不让人白等。装了 ffmpeg 就完全不受此限制。
     */
    private static final double JCODEC_MAX_DURATION = 30;

    /** 抽帧失败，message 直接给用户看。 */
    public static class VideoException extends RuntimeException {
        public VideoException(String message) {
            super(message);
        }
    }

    /**
     * @param frames      抽出来的帧（JPEG 字节），按时间顺序
     * @param durationSec 视频时长，识别不出时为 0
     * @param width       原始宽度，未知为 0
     * @param height      原始高度，未知为 0
     * @param codec       编码名，未知为 unknown
     * @param backend     ffmpeg / jcodec，写进日志排查用
     */
    public record ExtractResult(List<byte[]> frames, double durationSec, int width, int height,
                                String codec, String backend) {
    }

    private final String ffmpegPath;
    private final int maxFrames;
    private final int maxSide;
    private final double minDuration;
    private final double maxDuration;
    private final long maxBytes;

    /** 解析到的 ffmpeg 可执行文件；null 表示不可用，走 jcodec。 */
    private String ffmpeg;

    public VideoFrameExtractor(@Value("${face.video.ffmpeg:}") String ffmpegPath,
                               @Value("${face.video.max-frames:8}") int maxFrames,
                               @Value("${face.video.max-side:1280}") int maxSide,
                               @Value("${face.video.min-duration:1.0}") double minDuration,
                               @Value("${face.video.max-duration:15}") double maxDuration,
                               @Value("${face.video.max-bytes:41943040}") long maxBytes) {
        this.ffmpegPath = ffmpegPath;
        this.maxFrames = Math.max(1, maxFrames);
        this.maxSide = maxSide;
        this.minDuration = minDuration;
        this.maxDuration = maxDuration;
        this.maxBytes = maxBytes;
    }

    @jakarta.annotation.PostConstruct
    void init() {
        ffmpeg = locateFfmpeg();
        if (ffmpeg != null) {
            log.info("视频抽帧后端：ffmpeg（{}），兼容全部编码", ffmpeg);
        } else {
            log.info("视频抽帧后端：jcodec（内置，仅 H.264）。要支持 H.265 请安装 ffmpeg 并配置 face.video.ffmpeg");
        }
    }

    public long maxBytes() {
        return maxBytes;
    }

    public boolean available() {
        return true; // jcodec 内置，永远可用；ffmpeg 只是升级项
    }

    public String backend() {
        return ffmpeg == null ? "jcodec" : "ffmpeg";
    }

    /**
     * 上传文件的粗略校验：不信任扩展名，只认文件头。
     * <p>
     * 手机上传时 {@code contentType} 经常是 {@code application/octet-stream} 或者干脆为空，
     * 靠它判断会把正常视频挡掉；反过来，把一张 jpg 改名成 mp4 传上来，也得在这里挡住，
     * 否则会跑到解码器里抛一堆看不懂的异常。
     */
    public static boolean looksLikeVideo(byte[] b) {
        if (b == null || b.length < 16) {
            return false;
        }
        // MP4 / MOV / 3GP：第 4~7 字节是 'ftyp'
        if (b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p') {
            return true;
        }
        // 部分安卓录制工具直接以 moov / mdat 开头
        if ((b[4] == 'm' && b[5] == 'o' && b[6] == 'o' && b[7] == 'v')
                || (b[4] == 'm' && b[5] == 'd' && b[6] == 'a' && b[7] == 't')
                || (b[4] == 'w' && b[5] == 'i' && b[6] == 'd' && b[7] == 'e')) {
            return true;
        }
        // Matroska / WebM
        return (b[0] & 0xFF) == 0x1A && (b[1] & 0xFF) == 0x45
                && (b[2] & 0xFF) == 0xDF && (b[3] & 0xFF) == 0xA3;
    }

    public ExtractResult extract(byte[] videoBytes) {
        if (videoBytes == null || videoBytes.length == 0) {
            throw new VideoException("视频内容为空，请重新录制");
        }
        if (videoBytes.length > maxBytes) {
            throw new VideoException("视频过大，请控制在 " + (maxBytes / 1024 / 1024) + "MB 以内、录制 3~5 秒");
        }

        Path tmp = null;
        try {
            tmp = Files.createTempFile("ltci-video-", ".mp4");
            Files.write(tmp, videoBytes);
            return ffmpeg != null ? withFfmpeg(tmp) : withJcodec(tmp);
        } catch (VideoException e) {
            throw e;
        } catch (Exception e) {
            log.warn("视频抽帧失败：{}", e.getMessage());
            throw new VideoException("视频无法解析，请重新录制（正对镜头、光线充足）");
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (Exception ignore) {
                    // 临时文件删不掉不该影响结果，交给系统临时目录清理
                }
            }
        }
    }

    /* ==================== ffmpeg 后端 ==================== */

    private ExtractResult withFfmpeg(Path video) throws Exception {
        Probe probe = probe(video);
        checkDuration(probe.durationSec);

        int framesWanted = maxFrames;
        double dur = probe.durationSec > 0 ? probe.durationSec : 5;
        // 均匀铺满整段，不只看开头：老人常在视频后半段才抬头看镜头
        double fps = Math.min(5.0, Math.max(0.5, framesWanted / dur));

        Path dir = Files.createTempDirectory("ltci-frames-");
        try {
            List<String> cmd = new ArrayList<>(List.of(ffmpeg, "-v", "error", "-y",
                    "-i", video.toAbsolutePath().toString(),
                    "-vf", "fps=" + String.format("%.3f", fps) + ",scale='min(" + maxSide + ",iw)':-2",
                    "-frames:v", String.valueOf(framesWanted),
                    "-q:v", "3",
                    dir.resolve("f_%02d.jpg").toAbsolutePath().toString()));
            runProcess(cmd, 120);

            List<byte[]> frames = readFrames(dir);
            if (frames.isEmpty()) {
                throw new VideoException("视频里没抽到有效画面，请重新录制");
            }
            return new ExtractResult(frames, probe.durationSec, probe.width, probe.height,
                    probe.codec, "ffmpeg");
        } finally {
            deleteDir(dir);
        }
    }

    private record Probe(double durationSec, int width, int height, String codec) {
    }

    /** 用 ffmpeg 自己读元信息：它打印到 stderr 的 "Duration" 和 "Stream" 两行足够用。 */
    private Probe probe(Path video) throws Exception {
        List<String> cmd = List.of(ffmpeg, "-hide_banner", "-i", video.toAbsolutePath().toString());
        String err = runProcess(cmd, 20);

        double dur = 0;
        int w = 0;
        int h = 0;
        String codec = "unknown";
        for (String line : err.split("\\R")) {
            String t = line.trim();
            if (t.startsWith("Duration:") && dur == 0) {
                // Duration: 00:00:05.12, start: ...
                int a = t.indexOf(':');
                String[] hms = t.substring(a + 1, Math.min(t.length(), a + 13)).trim().split("[:,]");
                try {
                    dur = Integer.parseInt(hms[0].trim()) * 3600
                            + Integer.parseInt(hms[1].trim()) * 60
                            + Double.parseDouble(hms[2].trim());
                } catch (Exception ignore) {
                    dur = 0;
                }
            } else if (t.contains("Video:") && w == 0) {
                // Stream #0:0(und): Video: h264 (High), yuv420p, 720x1280, ...
                String after = t.substring(t.indexOf("Video:") + 6);
                String[] parts = after.split(",");
                if (parts.length > 0) {
                    String first = parts[0].trim();
                    codec = first.split("\\s+")[0];
                }
                for (String p : parts) {
                    String s = p.trim();
                    if (s.matches("\\d{2,5}x\\d{2,5}")) {
                        w = Integer.parseInt(s.substring(0, s.indexOf('x')));
                        h = Integer.parseInt(s.substring(s.indexOf('x') + 1));
                        break;
                    }
                    // 有的版本写成 720x1280 [SAR 1:1 DAR 9:16]
                    if (s.matches("\\d{2,5}x\\d{2,5}\\s.*")) {
                        String wh = s.split("\\s+")[0];
                        w = Integer.parseInt(wh.substring(0, wh.indexOf('x')));
                        h = Integer.parseInt(wh.substring(wh.indexOf('x') + 1));
                        break;
                    }
                }
            }
        }
        return new Probe(dur, w, h, codec);
    }

    /* ==================== jcodec 后端 ==================== */

    /**
     * 纯 Java 解码。只支持 H.264，碰到 H.265 会抛明确的错误让人去装 ffmpeg。
     * <p>
     * 不按时间"跳着取"，而是顺序解码后按帧号抽样 —— jcodec 的 seek 每次都要从关键帧重解，
     * 一次抽 8 帧反而比顺序解一遍更慢。
     */
    private ExtractResult withJcodec(Path video) throws Exception {
        SeekableByteChannel channel = null;
        AWTFrameGrab grab;
        try {
            channel = NIOUtils.readableChannel(video.toFile());
            grab = AWTFrameGrab.createAWTFrameGrab(channel);
        } catch (Exception e) {
            if (channel != null) {
                try {
                    channel.close();
                } catch (Exception ignore) {
                    // ignore
                }
            }
            throw new VideoException("视频编码不支持（内置解码器只认 H.264），请在服务端安装 ffmpeg 后重试");
        }

        try {
            int totalFrames = 0;
            double duration = 0;
            int width = 0;
            int height = 0;
            try {
                var meta = grab.getVideoTrack().getMeta();
                totalFrames = meta.getTotalFrames();
                duration = meta.getTotalDuration();
            } catch (Exception ignore) {
                // 元信息缺失不影响抽帧，后面按预算抽样
            }
            checkDuration(duration);
            if (duration > JCODEC_MAX_DURATION) {
                throw new VideoException("视频 " + Math.round(duration) + " 秒，内置解码器处理不了这么长的视频，"
                        + "请先在服务端安装 ffmpeg 再重试");
            }

            // 计算抽帧步长：元信息没给出总帧数时，按 25fps 粗估，宁可多解几帧
            int estimate = totalFrames > 0 ? totalFrames : (int) Math.max(30, (duration > 0 ? duration : 5) * 25);
            int stride = Math.max(1, estimate / maxFrames);

            List<byte[]> frames = new ArrayList<>();
            int index = 0;
            int decoded = 0;
            // 解码上限：即使元信息缺失（estimate 按 25fps 估）也不让单请求无限跑
            while (frames.size() < maxFrames && decoded < Math.min(estimate + 60, 900)) {
                BufferedImage bi;
                try {
                    // 用带方向的取帧：手机竖拍的 mp4 像素是横着存的，靠容器里的旋转矩阵标记方向。
                    // 不带方向解出来脸是躺倒的，检测直接失败，而人眼看原视频完全正常，最难排查。
                    bi = grab.getFrameWithOrientation();
                } catch (Exception e) {
                    break;
                }
                if (bi == null) {
                    break;
                }
                decoded++;
                if (index % stride == 0) {
                    if (width == 0) {
                        width = bi.getWidth();
                        height = bi.getHeight();
                    }
                    frames.add(toJpegBytes(scaleTo(bi, maxSide)));
                }
                index++;
            }
            if (frames.isEmpty()) {
                throw new VideoException("视频里没抽到有效画面（编码可能不是 H.264），请重新录制");
            }
            if (duration <= 0 && decoded > 0) {
                duration = decoded / 25.0; // 仅用于日志展示
            }
            return new ExtractResult(frames, duration, width, height, "h264", "jcodec");
        } finally {
            try {
                channel.close();
            } catch (Exception ignore) {
                // 关闭失败不影响结果
            }
        }
    }

    private static BufferedImage scaleTo(BufferedImage src, int maxSide) {
        int maxDim = Math.max(src.getWidth(), src.getHeight());
        if (maxDim <= maxSide) {
            return src;
        }
        double s = (double) maxSide / maxDim;
        int w = Math.max(1, (int) Math.round(src.getWidth() * s));
        int h = Math.max(1, (int) Math.round(src.getHeight() * s));
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_3BYTE_BGR);
        Graphics2D g = out.createGraphics();
        g.drawImage(src, 0, 0, w, h, null);
        g.dispose();
        return out;
    }

    private static byte[] toJpegBytes(BufferedImage img) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        BufferedImage rgb = img;
        if (img.getType() != BufferedImage.TYPE_3BYTE_BGR) {
            rgb = new BufferedImage(img.getWidth(), img.getHeight(), BufferedImage.TYPE_3BYTE_BGR);
            Graphics2D g = rgb.createGraphics();
            g.drawImage(img, 0, 0, null);
            g.dispose();
        }
        ImageIO.write(rgb, "jpg", bos);
        return bos.toByteArray();
    }

    /* ==================== 公共 ==================== */

    private void checkDuration(double durationSec) {
        if (durationSec > 0 && durationSec < minDuration) {
            throw new VideoException("视频太短（" + Math.round(durationSec * 10) / 10.0
                    + " 秒），请正脸对镜头重新录制");
        }
        if (durationSec > maxDuration) {
            throw new VideoException("视频太长（" + Math.round(durationSec) + " 秒），请控制在 "
                    + (maxDuration >= 60 ? Math.max(1, (int) (maxDuration / 60)) + " 分钟"
                                        : (int) maxDuration + " 秒")
                    + "以内");
        }
    }

    private static List<byte[]> readFrames(Path dir) throws Exception {
        List<byte[]> out = new ArrayList<>();
        try (var stream = Files.list(dir)) {
            List<Path> files = stream.filter(p -> p.getFileName().toString().endsWith(".jpg"))
                    .sorted()
                    .toList();
            for (Path p : files) {
                out.add(Files.readAllBytes(p));
            }
        }
        return out;
    }

    private static void deleteDir(Path dir) {
        try (var stream = Files.list(dir)) {
            for (Path p : stream.toList()) {
                Files.deleteIfExists(p);
            }
        } catch (Exception ignore) {
            // 清理失败不影响业务
        }
        try {
            Files.deleteIfExists(dir);
        } catch (Exception ignore) {
            // 同上
        }
    }

    /**
     * 跑外部进程，返回 stderr（ffmpeg 的元信息全打在 stderr 上）。
     * 必须有超时：抽帧进程卡住会把 Tomcat 线程一起拖死。
     */
    private static String runProcess(List<String> cmd, int timeoutSeconds) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        Process p = pb.start();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        // 单独起一个读线程：如果主线程先 waitFor 再读，ffmpeg 写满 64KB 管道就会阻塞，
        // 两边互等，超时判断永远走不到。
        Thread reader = new Thread(() -> {
            try (var in = p.getInputStream()) {
                in.transferTo(bos);
            } catch (Exception ignore) {
                // 进程被强杀时读线程抛异常属正常
            }
        });
        reader.setDaemon(true);
        reader.start();
        if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new VideoException("视频处理超时，请缩短录制时长后重试");
        }
        reader.join(2000);
        return bos.toString(StandardCharsets.UTF_8);
    }

    /** 找 ffmpeg：先看配置，再看随项目放的 tools/ffmpeg/bin，最后看 PATH。 */
    private String locateFfmpeg() {
        List<String> candidates = new ArrayList<>();
        if (ffmpegPath != null && !ffmpegPath.isBlank()) {
            candidates.add(ffmpegPath);
        }
        boolean win = System.getProperty("os.name", "").toLowerCase().contains("win");
        candidates.add(Path.of("tools", "ffmpeg", "bin", "ffmpeg.exe").toAbsolutePath().toString());
        candidates.add(Path.of("tools", "ffmpeg", "bin", "ffmpeg").toAbsolutePath().toString());
        candidates.add(win ? "ffmpeg.exe" : "ffmpeg");

        for (String c : candidates) {
            try {
                String out = runProcess(List.of(c, "-version"), 5);
                if (out.contains("ffmpeg version")) {
                    return c;
                }
            } catch (Exception ignore) {
                // 这个候选不可用，试下一个
            }
        }
        return null;
    }
}
