package com.ltci.face.mp;

import com.ltci.face.engine.FaceEngine;
import com.ltci.face.engine.ImageFormat;
import com.ltci.face.engine.model.ActionLivenessResult;
import com.ltci.face.engine.model.FaceAnalysis;
import com.ltci.face.engine.model.FaceQuality;
import com.ltci.face.engine.model.IdCardFaceComparison;
import com.ltci.face.engine.model.LivenessResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 小程序端人脸建档与核验接口。
 * <p>
 * 真实业务是两条链路，不能合并：
 * <ol>
 *   <li><b>建档</b>（{@code /enroll}，一次）—— 把本人正脸照片变成特征存进库，成为后续所有核验的信任根</li>
 *   <li><b>核验</b>（{@code /verify}，多次）—— 现场拍一张，跟库里的底照比，才知道是不是本人</li>
 * </ol>
 * 没有建档，现场拍照就只是拍了一张没人比对的照片；建档不可信（没查活体、没人确认来源），
 * 后面的核验再准也是假的。所以两条链路都要留痕，见 {@link FaceTemplateStore} 与 {@link FaceVerifyLog}。
 * <p>
 * 与 {@code FaceController} 的区别：遵守小程序端 {@code {code:200,msg,data}} 约定；
 * 单文件（uni.uploadFile 一次只能传一个）；判定全部在服务端，客户端说了不算。
 */
@RestController
@RequestMapping("/api/face/mp")
public class MpFaceController {

    private static final Logger log = LoggerFactory.getLogger(MpFaceController.class);

    /*
     * 2026-11-06 去掉「演示默认用户 demo-01」兜底。
     *
     * 原来前端漏传 userId（比如资料还没加载完就点了签到）时，这里静默换成 demo-01，
     * 后果是两个人的脸都拿去跟 demo-01 的底照比：
     *   ① 谁都能过 demo-01 那一关，核验失去意义；
     *   ② 签出来的票绑定的是 demo-01，主后端一验就报「凭证与当前用户不匹配」，
     *      用户看到的是「我明明拍过了却签到失败」，现场很难判断问题出在哪。
     * 现在缺 userId 直接拒，错误信息说清楚该做什么，不再张冠李戴。
     */

    /** 三个业务场景。写进留痕，事后按场景统计通过率。 */
    private static final List<String> SCENES = List.of("ASSESSOR", "WORKER", "INSURED");

    /** 帧间离散度只用于提示，超过这个值在结论里加一句，不否决。 */
    private static final double SPREAD_WARN = 0.25;

    private final FaceEngine engine;
    private final FaceTemplateStore templates;
    private final FaceVerifyLog verifyLog;
    private final SampleStore samples;
    private final VideoFrameExtractor videoExtractor;
    private final VideoSeenStore videoSeen;
    private final FaceTicketIssuer tickets;
    private final FaceReviewStore reviews;
    private final ActionLivenessService actionLiveness;
    private final ActionTokenStore actionTokens;
    private final float matchThreshold;
    private final float reviewThreshold;
    private final float livenessThreshold;
    /**
     * 是否允许调用方用 {@code skipLiveness=true} 跳过活体（2026-11-06）。
     *
     * <p>原来是公开参数、无任何开关：任何人构造一个 multipart 请求带上 skipLiveness=true，
     * 拿一张静态照片就能拿到 PASS 票（实测 cosine 0.73），主后端照收 —— 静默活体这道门等于敞开。
     *
     * <p>现在默认 false：参数照收（保持接口兼容），但不生效，同时打一条 WARN。
     * 只在本地采集/校准或 <b>明确知道自己在做什么</b> 的环境里，于 application-local.yml 打开。
     */
    private final boolean allowSkipLiveness;

    public MpFaceController(FaceEngine engine,
                            FaceTemplateStore templates,
                            FaceVerifyLog verifyLog,
                            SampleStore samples,
                            VideoFrameExtractor videoExtractor,
                            VideoSeenStore videoSeen,
                            FaceTicketIssuer tickets,
                            FaceReviewStore reviews,
                            ActionLivenessService actionLiveness,
                            ActionTokenStore actionTokens,
                            @Value("${face.match-threshold:0.363}") float matchThreshold,
                            @Value("${face.review-threshold:0.40}") float reviewThreshold,
                            @Value("${face.liveness.threshold:0.5}") float livenessThreshold,
                            @Value("${face.mp.allow-skip-liveness:false}") boolean allowSkipLiveness) {
        this.engine = engine;
        this.templates = templates;
        this.verifyLog = verifyLog;
        this.samples = samples;
        this.videoExtractor = videoExtractor;
        this.videoSeen = videoSeen;
        this.tickets = tickets;
        this.reviews = reviews;
        this.actionLiveness = actionLiveness;
        this.actionTokens = actionTokens;
        this.matchThreshold = matchThreshold;
        this.reviewThreshold = reviewThreshold;
        this.livenessThreshold = livenessThreshold;
        this.allowSkipLiveness = allowSkipLiveness;
        if (allowSkipLiveness) {
            log.warn("⚠️ 已开启 face.mp.allow-skip-liveness：调用方可传 skipLiveness=true 跳过活体。"
                    + "只允许出现在本机调试/采集环境，生产必须关闭");
        }
    }

    /* ==================== 自检与统计 ==================== */

    /**
     * 灰区抽查池（2026-11-05）。
     *
     * <p>判定三档以后，相似度落在 review-threshold ~ match-threshold 之间的核验会放行并记一条。
     * 这里是给经办机构的抽查入口 —— 不是审核队列，不阻塞任何业务，每周抽几条看即可。
     *
     * <p>只返回人员标识/场景/单号/分数/时间，不返回人脸图。
     */
    @GetMapping("/review")
    public Map<String, Object> reviewPool(@RequestParam(value = "userId", required = false) String userId,
                                          @RequestParam(value = "limit", defaultValue = "50") int limit) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("total", reviews.size());
        data.put("reviewThreshold", reviewThreshold);
        data.put("matchThreshold", matchThreshold);
        data.put("items", reviews.list(userId, Math.max(1, Math.min(limit, 200))));
        return ok(data);
    }

    /** 页面进来自检：引擎是否就绪、活体是否可用、该用户是否已建档、库里共几人。 */
    @GetMapping("/status")
    public Map<String, Object> status(@RequestParam(value = "userId", required = false) String userId) {
        Map<String, Object> data = new LinkedHashMap<>();
        // 查询接口缺 userId 不算错误：返回「未建档」，前端据此提示去采集。
        // 页面进来自检时账号信息可能还没加载完，这里报错只会弹一句让人摸不着头脑的提示。
        if (userId == null || userId.isBlank()) {
            data.put("userId", null);
            data.put("enrolled", false);
            data.put("engine", engine.name());
            data.put("ready", engine.isReady());
            data.put("supportsLiveness", engine.supportsLiveness());
            data.put("matchThreshold", matchThreshold);
            data.put("reviewThreshold", reviewThreshold);
            data.put("templateCount", templates.size());
            return ok(data);
        }
        String uid = uid(userId);
        data.put("engine", engine.name());
        data.put("ready", engine.isReady());
        data.put("supportsLiveness", engine.supportsLiveness());
        data.put("matchThreshold", matchThreshold);
        data.put("reviewThreshold", reviewThreshold);
        data.put("livenessThreshold", livenessThreshold);
        data.put("userId", uid);
        data.put("enrolled", templates.exists(uid));
        data.put("templateCount", templates.size());
        // 已建档的把人档信息带出来，页面才能提示"将覆盖第 N 版"
        templates.get(uid).ifPresent(t -> {
            data.put("templateVersion", t.version());
            data.put("templateAt", t.createdAt());
            data.put("templateSource", t.source());
            data.put("templateOperator", t.operator());
        });
        data.put("verifyCount", verifyLog.size());
        data.put("sampleArchive", samples.enabled());
        return ok(data);
    }

    /** 采集进度：每人拍了哪几种姿态、还差什么。采集期用它盯进度。 */
    @GetMapping("/progress")
    public Map<String, Object> progress() {
        return ok(samples.progress());
    }

    /** 某人的核验历史（倒序）。审计、申诉查证都用这个。 */
    @GetMapping("/records")
    public Map<String, Object> records(@RequestParam(value = "userId", required = false) String userId,
                                       @RequestParam(value = "limit", defaultValue = "30") int limit) {
        List<FaceVerifyLog.Entry> list = verifyLog.list(userId, Math.max(1, Math.min(limit, 200)));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (FaceVerifyLog.Entry e : list) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("at", e.at());
            m.put("userId", e.userId());
            m.put("scene", e.scene());
            m.put("bizId", e.bizId());
            m.put("operator", e.operator());
            m.put("pass", e.pass());
            m.put("cosine", e.cosine() == null ? null : round(e.cosine()));
            m.put("threshold", e.threshold() == null ? null : round(e.threshold()));
            m.put("livenessLabel", e.livenessLabel());
            m.put("liveScore", e.liveScore() == null ? null : round(e.liveScore()));
            m.put("qualityWarn", e.qualityWarn());
            m.put("reason", e.reason());
            m.put("costMs", e.costMs());
            rows.add(m);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("total", list.size());
        data.put("rows", rows);
        return ok(data);
    }

    /* ==================== 建档 ==================== */

    /**
     * 拍完就地体检（2026-11-26）—— 只检测，不建档。
     *
     * <p>为什么需要它：{@link #enroll} 把人拒了是在<b>提交之后</b>。用户已经拍完身份证、
     * 填完重采原因，点下去才知道不行；看到的又是服务端原文
     * （「活体未通过，建档必须本人现场拍摄（疑似纸质照片）」），分不清是反光、是拿屏幕拍、
     * 还是脸太小，只能瞎猜着反复试。翻拍屏幕被拒之后用户根本不知道「别对着电脑」这件事。
     *
     * <p>这个方法只回答「这一张行不行、不行是哪个问题」，<b>不写任何库</b>：
     * 不建底照、不写核验留痕、不落原图、不占版本号。所以可以每按一次快门就调一次。
     *
     * <p>判定口径与 {@link #enroll} 的前三道闸逐条对齐（人脸数 → 活体 → 画质），
     * 顺序也一致：这里放行的照片，enroll 不会因为同一原因再拒一次。
     * 唯一的差别是重复照片只在传了 userId 时查（查库是读操作，不写）。
     *
     * @param file   刚拍的一张，仅相机
     * @param userId 可选；传了就顺带查「这张有没有被别人先占」
     * @return 与 enroll 同形：{pass, reason, blockedBy, quality, liveness}，
     *         前端不用为它写第二套解析逻辑
     */
    @PostMapping("/check")
    public Map<String, Object> check(@RequestParam("file") MultipartFile file,
                                     @RequestParam(value = "userId", required = false) String userId)
            throws IOException {
        if (file == null || file.isEmpty()) {
            return ok(fail("请拍摄人脸照片"));
        }
        // 与 enroll 不同：这里不抛 MissingUserIdException。拍完就检是拍照流程的附属动作，
        // 账号信息还没加载完也得能检，缺 userId 只是跳过「重复照片」这一项。
        String uid = (userId == null || userId.isBlank()) ? null : userId.trim();

        byte[] bytes = file.getBytes();
        FaceAnalysis a;
        try {
            a = engine.analyze(bytes);
        } catch (RuntimeException e) {
            log.warn("预检图片解码失败 uid={} size={} 原因={}", uid, bytes.length, e.getMessage());
            return ok(fail("图片无法解码，请用相机重新拍摄"));
        }

        if (!a.hasFace()) {
            // 与 enroll 一样留证据：预览正常但服务端看不到脸，多半是压缩、EXIF 旋转或只拍了半张
            String saved = dumpDebugImage(uid, "check", bytes);
            log.warn("预检未检出人脸 uid={} 字节={}KB 实际尺寸={} faceCount={} score={} 已存={}",
                    uid, bytes.length / 1024, describeSize(bytes), a.faceCount(), a.detectScore(), saved);
            Map<String, Object> data = fail("未检测到人脸，请正对镜头、保证光线充足");
            data.put("blockedBy", "NO_FACE");
            return ok(data);
        }
        if (a.faceCount() > 1) {
            Map<String, Object> data = fail("画面中有多张人脸，请确保只有本人入镜");
            data.put("blockedBy", "MULTI_FACE");
            return ok(data);
        }

        // 闸一：活体。屏幕翻拍 / 相纸翻拍都在这里拦，label 是 PRINT_ATTACK / REPLAY_ATTACK
        LivenessResult live = a.liveness();
        boolean liveOk = live != null && live.live();
        if (engine.supportsLiveness() && !liveOk) {
            Map<String, Object> data = fail("活体未通过，这张不是现场拍的真脸（" + labelCn(live) + "）");
            data.put("liveness", livenessMap(live));
            data.put("blockedBy", "LIVENESS");
            return ok(data);
        }

        // 闸二：画质。逆光/偏暗/糊/脸小，warnings 里是给人看的中文
        FaceQuality q = a.quality();
        if (q != null && !q.acceptable()) {
            Map<String, Object> data = fail("照片画质不足，请调整光线、靠近一些后重拍");
            data.put("quality", qualityMap(q));
            data.put("blockedBy", "QUALITY");
            return ok(data);
        }

        // 闸三：同一张照片不能给两个账号建档。只读，不占位
        if (uid != null) {
            String takenBy = templates.findOtherByImageHash(FrameHash.sha256Hex(bytes), uid);
            if (takenBy != null) {
                Map<String, Object> data = fail("该照片已被其他账号用于实名建档，请本人现场重拍（不能复用他人照片）");
                data.put("blockedBy", "DUPLICATE_PHOTO");
                return ok(data);
            }
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("pass", true);
        data.put("reason", "照片合格");
        data.put("quality", qualityMap(q));
        data.put("liveness", livenessMap(live));
        return ok(data);
    }

    /**
     * 建档 / 换底照。
     * <p>
     * 三道闸，缺一不可：
     * <ol>
     *   <li>必须检测到<b>恰好一张</b>人脸 —— 多张脸说明画面里有人陪同，无法保证取的是本人</li>
     *   <li>必须通过<b>活体</b> —— 否则拿一张别人的照片就能建档，整条链路从根上假掉</li>
     *   <li>必须通过<b>质量检查</b> —— 底照要沿用很久，糊了、侧了、逆光了以后每次都过不了，
     *       而且没法区分是模型问题还是这张照片的问题</li>
     * </ol>
     *
     * @param source   底照来源 ONSITE 现场采集 / REMOTE 远程收照 / ID_CARD 证件照
     * @param operator 谁确认这张照片是本人（评估员姓名或工号）
     * @param pose     采集姿态，用于校准样本归档（front/side/glasses/backlight/far）
     * @param keepSample 是否另存原图到校准样本目录，仅采集期用
     */
    @PostMapping("/enroll")
    public Map<String, Object> enroll(@RequestParam("file") MultipartFile file,
                                      @RequestParam(value = "userId", required = false) String userId,
                                      @RequestParam(value = "source", defaultValue = "ONSITE") String source,
                                      @RequestParam(value = "operator", required = false) String operator,
                                      @RequestParam(value = "pose", defaultValue = "front") String pose,
                                      @RequestParam(value = "keepSample", defaultValue = "false") boolean keepSample,
                                      @RequestParam(value = "skipLiveness", defaultValue = "false") boolean skipLiveness,
                                      @RequestParam(value = "actionToken", required = false) String actionToken)
            throws IOException {
        if (file == null || file.isEmpty()) {
            return ok(fail("请拍摄人脸照片"));
        }
        String uid = uid(userId);
        // 小程序自助建档（source=SELF）必须先完成随机眨眼/摇头动作活体：
        // /action-liveness/verify 通过才发一次性令牌，/enroll 验过并当场销毁。
        // 直接调接口绕过前端的在这里挡住；管理后台/经办现场采集（ONSITE/REMOTE/ID_CARD）
        // 不带令牌，保持原链路不变。
        if ("SELF".equalsIgnoreCase(source)) {
            String passedAction = actionTokens.consume(actionToken);
            if (passedAction == null) {
                log.warn("小程序建档被拒：缺少有效动作活体令牌 uid={} token={}", uid,
                        actionToken == null ? "(空)" : "(无效或已使用)");
                Map<String, Object> data = fail("请先完成眨眼或摇头活体检测，通过后再提交采集照片");
                data.put("blockedBy", "ACTION_LIVENESS");
                return ok(data);
            }
            log.info("小程序建档动作活体令牌已核验 uid={} action={}", uid, passedAction);
        }
        boolean skip = skipLive(skipLiveness);
        logUpload("建档", uid, file);

        byte[] bytes = file.getBytes();
        FaceAnalysis a;
        try {
            a = engine.analyze(bytes);
        } catch (RuntimeException e) {
            log.warn("建档图片解码失败 uid={} size={} 原因={}", uid, bytes.length, e.getMessage());
            return ok(fail("图片无法解码，请用相机重新拍摄（相册里的 HEIC 等格式已支持自动转换）"));
        }

        if (!a.hasFace()) {
            // 检测失败必须留证据：客户端看到的预览和真正上传的字节可能不是一回事
            // （手机端有压缩、EXIF 旋转、X5 canvas 异常几种坑），只回一句"没检测到"永远查不出来
            String saved = dumpDebugImage(uid, pose, bytes);
            log.warn("建档未检出人脸 uid={} pose={} 字节={}KB 实际尺寸={} faceCount={} score={} 已存={}",
                    uid, pose, bytes.length / 1024, describeSize(bytes), a.faceCount(), a.detectScore(), saved);
            return ok(fail("未检测到人脸，请正对镜头、保证光线充足"));
        }
        if (a.faceCount() > 1) {
            return ok(fail("画面中有多张人脸，请确保只有本人入镜"));
        }

        // 闸一：活体。建档时不做这一步，等于允许任何人拿别人的照片注册
        LivenessResult live = a.liveness();
        boolean liveOk = live != null && live.live();
        if (!skip && engine.supportsLiveness() && !liveOk) {
            Map<String, Object> data = fail("活体未通过，建档必须本人现场拍摄（"
                    + labelCn(live) + "）");
            data.put("liveness", livenessMap(live));
            data.put("blockedBy", "LIVENESS");
            return ok(data);
        }

        // 闸二：画质。底照一旦入库就长期使用，这里必须严格
        FaceQuality q = a.quality();
        if (q != null && !q.acceptable()) {
            Map<String, Object> data = fail("照片画质不足，请调整光线、靠近一些后重拍");
            data.put("quality", qualityMap(q));
            data.put("blockedBy", "QUALITY");
            return ok(data);
        }

        // 闸三：同一张照片不能给两个账号建档（2026-11-06）。
        // 原来这条只在主后端的兼容层里做，而且拿 embedding 列比对 —— 兼容层存原图 SHA-256、
        // 这里存 AES-GCM 加密特征，两个值永远不相等，所以只要走 8090 就形同不设防：
        // 一张别人的照片可以给任意多个编号建底照。现在按原图哈希查，语义才对得上。
        // 只排自己，同一个人换底照不受影响。
        String imageHash = FrameHash.sha256Hex(bytes);
        String takenBy = templates.findOtherByImageHash(imageHash, uid);
        if (takenBy != null) {
            log.warn("建档被拒：照片已被他人占用 uid={} 占用者={}", uid, takenBy);
            Map<String, Object> data = fail("该照片已被其他账号用于实名建档，请本人现场重拍（不能复用他人照片）");
            data.put("blockedBy", "DUPLICATE_PHOTO");
            return ok(data);
        }
        // 闸四：同一张脸不能给两个账号建档（2026-12-23）。原图哈希挡不住「同一人换张照片重拍」，
        // 这里按特征 1:N 比对库里所有有效底照（含暂存），达到核验通过线即拒绝。
        FaceTemplateStore.FaceMatch faceTaken = templates.findOtherByFace(a.embedding(), uid, matchThreshold);
        if (faceTaken != null) {
            log.warn("建档被拒：人脸已绑定其他账号 uid={} 占用者={} 相似度={}", uid, faceTaken.userId(),
                    round(faceTaken.cosine()));
            Map<String, Object> data = fail(FaceTemplateStore.duplicateFaceMessage(faceTaken));
            data.put("blockedBy", "DUPLICATE_FACE");
            return ok(data);
        }

        boolean replaced = templates.exists(uid);
        FaceTemplateStore.Template tpl = templates.save(uid, a.embedding(), engine.name(), source, operator,
                imageHash);

        // 采集期附带存原图，供阈值校准重算
        String samplePath = null;
        if (keepSample && samples.enabled()) {
            samplePath = samples.save(uid, pose, bytes, file.getOriginalFilename());
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("pass", true);
        data.put("reason", replaced ? "已更新底照（第 " + tpl.version() + " 版）" : "建档成功");
        data.put("enrolled", true);
        data.put("userId", uid);
        data.put("version", tpl.version());
        data.put("source", tpl.source());
        data.put("operator", tpl.operator());
        data.put("createdAt", tpl.createdAt());
        data.put("pose", pose);
        data.put("samplePath", samplePath);
        data.put("engine", engine.name());
        data.put("quality", qualityMap(q));
        data.put("liveness", livenessMap(live));
        data.put("costMs", a.costMs());
        log.info("建档完成 uid={} version={} source={} operator={} pose={} sample={}",
                uid, tpl.version(), tpl.source(), tpl.operator(), pose, samplePath);
        return ok(data);
    }

    /* ==================== 预建档（暂存）→ 转正 ==================== */

    /**
     * 预建档：一次跑完「三道闸 + 特征提取 + 暂存」（2026-11-27）。
     *
     * <p><b>为什么不复用 {@link #enroll}</b>：enroll 直接写正式底照，提交申请时就把现行底照换了 ——
     * 审核还没做，底照先变了，等于审核形同虚设。这里写的是 {@code user_type='MP_PENDING'} 的暂存记录，
     * 核验只认 {@code MP}，所以暂存期间现行底照照常使用。
     *
     * <p><b>为什么把特征放在这一步算</b>：这是整条链路唯一会因「照片本身」失败的环节，
     * 而此刻申请人就在现场，失败了重拍成本最低。经办点「通过」只剩「把暂存切成正式」，
     * 一条 UPDATE，不会因为 8090 抖动或照片问题失败。
     *
     * <p>判定口径与 {@link #enroll} 的前三道闸逐条对齐（人脸数 → 活体 → 画质 → 重复照片），
     * 唯一差别是最后不写正式底照，而是写暂存。
     */
    @PostMapping("/enroll-preview")
    public Map<String, Object> enrollPreview(@RequestParam("file") MultipartFile file,
                                             @RequestParam(value = "userId", required = false) String userId,
                                             @RequestParam(value = "source", defaultValue = "REAPPLY") String source,
                                             @RequestParam(value = "operator", required = false) String operator)
            throws IOException {
        if (file == null || file.isEmpty()) {
            return ok(fail("请拍摄人脸照片"));
        }
        String uid = uid(userId);
        byte[] bytes = file.getBytes();
        FaceAnalysis a;
        try {
            a = engine.analyze(bytes);
        } catch (RuntimeException e) {
            log.warn("预建档图片解码失败 uid={} size={} 原因={}", uid, bytes.length, e.getMessage());
            return ok(fail("图片无法解码，请用相机重新拍摄"));
        }
        if (!a.hasFace()) {
            String saved = dumpDebugImage(uid, "preview", bytes);
            log.warn("预建档未检出人脸 uid={} 字节={}KB 实际尺寸={} faceCount={} score={} 已存={}",
                    uid, bytes.length / 1024, describeSize(bytes), a.faceCount(), a.detectScore(), saved);
            Map<String, Object> data = fail("未检测到人脸，请正对镜头、保证光线充足");
            data.put("blockedBy", "NO_FACE");
            return ok(data);
        }
        if (a.faceCount() > 1) {
            Map<String, Object> data = fail("画面中有多张人脸，请确保只有本人入镜");
            data.put("blockedBy", "MULTI_FACE");
            return ok(data);
        }
        LivenessResult live = a.liveness();
        boolean liveOk = live != null && live.live();
        if (engine.supportsLiveness() && !liveOk) {
            Map<String, Object> data = fail("活体未通过，这张不是现场拍的真脸（" + labelCn(live) + "）");
            data.put("liveness", livenessMap(live));
            data.put("blockedBy", "LIVENESS");
            return ok(data);
        }
        FaceQuality q = a.quality();
        if (q != null && !q.acceptable()) {
            Map<String, Object> data = fail("照片画质不足，请调整光线、靠近一些后重拍");
            data.put("quality", qualityMap(q));
            data.put("blockedBy", "QUALITY");
            return ok(data);
        }
        String imageHash = FrameHash.sha256Hex(bytes);
        String takenBy = templates.findOtherByImageHash(imageHash, uid);
        if (takenBy != null) {
            Map<String, Object> data = fail("该照片已被其他账号用于实名建档，请本人现场重拍（不能复用他人照片）");
            data.put("blockedBy", "DUPLICATE_PHOTO");
            return ok(data);
        }
        // 同一张脸不能给两个账号建档（2026-12-23）：正式底照和暂存底照都参与 1:N 查重
        FaceTemplateStore.FaceMatch faceTaken = templates.findOtherByFace(a.embedding(), uid, matchThreshold);
        if (faceTaken != null) {
            log.warn("预建档被拒：人脸已绑定其他账号 uid={} 占用者={} 相似度={}", uid, faceTaken.userId(),
                    round(faceTaken.cosine()));
            Map<String, Object> data = fail(FaceTemplateStore.duplicateFaceMessage(faceTaken));
            data.put("blockedBy", "DUPLICATE_FACE");
            return ok(data);
        }

        templates.savePending(uid, a.embedding(), engine.name(), source, operator, imageHash);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("pass", true);
        data.put("reason", "照片合格，已暂存待审核");
        data.put("pending", true);
        data.put("userId", uid);
        data.put("source", source);
        data.put("quality", qualityMap(q));
        data.put("liveness", livenessMap(live));
        data.put("costMs", a.costMs());
        log.info("预建档暂存 uid={} source={} operator={}", uid, source, operator);
        return ok(data);
    }

    /**
     * 暂存转正式底照（经办审核通过时由主后端调用）。
     *
     * <p>不接收文件、不跑算法：只把 {@code MP_PENDING} 那条的特征写到 {@code MP} 上。
     * 所以这一步不存在「照片不合格」这种失败，只有「没有暂存」——调用方据此回退。
     */
    @PostMapping("/promote")
    public Map<String, Object> promote(@RequestParam("userId") String userId,
                                       @RequestParam(value = "operator", required = false) String operator) {
        String uid = uid(userId);
        FaceTemplateStore.Template tpl;
        try {
            tpl = templates.promote(uid, operator);
        } catch (IllegalStateException e) {
            // 转正时兜底查重：暂存期间该人脸可能已被其他账号绑定（2026-12-23）
            log.warn("暂存转正被拒 uid={} 原因={}", uid, e.getMessage());
            Map<String, Object> data = fail(e.getMessage());
            data.put("blockedBy", "DUPLICATE_FACE");
            return ok(data);
        }
        if (tpl == null) {
            Map<String, Object> data = fail("没有可用的暂存底照");
            data.put("blockedBy", "NO_PENDING");
            return ok(data);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("pass", true);
        data.put("promoted", true);
        data.put("userId", uid);
        data.put("version", tpl.version());
        data.put("source", tpl.source());
        data.put("operator", tpl.operator());
        return ok(data);
    }

    /** 丢掉暂存（申请被驳回时调用，避免过期特征长期留着） */
    @DeleteMapping("/pending")
    public Map<String, Object> discardPending(@RequestParam("userId") String userId) {
        String uid = uid(userId);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("userId", uid);
        data.put("removed", templates.discardPending(uid));
        return ok(data);
    }

    /** 删除档案（注销 / 撤回同意）。同时调用 {@link SampleStore#purge()} 才算彻底删除。 */
    @DeleteMapping("/enroll")
    public Map<String, Object> clear(@RequestParam(value = "userId", required = false) String userId) {
        String uid = uid(userId);
        boolean removed = templates.remove(uid);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("userId", uid);
        data.put("removed", removed);
        return ok(data);
    }

    /** 清空校准样本原图。上线前必须执行一次。 */
    @DeleteMapping("/samples")
    public Map<String, Object> purgeSamples() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("deleted", samples.purge());
        return ok(data);
    }

    /**
     * 只存样本、不建档 —— 专门给阈值校准采集用。
     * <p>
     * 为什么不复用 {@code /enroll}：建档会写模板库，拿 20 个同事的脸做校准等于把 20 个假账号
     * 塞进正式底照库，采完还得一条条删。这个方法只落原图，不碰 {@code ltci_face_record}，也不存特征。
     * <p>
     * 与 enroll 共用同一个目录（{@code 校准样本/{编号}/}），所以产出的东西
     * {@code CalibrationRunner} 直接能读，不需要再手工整理。
     * <p>
     * 活体照样拦：校准要的是真人照，拿手机拍电脑屏幕存进去只会把 genuine 集污染掉。
     *
     * @param file   一张照片
     * @param userId 编号或姓名，决定落到哪个子目录
     * @param pose   姿态，默认 front
     */
    @PostMapping("/sample")
    public Map<String, Object> sample(@RequestParam("file") MultipartFile file,
                                      @RequestParam(value = "userId", required = false) String userId,
                                      @RequestParam(value = "pose", defaultValue = "front") String pose)
            throws IOException {
        if (file == null || file.isEmpty()) {
            return ok(fail("请先拍照"));
        }
        if (!samples.enabled()) {
            return ok(fail("样本存档未开启，请检查 face.mp.sample-dir 配置"));
        }
        String uid = uid(userId);
        byte[] bytes = file.getBytes();
        FaceAnalysis a;
        try {
            a = engine.analyze(bytes);
        } catch (RuntimeException e) {
            return ok(fail("图片无法解码，请用相机重新拍摄"));
        }
        if (!a.hasFace()) {
            return ok(fail("未检测到人脸，请正对镜头、保证光线充足"));
        }
        if (a.faceCount() > 1) {
            return ok(fail("画面中有多张人脸，请确保只有本人入镜"));
        }
        LivenessResult live = a.liveness();
        if (engine.supportsLiveness() && live != null && !live.live()) {
            Map<String, Object> data = fail("检测到屏幕翻拍/打印照片（" + labelCn(live)
                    + "），校准样本必须是真人现场拍摄");
            data.put("liveness", livenessMap(live));
            return ok(data);
        }

        String saved = samples.save(uid, pose, bytes, file.getOriginalFilename(), false);
        if (saved == null) {
            return ok(fail("保存失败，请查看服务端日志"));
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("pass", true);
        data.put("userId", uid);
        data.put("samplePath", saved);
        data.put("savedCount", samples.count(uid));
        data.put("liveness", livenessMap(live));
        FaceQuality q = a.quality();
        if (q != null) {
            data.put("quality", qualityMap(q));
        }
        log.info("校准样本 +1 uid={} pose={} 累计={} 文件={}", uid, pose, samples.count(uid), saved);
        return ok(data);
    }

    /* ==================== 参保人手持身份证活体 ==================== */

    /**
     * 参保人手持身份证照片的活体校验（2026-11-18）。
     *
     * <p>为什么不走 {@link #verify}：那条链路是「跟底照比对」。参保人端 11-02 已经砍掉人脸建档，
     * 没有底照，传进来只会拿到 {@code needEnroll}。而手持身份证要回答的问题本来也不是「是不是本人」，
     * 而是「这张是现场拍的，还是拿照片/屏幕糊弄的」。
     *
     * <p>能判什么、判不了什么，必须写在代码里，否则上线后一定会被当成身份核验用：
     * <ul>
     *   <li><b>能判</b>：画面里有没有人。只把证件放桌上拍，人脸数为 0，直接拒。</li>
     *   <li><b>能判</b>：那张脸是不是活人。纸质照片(printScore)、屏幕翻拍(replayScore)会被拦。</li>
     *   <li><b>辅助参考</b>（2026-12-30）：在同一张图里找证件上的小头像，与举证人本人脸算 SFace 相似度，
     *       返回 {@code idCardFaceSimilarity} / {@code idCardFaceMatch} / {@code idCardFaceNote}。
     *       不自动拦截、不写「人证一致」结论；检不出证件小头像就明确回「证件头像无法识别」。</li>
     *   <li><b>判不了</b>：证件真伪、证件上的姓名/身份证号是不是属于这个人。
     *       这两件事需要 OCR 加档案比对，或走医保局/政务云申请公安实名核身接口。</li>
     * </ul>
     *
     * <p>结论口径：这是「存证质量 + 防翻拍 + 辅助相似度留痕」，<b>不是身份认证结论</b>，
     * 别拿去当"已证明是本人"的依据。
     * 每次调用都落 {@link FaceVerifyLog}，userId 固定写 HOLD_IDCARD（这条链路不针对任何已建档人员），
     * 事后按月看 label 分布，就知道误拒是集中在逆光还是脸太小。
     *
     * @param file     参保人手持身份证照片（本人面部与证件需同框）
     * @param scene    ASSESSOR 评估签到 / WORKER 护工签到，留痕按场景分别统计
     * @param bizId    业务单据号（评估任务号 / 服务工单号）
     * @param operator 操作人（评估员 / 护工）
     */
    @PostMapping("/hold-liveness")
    public Map<String, Object> holdLiveness(@RequestParam("file") MultipartFile file,
                                            @RequestParam(value = "scene", defaultValue = "ASSESSOR") String scene,
                                            @RequestParam(value = "bizId", required = false) String bizId,
                                            @RequestParam(value = "operator", required = false) String operator)
            throws IOException {
        long t0 = System.currentTimeMillis();
        String sc = normScene(scene);
        if (file == null || file.isEmpty()) {
            return ok(fail("请拍摄参保人手持身份证照片"));
        }

        FaceAnalysis a = engine.analyze(file.getBytes());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("faceCount", a.faceCount());
        if (a.quality() != null) {
            data.put("quality", qualityMap(a.quality()));
        }
        data.put("liveness", livenessMap(a.liveness()));

        // 人证同框是这个环节的前提：人脸数为 0 说明只拍了证件，等同于没拍
        if (!a.hasFace()) {
            String reason = "未检测到人脸：请参保人本人面部与身份证同时入镜，不要只拍证件";
            data.putAll(fail(reason));
            recordHold(sc, bizId, operator, false, null, null, reason, t0);
            return ok(data);
        }

        LivenessResult live = a.liveness();
        if (live == null || !live.supported()) {
            String reason = live == null ? "活体判定未返回结果" : live.reason();
            data.putAll(fail(reason));
            recordHold(sc, bizId, operator, false, null, null, reason, t0);
            return ok(data);
        }

        FaceQuality q = a.quality();
        String qualityWarn = q == null || q.acceptable() ? null : String.join("；", q.warnings());

        if (!live.live()) {
            String reason = switch (String.valueOf(live.label())) {
                case "PRINT_ATTACK" -> "疑似翻拍纸质照片：请参保人本人持证件现场拍摄";
                case "REPLAY_ATTACK" -> "疑似翻拍手机或屏幕：请参保人本人持证件现场拍摄";
                default -> "活体检测未通过，请参保人本人持证件现场拍摄";
            };
            data.putAll(fail(reason));
            data.put("qualityWarn", qualityWarn);
            recordHold(sc, bizId, operator, false, live, qualityWarn, reason, t0);
            return ok(data);
        }

        // 辅助比对：证件小头像 vs 本人脸。不参与 pass/decision，只作为相似度留痕给现场人工核对参考。
        IdCardFaceComparison cmp = engine.compareIdCardFace(file.getBytes(), a.embedding());
        data.put("idCardFaceMatch", cmp.status());
        data.put("idCardFaceSimilarity", cmp.cosine() == null ? null : round(cmp.cosine()));
        data.put("idCardFaceNote", cmp.note());
        data.put("referenceOnly", true);

        data.put("pass", true);
        data.put("decision", "PASS");
        data.put("reason", "活体通过");
        data.put("qualityWarn", qualityWarn);
        recordHold(sc, bizId, operator, true, live, qualityWarn, "活体通过；" + cmp.note(), t0);
        return ok(data);
    }

    /**
     * 手持身份证活体的留痕。
     *
     * <p>与核验共用一个 TSV：这条链路不做正式比对，cosine/threshold 恒为 null，
     * 证件头像辅助相似度只写进 reason 留痕、不参与判定；
     * 事后统计靠 scene + label 两个字段就能定位现场问题出在哪。
     */
    private void recordHold(String scene, String bizId, String operator, boolean pass,
                            LivenessResult live, String qualityWarn, String reason, long t0) {
        try {
            verifyLog.append(new FaceVerifyLog.Entry(
                    java.time.LocalDateTime.now()
                            .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")),
                    "HOLD_IDCARD",
                    scene,
                    bizId == null ? "" : bizId,
                    operator == null ? "" : operator,
                    pass,
                    null,
                    null,
                    live == null ? "UNSUPPORTED" : live.label(),
                    live == null ? null : Double.valueOf(live.liveScore()),
                    qualityWarn,
                    reason,
                    System.currentTimeMillis() - t0));
        } catch (Exception e) {
            log.warn("手持身份证活体留痕写入失败：{}", e.getMessage());
        }
    }

    /* ==================== 核验 ==================== */

    /**
     * 现场核验：与建档照比对 + 静默活体，可多帧投票。
     * <p>
     * <b>必须带 bizId</b>。核验结论要能对到具体那次服务/评估/认证，
     * 只记 userId 的话，事后问"这条不通过是给哪次服务判的"没人答得上来。
     * <p>
     * 多帧投票的意义：老人家里光线差、戴老花镜反光，单帧静默活体偶发误判，
     * 一次判死就要重拍甚至入户。连拍 2~3 帧投票，稳定性明显好于单帧。
     * 同时要求帧间相似度收敛，防"一张真脸 + 两张照片"混过去。
     *
     * @param file    核验照（第一帧）
     * @param file2   可选第二帧
     * @param file3   可选第三帧
     * @param scene   ASSESSOR / WORKER / INSURED
     * @param bizId   业务单据号（评估单 / 服务工单 / 认证批次）
     * @param operator 发起人，参保人自助认证传 SELF
     */
    @PostMapping("/verify")
    public Map<String, Object> verify(@RequestParam("file") MultipartFile file,
                                      @RequestParam(value = "file2", required = false) MultipartFile file2,
                                      @RequestParam(value = "file3", required = false) MultipartFile file3,
                                      @RequestParam(value = "userId", required = false) String userId,
                                      @RequestParam(value = "scene", defaultValue = "INSURED") String scene,
                                      @RequestParam(value = "bizId", required = false) String bizId,
                                      @RequestParam(value = "operator", required = false) String operator,
                                      @RequestParam(value = "skipLiveness", defaultValue = "false") boolean skipLiveness)
            throws IOException {
        String uid = uid(userId);
        String sc = normScene(scene);
        long t0 = System.currentTimeMillis();

        if (file == null || file.isEmpty()) {
            return ok(fail("请拍摄人脸照片"));
        }
        Map<String, Object> notYet = notEnrolled(uid);
        if (notYet != null) {
            return notYet;
        }
        FaceTemplateStore.Template tpl = templates.get(uid).orElseThrow();
        logUpload("核验", uid, file);

        List<byte[]> images = new ArrayList<>();
        images.add(file.getBytes());
        if (file2 != null && !file2.isEmpty()) {
            images.add(file2.getBytes());
        }
        if (file3 != null && !file3.isEmpty()) {
            images.add(file3.getBytes());
        }

        List<Frame> frames = analyzeFrames(images, tpl.embedding(), uid);
        return ok(decide(frames, uid, sc, bizId, operator, skipLive(skipLiveness), "PHOTO", null, false, t0));
    }

    /**
     * 视频认证，<b>只给参保人月度生存认证用</b>。
     * 评估员 / 巡查员签到、护工上门签到都是现场拍照（走 {@link #verify}），人都在现场、都能配合，
     * 一张正脸照就够，
     * 用视频只会多出上传等待。所以这里正常只应该收到 {@code scene=INSURED}。
     * <p>
     * 与 {@link #verify} 的区别只在"帧从哪来"：照片是前端传 1~3 张，视频是服务端自己抽 3 帧。
     * 抽出来之后走完全相同的逐帧检测 / 活体 / 比对 / 投票，所以两条链路不会得出互相矛盾的结论。
     * <p>
     * 业务定位要说清楚：这一条<b>只证明"画面里是活着的本人"</b>，不做金融级身份核验。
     * 所以不要求老人做动作（卧床、面瘫、帕金森做不了，强求等于每月卡死一批人），
     * 靠静默活体 + 多帧投票，宁可偶尔漏一个点击"通过"，也不要让正常老人反复过不去。
     * <p>
     * 视频比照片多出来的两件事，这里都做了：
     * <ol>
     *   <li><b>抽帧取优</b>：抽 8 帧只挑最清楚的 3 帧参与投票，闭眼、糊、侧脸的帧不参与，误拒率明显降</li>
     *   <li><b>去重</b>：同一段视频重复上传是骗保最省事的手法，靠文件哈希 + 画面哈希两层拦</li>
     * </ol>
     * 不落盘保存视频本身，只留哈希与逐帧结论。
     */
    @PostMapping("/verify-video")
    public Map<String, Object> verifyVideo(@RequestParam("file") MultipartFile file,
                                           @RequestParam(value = "userId", required = false) String userId,
                                           @RequestParam(value = "scene", defaultValue = "INSURED") String scene,
                                           @RequestParam(value = "bizId", required = false) String bizId,
                                           @RequestParam(value = "operator", required = false) String operator,
                                           @RequestParam(value = "skipLiveness", defaultValue = "false") boolean skipLiveness)
            throws IOException {
        String uid = uid(userId);
        String sc = normScene(scene);
        long t0 = System.currentTimeMillis();

        // 评估员、护工的业务约定是拍照，不该出现在视频接口上。
        // 不硬性拦（免得业务方临时要试就被挡住），但留一条日志，方便发现接错了端。
        if (!"INSURED".equals(sc)) {
            log.warn("视频接口收到非参保人场景 scene={} userId={}，评估员/护工应走照片核验 /verify", sc, uid);
        }

        if (file == null || file.isEmpty()) {
            return ok(fail("请录制人脸视频"));
        }
        Map<String, Object> notYet = notEnrolled(uid);
        if (notYet != null) {
            return notYet;
        }
        long maxBytes = videoExtractor.maxBytes();
        if (file.getSize() > maxBytes) {
            // 文案跟着 1 分钟口径走（2026-11-05 起录 60 秒）。原来这里还写着「录制 3~5 秒」，
            // 用户按提示重录还是超，因为真正的原因是画质/码率，不是时长。
            return ok(fail("视频过大（" + (file.getSize() / 1024 / 1024) + "MB），请控制在 "
                    + (maxBytes / 1024 / 1024) + "MB 以内：把手机画质调到 720p，或提前按「结束」"));
        }
        byte[] bytes = file.getBytes();
        if (!VideoFrameExtractor.looksLikeVideo(bytes)) {
            return ok(fail("上传的不是视频文件，请现场录制（不要从相册选图片）"));
        }
        logUpload("视频核验", uid, file);
        FaceTemplateStore.Template tpl = templates.get(uid).orElseThrow();

        // 第一层去重：文件原样重传。放在抽帧之前，省掉一次解码。
        String videoHash = FrameHash.sha256Hex(bytes);
        VideoSeenStore.Seen dup = videoSeen.find(uid, videoHash, null);
        if (dup != null) {
            return ok(rejectDuplicate(uid, sc, bizId, operator, dup, videoHash, t0));
        }

        VideoFrameExtractor.ExtractResult ex;
        try {
            ex = videoExtractor.extract(bytes);
        } catch (VideoFrameExtractor.VideoException e) {
            return ok(fail(e.getMessage()));
        }

        // 抽出来的帧全部过一遍，才能挑出最清楚的 3 帧
        List<Frame> all = analyzeFrames(ex.frames(), tpl.embedding(), uid);
        // 16 帧抽完按清晰度挑 6 帧投票（2026-11-05 由 3 提到 6）。
        // 3 帧时一帧误判就翻转结论，6 帧要 3 帧才定，单帧偶然性被摊掉。
        List<Frame> picked = pickBest(all, 6);
        if (picked.isEmpty()) {
            Map<String, Object> data = fail(noUsableFrameReason(all));
            data.put("video", videoMeta(ex, videoHash, null, 0));
            return ok(data);
        }

        // 第二层去重：画面哈希。改容器、重新编码、剪掉首尾，文件哈希全变，画面没变。
        String frameHash = FrameHash.imageHash(picked.get(0).bytes);
        VideoSeenStore.Seen same = videoSeen.find(uid, null, frameHash);
        if (same != null) {
            return ok(rejectDuplicate(uid, sc, bizId, operator, same, videoHash, t0));
        }

        Map<String, Object> data = decide(picked, uid, sc, bizId, operator, skipLive(skipLiveness),
                "VIDEO", videoHash, false, t0);
        data.put("video", videoMeta(ex, videoHash, frameHash, picked.size()));

        // 同一画面出现在别人名下：不拒，但要让业务方看见。可能是换编号，也可能是代拍团伙。
        VideoSeenStore.Seen other = videoSeen.findOtherUser(uid, frameHash);
        if (other != null) {
            data.put("sharedWithOtherUser", other.userId());
            data.put("warning", "该画面与编号 " + other.userId() + " 的历史视频高度相似，建议抽查");
        }

        videoSeen.record(new VideoSeenStore.Seen(FaceVerifyLog.now(), uid, sc, bizId,
                videoHash, frameHash, ex.durationSec(), Boolean.TRUE.equals(data.get("pass"))));
        return ok(data);
    }

    /* ==================== 核验内部：照片与视频共用 ==================== */

    /** 一帧的中间结果。视频只是比照片多一步"从 8 帧里挑 3 帧"。 */
    private static final class Frame {
        final int index;
        final byte[] bytes;
        boolean decoded;
        int faceCount;
        boolean hasFace;
        LivenessResult live;
        boolean liveOk;
        double cosine = -1;
        boolean matchOk;
        FaceQuality quality;
        double score;

        Frame(int index, byte[] bytes) {
            this.index = index;
            this.bytes = bytes;
        }
    }

    private List<Frame> analyzeFrames(List<byte[]> images, float[] template, String uid) {
        List<Frame> out = new ArrayList<>(images.size());
        for (int i = 0; i < images.size(); i++) {
            Frame f = new Frame(i + 1, images.get(i));
            try {
                FaceAnalysis a = engine.analyze(f.bytes);
                f.decoded = true;
                f.faceCount = a.faceCount();
                f.hasFace = a.hasFace();
                if (f.hasFace) {
                    f.live = a.liveness();
                    f.liveOk = f.live != null && f.live.live();
                    f.cosine = engine.cosine(template, a.embedding());
                    f.matchOk = f.cosine >= matchThreshold;
                    f.quality = a.quality();
                }
            } catch (RuntimeException e) {
                log.warn("核验第 {} 帧解码失败 uid={}：{}", i + 1, uid, e.getMessage());
            }
            f.score = pickScore(f);
            out.add(f);
        }
        return out;
    }

    /**
     * 挑帧打分。视频里总有闭眼、转身、手挡住的帧，全拿去投票会白白拉低通过率。
     * <p>
     * 只看"脸够不够大、够不够清楚"，<b>不看相似度</b>——用相似度挑帧等于拿结论挑证据，
     * 会把"不像本人"的帧提前丢掉，骗保的人反而更容易过。
     */
    private static double pickScore(Frame f) {
        if (!f.hasFace || f.quality == null) {
            return 0;
        }
        FaceQuality q = f.quality;
        double s = Math.max(1, q.faceWidth()) * Math.min(Math.max(q.sharpness(), 1), 3000);
        if (!q.acceptable()) {
            s *= 0.3;
        }
        return s;
    }

    /** 取最清楚的 limit 帧，再按时间顺序放回去（便于事后按顺序看回放）。 */
    private static List<Frame> pickBest(List<Frame> frames, int limit) {
        return frames.stream()
                .filter(f -> f.hasFace)
                .sorted((a, b) -> Double.compare(b.score, a.score))
                .limit(limit)
                .sorted((a, b) -> Integer.compare(a.index, b.index))
                .toList();
    }

    /**
     * 统一判定。照片 1~3 张、视频挑出的 3 帧，走的是同一套规则 ——
     * 否则同一个人的同一张脸，从照片进来和从视频进来会得出不同结论，业务方没法解释。
     */
    private Map<String, Object> decide(List<Frame> frames, String uid, String sc, String bizId,
                                       String operator, boolean skipLiveness, String source,
                                       String videoHash, boolean duplicate, long t0) {
        int n = frames.size();
        String what = "VIDEO".equals(source) ? "视频画面" : "图片";

        List<Map<String, Object>> frameMaps = new ArrayList<>();
        int liveCount = 0;
        int matchCount = 0;
        /* 三档投票（2026-11-05）：强通过帧(>=match) 与 灰区帧(review~match) 分开数。
           原先只有一个 matchCount，灰区要么算过要么算不过，没有中间态。 */
        int strongCount = 0;
        int weakCount = 0;
        int decodedCount = 0;
        int scored = 0;
        double minCos = Double.MAX_VALUE;
        double maxCos = -Double.MAX_VALUE;
        double sumCos = 0;
        String firstFailReason = null;
        String worstQuality = null;

        for (Frame f : frames) {
            Map<String, Object> fm = new LinkedHashMap<>();
            fm.put("index", f.index);
            fm.put("decoded", f.decoded);
            if (f.decoded) {
                fm.put("faceCount", f.faceCount);
            }
            if (!f.decoded) {
                fm.put("message", what + "无法解码");
                frameMaps.add(fm);
                if (firstFailReason == null) {
                    firstFailReason = what + "无法解码，请重新拍摄";
                }
                continue;
            }
            decodedCount++;
            if (!f.hasFace) {
                fm.put("message", "未检测到人脸");
                frameMaps.add(fm);
                if (firstFailReason == null) {
                    firstFailReason = "未检测到人脸，请正对镜头";
                }
                continue;
            }

            if (f.liveOk) {
                liveCount++;
            }
            if (f.matchOk) {
                matchCount++;
                strongCount++;
            } else if (f.cosine >= reviewThreshold) {
                weakCount++;
            }
            minCos = Math.min(minCos, f.cosine);
            maxCos = Math.max(maxCos, f.cosine);
            sumCos += f.cosine;
            scored++;

            if (f.quality != null && !f.quality.acceptable()) {
                worstQuality = String.join("、", f.quality.warnings());
            }

            fm.put("message", "ok");
            fm.put("cosine", round(f.cosine));
            fm.put("similarityPct", Math.round(f.cosine * 1000) / 10.0);
            fm.put("matchPass", f.matchOk);
            fm.put("livenessPass", f.liveOk || skipLiveness || !engine.supportsLiveness());
            fm.put("liveness", livenessMap(f.live));
            fm.put("quality", qualityMap(f.quality));
            frameMaps.add(fm);

            if (!f.matchOk && firstFailReason == null) {
                firstFailReason = "人脸与底照不一致，请本人正对镜头重试";
            } else if (!f.liveOk && firstFailReason == null) {
                firstFailReason = "PRINT_ATTACK".equals(f.live == null ? "" : f.live.label())
                        ? "检出纸质照片，请本人现场拍摄" : "检出屏幕翻拍，请本人现场拍摄";
            }
        }

        // 一帧都没比出结果：要么全是坏图，要么全部没检出人脸，都直接返回，不要写"通过"
        if (scored == 0) {
            Map<String, Object> data = fail(firstFailReason == null ? what + "无法解码" : firstFailReason);
            data.put("frames", frameMaps);
            data.put("source", source);
            data.put("duplicate", duplicate);
            return data;
        }

        // 投票：过半通过即算通过（16 帧挑 6 帧时，6 帧需 3 帧；1 帧即单帧判定）
        boolean livenessSupported = engine.supportsLiveness();
        boolean livePass = skipLiveness || !livenessSupported || liveCount * 2 >= n;
        // 强通过：够得上「确定像」的帧过半
        boolean strongPass = strongCount * 2 >= n;
        // 弱通过：把灰区一起算进来过半 —— 放行，但打抽查标记
        boolean matchPass = (strongCount + weakCount) * 2 >= n;
        double avgCos = sumCos / scored;

        // 帧间离散度：只记录，不作为否决条件。
        // 最初设定 spread > 0.15 即判"混入不同来源"，实测立刻误伤：
        // 同一人在不同角度/光线下，余弦可以从 0.95 掉到 0.74（差 0.21），而老人换角度、戴镜、
        // 逆光恰恰是常态，用它能拦掉的正常请求远多于攻击。
        // 更关键的是它防不住本来想防的攻击：拿本人照片混帧时，照片也是同一个人，
        // 相似度反而更收敛。真正拦照片的是静默活体，不是这个指标。
        boolean consistent = true;
        double spread = 0;
        if (scored >= 2) {
            spread = maxCos - minCos;
            consistent = spread <= SPREAD_WARN;
        }
        // 二元判定：过 / 不过。业务上不设人工审核，所以没有"存疑"这一档，
        // 阈值本身就是唯一的调节手段 —— 放宽靠 match-threshold，活体那一关不动。
        // 活体是防翻拍的，放宽等于把骗保口子打开；相似度是防代拍的，
        // 放宽只是多放过几个不像的，权衡下来只能动后者。
        boolean pass = matchPass && livePass && decodedCount * 2 >= n;
        // 放行了，但没达到「确定像」：进抽查池，不卡人。
        // 这才是三档的意义 —— 老人不必因为分数偏低被退回重拍，监管也不必逐单看，
        // 只需要事后抽查这一小批。
        boolean review = pass && !strongPass;
        String decision = pass ? (review ? "REVIEW" : "PASS") : "REJECT";

        // 灰区放行的进抽查池。写失败不影响结论 —— 老人已经过完了，不能因为记账失败回头拒他。
        if (review) {
            reviews.record(new FaceReviewStore.Item(FaceVerifyLog.now(), uid, sc,
                    bizId == null ? "-" : bizId, avgCos, source, strongCount, weakCount, n));
        }

        String reason;
        if (!matchPass) {
            reason = firstFailReason != null ? firstFailReason : "人脸与底照不一致，请本人正对镜头重试";
        } else if (!livePass) {
            reason = firstFailReason != null ? firstFailReason : "活体未通过，请本人现场拍摄";
        } else if (decodedCount < n) {
            reason = "部分帧未能识别，请重新录制";
        } else if (review) {
            reason = "核验通过（相似度 " + round(avgCos) + " 处于灰区，已记录待抽查）";
        } else if (worstQuality != null) {
            reason = "核验通过（画质偏低：" + worstQuality + "）";
        } else if (!consistent) {
            reason = "核验通过（帧间差异偏大 " + round(spread) + "，建议下次注意光线一致）";
        } else {
            reason = "核验通过";
        }

        long cost = System.currentTimeMillis() - t0;
        Double cosineForLog = avgCos;
        Double liveScore = null;
        String liveLabel = null;
        for (Frame f : frames) {
            if (f.live != null) {
                liveScore = (double) f.live.liveScore();
                liveLabel = String.valueOf(f.live.label());
                break;
            }
        }
        verifyLog.append(new FaceVerifyLog.Entry(
                FaceVerifyLog.now(), uid, sc, bizId, operator,
                pass, cosineForLog, (double) matchThreshold, liveLabel, liveScore,
                worstQuality, reason, cost, source, videoHash, duplicate));
        log.info("核验 uid={} scene={} bizId={} 方式={} pass={} 帧数={} 活体过={} 比对过={} 耗时={}ms",
                uid, sc, bizId, source, pass, n, liveCount, matchCount, cost);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("pass", pass);
        // 三态结论：PASS 直接放行 / REVIEW 放行但抽查 / REJECT 拒绝。
        // 不要让它从 pass 反推 —— pass 只有两个值，反推会丢掉"抽查"这一档。
        data.put("decision", decision);
        data.put("review", review);
        data.put("reason", reason);
        data.put("userId", uid);
        data.put("scene", sc);
        data.put("bizId", bizId == null ? "-" : bizId);
        data.put("operator", operator == null ? "-" : operator);
        data.put("source", source);
        data.put("duplicate", duplicate);
        data.put("enrolled", true);
        templates.get(uid).ifPresent(t -> {
            data.put("templateVersion", t.version());
            data.put("templateAt", t.createdAt());
        });
        data.put("frames", frameMaps);
        data.put("frameCount", n);
        data.put("decodedCount", decodedCount);
        data.put("liveCount", liveCount);
        data.put("matchCount", matchCount);
        data.put("cosine", cosineForLog == null ? null : round(avgCos));
        data.put("similarityPct", cosineForLog == null ? null : Math.round(avgCos * 1000) / 10.0);
        data.put("minCosine", minCos == Double.MAX_VALUE ? null : round(minCos));
        data.put("spread", round(spread));
        data.put("consistent", consistent);
        data.put("threshold", matchThreshold);
        data.put("reviewThreshold", reviewThreshold);
        data.put("strongCount", strongCount);
        data.put("weakCount", weakCount);
        data.put("matchPass", matchPass);
        data.put("strongPass", strongPass);
        data.put("livenessPass", livePass);
        data.put("livenessSkipped", skipLiveness);
        data.put("engine", engine.name());
        data.put("costMs", cost);
        // 2026-11-05：核验结论附一张签名票。主后端拿不到票就不知道这个分数是不是本服务给的，
        // 只能盲信前端上报的数字。票绑定 userId/scene/bizId，改一个字节即失效。
        data.put("ticket", tickets.issue(uid, sc, bizId, decision, cosineForLog));
        return data;
    }

    /** 重复视频直接拒：不比对、不判活体，但同样留痕。 */
    private Map<String, Object> rejectDuplicate(String uid, String sc, String bizId, String operator,
                                                VideoSeenStore.Seen seen, String videoHash, long t0) {
        String reason = "该视频已用于 " + seen.at() + " 的核验，请现场重新录制";
        Map<String, Object> data = fail(reason);
        data.put("duplicate", true);
        data.put("duplicateOf", seen.at());
        data.put("duplicateBizId", seen.bizId());
        data.put("source", "VIDEO");
        // 重复视频也要给票：不给的话主后端无法区分「核验被拒」和「压根没核验」，
        // 前者要留痕、后者要拦截，两者的处理不一样。
        data.put("ticket", tickets.issue(uid, sc, bizId, false, null));
        verifyLog.append(new FaceVerifyLog.Entry(FaceVerifyLog.now(), uid, sc, bizId, operator,
                false, null, (double) matchThreshold, "SKIPPED", null, null, reason,
                System.currentTimeMillis() - t0, "VIDEO", videoHash, true));
        log.info("视频重复 uid={} 命中 {} 单据={}", uid, seen.at(), seen.bizId());
        return data;
    }

    private Map<String, Object> videoMeta(VideoFrameExtractor.ExtractResult ex, String videoHash,
                                          String frameHash, int used) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("backend", ex.backend());
        v.put("durationSec", round(ex.durationSec()));
        v.put("width", ex.width());
        v.put("height", ex.height());
        v.put("codec", ex.codec());
        v.put("extractedFrames", ex.frames().size());
        v.put("usedFrames", used);
        v.put("videoHash", videoHash);
        v.put("frameHash", frameHash);
        return v;
    }

    /** 一帧都用不上时，得告诉用户到底是"没脸"还是"解不开"，否则现场只会反复重录。 */
    private static String noUsableFrameReason(List<Frame> all) {
        boolean anyDecoded = false;
        for (Frame f : all) {
            if (f.decoded) {
                anyDecoded = true;
            }
        }
        if (!anyDecoded) {
            return "视频画面无法解码，请重新录制";
        }
        for (Frame f : all) {
            if (f.decoded && !f.hasFace) {
                return "视频中未检测到人脸，请正对镜头、保证光线充足";
            }
        }
        return "视频可用画面不足，请重新录制";
    }

    private Map<String, Object> notEnrolled(String uid) {
        if (templates.exists(uid)) {
            return null;
        }
        Map<String, Object> data = fail("该人员尚未建档，请先完成建档采集");
        data.put("enrolled", false);
        data.put("needEnroll", true);
        return ok(data);
    }

    private String normScene(String scene) {
        return SCENES.contains(scene) ? scene : "INSURED";
    }

    /* ==================== 内部 ==================== */

    /**
     * 解析被核验人。
     *
     * <p>空值直接抛 {@link MissingUserIdException}，由下面的 {@code @ExceptionHandler}
     * 转成统一返回体 —— 六个接口都不用各自判一次，也不会漏掉任何一个。
     */
    private String uid(String userId) {
        if (userId == null || userId.isBlank()) {
            throw new MissingUserIdException();
        }
        return userId.trim();
    }

    /**
     * 调用方要跳活体 + 本环境允许跳，才真的跳。
     *
     * <p>两个条件缺一不可。参数在接口上保留着，是为了不破坏既有调用方（尤其是采集工具），
     * 但「允许跳」这件事只能由服务端配置决定，不能由请求方决定。
     */
    private boolean skipLive(boolean requested) {
        if (!requested) {
            return false;
        }
        if (!allowSkipLiveness) {
            log.warn("收到 skipLiveness=true，但本环境未开启 face.mp.allow-skip-liveness，已忽略（活体照常判定）");
            return false;
        }
        log.warn("skipLiveness=true 生效：本次跳过活体判定，仅限调试环境");
        return true;
    }

    /** userId 缺失。单独一个异常类型，避免把其它参数错误也归成「缺 userId」。 */
    private static class MissingUserIdException extends RuntimeException {
        MissingUserIdException() {
            super("缺少 userId：不知道核验的是谁。请退出重登后再试，若仍失败请联系管理员");
        }
    }

    /**
     * 缺 userId 的统一出口。
     *
     * <p>返回 HTTP 200 + {@code pass=false}，跟其它业务失败同一种形状，
     * 前端 {@code handleBody} 不用为它写特殊分支 —— 直接展示 reason 即可。
     */
    @ExceptionHandler(MissingUserIdException.class)
    public Map<String, Object> onMissingUserId(MissingUserIdException e) {
        Map<String, Object> data = fail(e.getMessage());
        data.put("needLogin", true);
        log.warn("请求缺少 userId，已拒绝：{}", e.getMessage());
        return ok(data);
    }

    private Map<String, Object> fail(String reason) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("pass", false);
        data.put("decision", "REJECT");
        data.put("reason", reason);
        return data;
    }

    private Map<String, Object> qualityMap(FaceQuality q) {
        if (q == null) {
            return null;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("brightness", round(q.brightness()));
        m.put("sharpness", round(q.sharpness()));
        m.put("faceWidth", q.faceWidth());
        m.put("warnings", q.warnings());
        m.put("acceptable", q.acceptable());
        return m;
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

    private String labelCn(LivenessResult r) {
        if (r == null) {
            return "无活体结果";
        }
        return switch (String.valueOf(r.label())) {
            case "PRINT_ATTACK" -> "疑似纸质照片";
            case "REPLAY_ATTACK" -> "疑似屏幕翻拍";
            case "SPOOF" -> "疑似攻击";
            default -> "活体分 " + round(r.liveScore());
        };
    }

    private void logUpload(String stage, String uid, MultipartFile file) {
        try {
            byte[] head = new byte[16];
            int n;
            try (java.io.InputStream in = file.getInputStream()) {
                n = in.readNBytes(head, 0, head.length);
            }
            byte[] real = java.util.Arrays.copyOf(head, Math.max(n, 0));
            log.info("{}上传 uid={} name={} type={} size={}KB 真实格式={}",
                    stage, uid, file.getOriginalFilename(), file.getContentType(),
                    file.getSize() / 1024, ImageFormat.describe(real));
        } catch (IOException e) {
            log.warn("读取上传文件头失败: {}", e.getMessage());
        }
    }

    private double round(double v) {
        return Math.round(v * 10000d) / 10000d;
    }

    /**
     * 读图片真实像素尺寸。手机竖拍常是「像素横向存储 + EXIF 标 90 度」，
     * 解码端不处理 EXIF 就会拿到一张躺倒的脸 —— YuNet 直接检不出。
     * 宽 &gt; 高 但画面上明明是竖图，基本就是这个原因。
     */
    private String describeSize(byte[] bytes) {
        try (java.io.ByteArrayInputStream in = new java.io.ByteArrayInputStream(bytes)) {
            java.awt.image.BufferedImage bi = javax.imageio.ImageIO.read(in);
            if (bi == null) {
                return "解码失败(格式=" + ImageFormat.describe(bytes) + ")";
            }
            return bi.getWidth() + "x" + bi.getHeight();
        } catch (Exception e) {
            return "读取失败:" + e.getMessage();
        }
    }

    /**
     * 检测失败时把服务端真正收到的字节落盘，采集期专用排查手段。
     * <p>
     * 页面预览用的是原图，上传的可能是压缩后的另一份，光看手机屏幕永远对不上账。
     * 目录里全是真实人脸，上线前必须删掉并去掉这段调用。
     */
    private String dumpDebugImage(String uid, String pose, byte[] bytes) {
        try {
            java.nio.file.Path dir = java.nio.file.Path.of("调试图");
            java.nio.file.Files.createDirectories(dir);
            java.nio.file.Path p = dir.resolve(uid + "-" + pose + "-" + System.currentTimeMillis() + ".jpg");
            java.nio.file.Files.write(p, bytes);
            return p.toAbsolutePath().toString();
        } catch (Exception e) {
            return "落盘失败:" + e.getMessage();
        }
    }


    /**
     * 动作活体出题：随机出「眨眨眼」或「摇摇头」（2026-12-30）。
     * <p>
     * 小程序人脸采集建档与真实照片采集页共用：做完动作通过才发一次性令牌，
     * 小程序 {@code /enroll(source=SELF)} 必须带令牌才落盘。
     */
    @GetMapping("/action-liveness/challenge")
    public Map<String, Object> actionChallenge() {
        return ok(actionLiveness.challenge());
    }

    /**
     * 动作活体判定（多文件 multipart，采集页用）：连续多帧逐帧验静默活体 + 动作完成。
     * <p>
     * 任一面具/翻拍/无人脸帧直接拒；动作指标与逐帧明细一并返回便于调阈值。
     */
    @PostMapping("/action-liveness/verify")
    public Map<String, Object> actionVerify(@RequestParam("action") String action,
                                            @RequestParam("frames") List<MultipartFile> frames) {
        long t0 = System.currentTimeMillis();
        if (frames == null || frames.isEmpty()) {
            return ok(fail("没有收到动作帧，请重试"));
        }
        List<byte[]> images = new ArrayList<>();
        for (MultipartFile f : frames) {
            if (f == null || f.isEmpty()) {
                return ok(fail("动作帧为空，请重试"));
            }
            try {
                images.add(f.getBytes());
            } catch (IOException e) {
                return ok(fail("读取动作帧失败，请重试"));
            }
        }
        return actionResult(action, images, t0);
    }

    /**
     * 动作活体判定（JSON + base64 帧，小程序用）。
     * <p>
     * uni.uploadFile 一次只能传一个文件，小程序相机逐帧取到的是本地临时路径，
     * 读成 base64 后一次 POST 发过来，判定口径与 multipart 版本完全一致。
     * 请求体：{@code {"action":"BLINK","frames":["/9j/4AAQ...", ...]}}。
     */
    @PostMapping("/action-liveness/verify-json")
    public Map<String, Object> actionVerifyJson(@RequestBody Map<String, Object> body) {
        long t0 = System.currentTimeMillis();
        String action = body == null || body.get("action") == null ? "" : String.valueOf(body.get("action"));
        Object raw = body == null ? null : body.get("frames");
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return ok(fail("没有收到动作帧，请重试"));
        }
        List<byte[]> images = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof String s) || s.isBlank()) {
                return ok(fail("动作帧为空，请重试"));
            }
            try {
                String b64 = s.trim();
                int comma = b64.indexOf(',');
                if (b64.startsWith("data:image/") && comma > 0) {
                    b64 = b64.substring(comma + 1);
                }
                images.add(Base64.getDecoder().decode(b64));
            } catch (IllegalArgumentException e) {
                return ok(fail("动作帧格式错误，请重试"));
            }
        }
        return actionResult(action, images, t0);
    }

    /**
     * 流式动作活体：开始会话（2026-12-31）。
     * <p>
     * 与一次性收 10 帧的 /verify-json 相比，逐帧送入、动作一旦成立立即判定通过并结束，
     * 用户只需做一次动作，不用为了填满固定窗口反复眨眼/摇头（反复眨眼会拉低睁眼基线反而失败）。
     */
    @PostMapping("/action-liveness/stream/start")
    public Map<String, Object> actionStreamStart() {
        return ok(actionLiveness.startStream());
    }

    /**
     * 流式动作活体：送入一帧并立即判定。
     * 请求体：{@code {"sessionId":"...","frame":"/9j/4AAQ..."}}。
     * 返回 done=false 继续送帧；done=true 时带 pass/reason/detail/frames，通过则附 actionToken。
     */
    @PostMapping("/action-liveness/stream/frame")
    public Map<String, Object> actionStreamFrame(@RequestBody Map<String, Object> body) {
        long t0 = System.currentTimeMillis();
        if (body == null) {
            return ok(fail("没有收到动作帧，请重试"));
        }
        String sessionId = body.get("sessionId") == null ? "" : String.valueOf(body.get("sessionId"));
        String raw = body.get("frame") == null ? "" : String.valueOf(body.get("frame"));
        if (raw.isBlank()) {
            return ok(fail("动作帧为空，请重试"));
        }
        byte[] image;
        try {
            String b64 = raw.trim();
            int comma = b64.indexOf(',');
            if (b64.startsWith("data:image/") && comma > 0) {
                b64 = b64.substring(comma + 1);
            }
            image = Base64.getDecoder().decode(b64);
        } catch (IllegalArgumentException e) {
            return ok(fail("动作帧格式错误，请重试"));
        }
        Map<String, Object> data = actionLiveness.streamFrame(sessionId, image);
        if (Boolean.TRUE.equals(data.get("done")) && Boolean.TRUE.equals(data.get("pass"))
                && data.get("actionToken") == null) {
            Object act = data.get("action");
            if (act != null && !String.valueOf(act).isBlank()) {
                data.put("actionToken", actionTokens.issue(String.valueOf(act)));
            }
        }
        data.put("costMs", System.currentTimeMillis() - t0);
        return ok(data);
    }

    /**
     * 动作通过后的「正脸照」单帧检查（2026-12-31）。
     * <p>
     * 动作成立那一刻头往往还偏着（摇头刚结束）或闭着眼（眨眼），直接抓帧会得到歪脸照。
     * 前端通过后停留约 2 秒让用户回正脸，期间逐帧调本接口，按返回的 yaw / 睁眼 / 静默活体
     * 挑出最正脸的一帧当采集照；本接口无状态，不签发令牌。
     * 请求体：{@code {"frame":"/9j/4AAQ..."}}。
     */
    @PostMapping("/action-liveness/front-check")
    public Map<String, Object> actionFrontCheck(@RequestBody Map<String, Object> body) {
        String raw = body == null || body.get("frame") == null ? "" : String.valueOf(body.get("frame"));
        if (raw.isBlank()) {
            return ok(fail("没有收到采集帧，请重试"));
        }
        byte[] image;
        try {
            String b64 = raw.trim();
            int comma = b64.indexOf(',');
            if (b64.startsWith("data:image/") && comma > 0) {
                b64 = b64.substring(comma + 1);
            }
            image = Base64.getDecoder().decode(b64);
        } catch (IllegalArgumentException e) {
            return ok(fail("采集帧格式错误，请重试"));
        }
        return ok(actionLiveness.checkFront(image));
    }

    /** 流式动作活体：取消会话（弹层关闭/取消时清理服务端会话）。 */
    @PostMapping("/action-liveness/stream/cancel")
    public Map<String, Object> actionStreamCancel(@RequestBody Map<String, Object> body) {
        String sessionId = body == null || body.get("sessionId") == null ? "" : String.valueOf(body.get("sessionId"));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("cancelled", actionLiveness.cancelStream(sessionId));
        return ok(data);
    }

    private Map<String, Object> actionResult(String action, List<byte[]> images, long t0) {
        ActionLivenessResult r = actionLiveness.evaluate(action, images);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("pass", r.pass());
        data.put("decision", r.pass() ? "PASS" : "REJECT");
        data.put("action", r.action());
        data.put("reason", r.reason());
        data.put("detail", r.detail());
        data.put("frames", ActionLivenessService.frameMaps(r));
        if (r.pass()) {
            data.put("actionToken", actionTokens.issue(r.action()));
        }
        data.put("costMs", System.currentTimeMillis() - t0);
        return ok(data);
    }

    private Map<String, Object> ok(Object data) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", 200);
        m.put("msg", "ok");
        m.put("data", data);
        return m;
    }
}
