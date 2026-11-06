package com.ltci.face.engine.model;

import java.util.List;

/**
 * 人脸质量评估。护工上门场景常见的问题是逆光、糊图、人脸过小，
 * 这些在特征提取之前就该拦掉，否则比对结果不可信。
 *
 * @param brightness 灰度均值，0~255，过低为逆光/昏暗
 * @param sharpness  拉普拉斯方差，越大越清晰，低于 100 通常偏糊
 * @param faceWidth  人脸框宽度（像素）
 * @param warnings   质量告警文案，可直接透给前端做提示
 */
public record FaceQuality(
        double brightness,
        double sharpness,
        int faceWidth,
        List<String> warnings
) {
    public boolean acceptable() {
        return warnings.isEmpty();
    }
}
