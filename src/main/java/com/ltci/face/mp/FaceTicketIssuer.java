package com.ltci.face.mp;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 人脸核验票据签发（2026-11-05 新增）
 *
 * <p><b>为什么要有这张票</b>：核验结果现在是「8090 算完 → 交给前端 → 前端报给主后端」。
 * 主后端只看到一串数字（{@code similarity=98}），没有任何办法确认这串数字真的出自 8090，
 * 而不是前端随手写的、或者抓包改的。等于把「是不是本人」的判定权交给了客户端。
 *
 * <p>签发一张带 HMAC 签名的票，主后端验签通过才认这个分数，改一个字节就会失效。
 * 票里绑定了 userId / scene / bizId，所以拿 A 的票去投 B 也不行。
 *
 * <p><b>票里不放敏感信息</b>：只有人员标识、场景、单号、结论、相似度、时间戳，
 * 没有特征向量、没有图像。Base64 不是加密，别往里塞不该外露的东西。
 *
 * <p>格式：{@code base64url(payload) + "." + hex(hmacSha256(payload))}
 * <br>payload：{@code v1|userId|scene|bizId|PASS|0.9876|iat|exp|jti}
 *
 * <p><b>结论是三态（2026-11-05 改）</b>：{@code PASS} 直接放行、{@code REVIEW} 放行但进抽查池、
 * {@code REJECT} 拒绝。原先只有 PASS/REJECT，灰区只能二选一，放宽放水、收紧投诉。
 * 主后端把 PASS 和 REVIEW 都当"过"，但会记下 review 标记供事后抽查。
 *
 * @author ltci
 */
@Component
public class FaceTicketIssuer
{
    private static final Logger log = LoggerFactory.getLogger(FaceTicketIssuer.class);

    private static final String VERSION = "v1";

    /** 占位默认值：两边不一致会导致全部核验被拒，正式环境必须用同一串密钥覆盖 */
    private static final String DEFAULT_SECRET = "ltci-face-ticket-2026-change-me";

    /**
     * 签票密钥。
     *
     * <p>仓库里不再给默认值（2026-11-06）：密钥写进代码等于没有密钥，
     * 任何人拿到源码都能自己造一张「核验通过」的票，706 行的四道校验全部白做。
     * 本机填 application-local.yml，生产用环境变量 FACE_TICKET_SECRET。
     */
    @Value("${face.ticket.secret:}")
    private String secret;

    /** 票据有效期（秒）。主后端收到时要求 exp 未过，且 jti 未被消费过 */
    @Value("${face.ticket.ttl-seconds:300}")
    private long ttlSeconds;

    /** 关掉签票：返回 null，返回体里就没有 ticket 字段，主后端在非强制模式下照旧 */
    @Value("${face.ticket.enabled:true}")
    private boolean enabled;

    /**
     * 启动自检：密钥没配就拒绝启动。
     *
     * <p>宁可起不来，也不要静默用空密钥签票 —— 空密钥签出来的票，
     * 任何拿到代码的人都能伪造，而且日志里一切正常，只有真出事才会发现。
     *
     * <p>{@code face.ticket.enabled=false} 时跳过：那是明确「不要票」的配置，不需要密钥。
     */
    @jakarta.annotation.PostConstruct
    void checkSecret()
    {
        if (!enabled)
        {
            log.warn("人脸票据签发已关闭（face.ticket.enabled=false）：主后端若仍是强制验票模式，所有核验都会被拒");
            return;
        }
        if (secret == null || secret.isBlank())
        {
            throw new IllegalStateException("face.ticket.secret 未配置，拒绝启动。"
                    + "请在 application-local.yml（不入库）或环境变量 FACE_TICKET_SECRET 里配置，"
                    + "且必须与主后端 ltci.face.ticket-secret 完全一致");
        }
        if (DEFAULT_SECRET.equals(secret))
        {
            log.warn("face.ticket.secret 仍在使用旧的公开默认值，任何人都能伪造成票据，正式环境务必换掉");
        }
    }

    /**
     * 签发。
     *
     * @param userId 被核验人（mpUserId）
     * @param scene  WORKER / ASSESSOR / INSURED
     * @param bizId  业务单号，可为空（用 "-" 占位，主后端按 "-" 与空等价处理）
     * @param pass   核验结论
     * @param cosine 余弦相似度 0~1，未算出时传 null（票里落 -1，主后端不拿它当分数用）
     */
    public String issue(String userId, String scene, String bizId, boolean pass, Double cosine)
    {
        return issue(userId, scene, bizId, pass ? "PASS" : "REJECT", cosine);
    }

    /**
     * 三态签发。
     *
     * @param decision PASS / REVIEW / REJECT。REVIEW 表示放行但需抽查，
     *                 主后端会把它当"过"处理，同时记 review 标记。
     */
    public String issue(String userId, String scene, String bizId, String decision, Double cosine)
    {
        if (!enabled)
        {
            return null;
        }
        if (isBlank(userId))
        {
            // 没有 userId 的核验本来就不该签发：主后端无法把票绑定到人，等于一张万能票
            log.warn("票据未签发：userId 为空，scene={} bizId={}", scene, bizId);
            return null;
        }
        // 只认三种结论，传进来的其它值一律按拒绝处理 —— 宁可拒也不签发一张语义不明的票
        String d = isBlank(decision) ? "REJECT" : decision.trim().toUpperCase();
        if (!"PASS".equals(d) && !"REVIEW".equals(d) && !"REJECT".equals(d))
        {
            log.warn("票据结论非法 decision={}，按 REJECT 签发", decision);
            d = "REJECT";
        }
        long now = System.currentTimeMillis() / 1000L;
        String payload = String.join("|",
                VERSION,
                userId,
                isBlank(scene) ? "UNKNOWN" : scene,
                isBlank(bizId) ? "-" : bizId,
                d,
                cosine == null ? "-1" : String.format(java.util.Locale.ROOT, "%.4f", cosine),
                String.valueOf(now),
                String.valueOf(now + ttlSeconds),
                UUID.randomUUID().toString().replace("-", ""));
        String body = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
        return body + "." + hmac(body);
    }

    private String hmac(String body)
    {
        try
        {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] raw = mac.doFinal(body.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(raw.length * 2);
            for (byte b : raw)
            {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        }
        catch (Exception e)
        {
            // 签不出来就不给票：主后端强制模式下会拒掉这次核验，宁可失败也不发未签名的票
            throw new IllegalStateException("票据签发失败", e);
        }
    }

    /** 常量时间比较，避免按字节短路泄露签名前缀 */
    static boolean safeEquals(String a, String b)
    {
        if (a == null || b == null || a.length() != b.length())
        {
            return false;
        }
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean isBlank(String s)
    {
        return s == null || s.trim().isEmpty();
    }
}
