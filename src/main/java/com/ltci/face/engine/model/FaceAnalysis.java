package com.ltci.face.engine.model;

/**
 * 单张图片的人脸分析结果。
 *
 * @param faceCount   检测到的人脸数量
 * @param box         最大人脸的边界框 [x, y, w, h]，无人脸时为 null
 * @param detectScore 检测置信度 0~1
 * @param quality     质量评估
 * @param embedding   特征向量（SFace 为 128 维），无人脸时为 null
 * @param liveness    静默活体结果，无人脸或引擎不支持时为 null
 * @param costMs      处理耗时（毫秒）
 */
public record FaceAnalysis(
        int faceCount,
        int[] box,
        float detectScore,
        FaceQuality quality,
        float[] embedding,
        LivenessResult liveness,
        long costMs
) {
    public static FaceAnalysis empty(long costMs) {
        return new FaceAnalysis(0, null, 0f, null, null, null, costMs);
    }

    public boolean hasFace() {
        return faceCount > 0 && embedding != null;
    }
}
