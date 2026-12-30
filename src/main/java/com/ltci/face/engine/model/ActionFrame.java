package com.ltci.face.engine.model;

/**
 * 动作活体单帧分析结果。
 *
 * @param faceCount   检出人脸数
 * @param yaw         头部左右偏转指标：(鼻尖x - 两眼中点x) / 眼距，正脸接近 0，左右转头正负分离
 * @param eyeOpenLeft 左眼睁眼概率 0~1，-1 表示不可用
 * @param eyeOpenRight 右眼睁眼概率 0~1，-1 表示不可用
 * @param liveness    静默活体结果
 * @param quality     质量评估
 * @param costMs      单帧耗时
 */
public record ActionFrame(
        int faceCount,
        double yaw,
        float eyeOpenLeft,
        float eyeOpenRight,
        LivenessResult liveness,
        FaceQuality quality,
        long costMs
) {
    public static ActionFrame empty(long costMs) {
        return new ActionFrame(0, 0, -1f, -1f, null, null, costMs);
    }

    public boolean hasFace() {
        return faceCount > 0 && liveness != null;
    }

    /** 双眼睁眼概率均值；任一眼不可用返回 -1。 */
    public double eyeOpen() {
        if (eyeOpenLeft < 0 || eyeOpenRight < 0) {
            return -1;
        }
        return (eyeOpenLeft + eyeOpenRight) / 2d;
    }
}
