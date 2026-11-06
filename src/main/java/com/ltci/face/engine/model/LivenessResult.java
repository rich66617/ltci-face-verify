package com.ltci.face.engine.model;

/**
 * 活体检测结果。
 * <p>
 * 三分类（print / live / replay），liveScore 为活体类别概率，双模型融合后取值 0~1。
 *
 * @param supported   当前引擎是否具备活体能力
 * @param live        是否判定为活体（supported 为 false 时无意义）
 * @param liveScore   活体概率 0~1，越大越像真人
 * @param printScore  纸质照片攻击概率
 * @param replayScore 屏幕翻拍/视频回放攻击概率
 * @param reason      说明，未支持时给出原因
 */
public record LivenessResult(
        boolean supported,
        boolean live,
        float liveScore,
        float printScore,
        float replayScore,
        String reason
) {
    public static LivenessResult unsupported(String reason) {
        return new LivenessResult(false, false, 0f, 0f, 0f, reason);
    }

    public static LivenessResult of(boolean live, float liveScore, float printScore, float replayScore, String reason) {
        return new LivenessResult(true, live, liveScore, printScore, replayScore, reason);
    }

    /** 攻击类型标签，用于日志与审计留痕。 */
    public String label() {
        if (!supported) {
            return "UNSUPPORTED";
        }
        if (live) {
            return "LIVE";
        }
        return printScore >= replayScore ? "PRINT_ATTACK" : "REPLAY_ATTACK";
    }
}
