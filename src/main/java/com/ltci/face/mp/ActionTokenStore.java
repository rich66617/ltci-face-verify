package com.ltci.face.mp;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 小程序人脸采集「动作活体通过」一次性令牌（2026-12-30）。
 *
 * <p><b>为什么需要</b>：动作活体判定（{@code /action-liveness/verify}）和建档落盘（{@code /enroll}）
 * 是两次请求。如果只靠前端自己记住「刚才过了」，任何人直接调 /enroll 就绕过了眨眼/摇头。
 * 服务端在动作通过后发一张一次性令牌，/enroll 校验并当场销毁，才能做到
 * 「先做动作、通过才存采集照片」。
 *
 * <p>令牌只绑定动作类型与有效期，不含人脸信息；5 分钟过期、用过即焚。
 * 8090 单实例部署，内存存储即可，重启后令牌自然失效，用户重新做一次动作。
 */
@Component
public class ActionTokenStore {

    private static final long TTL_MS = 5 * 60 * 1000L;

    private final Map<String, Entry> tokens = new ConcurrentHashMap<>();

    /** 动作通过后签发令牌。 */
    public String issue(String action) {
        purgeExpired();
        String token = UUID.randomUUID().toString().replace("-", "");
        tokens.put(token, new Entry(action, System.currentTimeMillis() + TTL_MS));
        return token;
    }

    /**
     * 校验并消费令牌。无论建档最终成败，令牌都只消费一次，不能复用。
     *
     * @return 通过的动作类型；令牌无效/过期/被人用过则返回 null
     */
    public String consume(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        Entry e = tokens.remove(token);
        if (e == null) {
            return null;
        }
        if (System.currentTimeMillis() > e.expiresAt()) {
            return null;
        }
        return e.action();
    }

    private void purgeExpired() {
        long now = System.currentTimeMillis();
        tokens.entrySet().removeIf(e -> now > e.getValue().expiresAt());
    }

    private record Entry(String action, long expiresAt) {
    }
}
