package com.ltci.face.engine;

import com.ltci.face.engine.model.ActionFrame;
import com.ltci.face.engine.model.FaceAnalysis;
import com.ltci.face.engine.model.IdCardFaceComparison;
import com.ltci.face.engine.model.LivenessResult;

/**
 * 人脸引擎抽象。
 * <p>
 * 业务层只依赖本接口，不直接依赖任何具体算法库。
 * 当前实现：{@code OpenCvSFaceEngine}（YuNet + SFace，Apache 2.0）。
 * 备选实现：SeetaFace6（BSD-3，提供静默活体与质量评估，后续接入时新增实现类即可，业务代码不动）。
 */
public interface FaceEngine {

    /** 引擎标识，用于接口返回与日志，例如 opencv-sface / seetaface6。 */
    String name();

    /** 引擎是否就绪（模型是否加载成功）。 */
    boolean isReady();

    /** 是否具备人脸活体检测能力。 */
    boolean supportsLiveness();

    /**
     * 单张图片分析：检测人脸 + 质量评估 + 提取特征。
     *
     * @param imageBytes 原始图片字节（jpg/png）
     * @return 分析结果；未检测到人脸时 faceCount = 0，embedding 为 null
     */
    FaceAnalysis analyze(byte[] imageBytes);

    /**
     * 两个特征向量的余弦相似度，取值 [-1, 1]，越大越像。
     */
    float cosine(float[] a, float[] b);

    /**
     * 活体检测。当前实现不具备该能力时返回 supported = false。
     */
    LivenessResult liveness(byte[] imageBytes);

    /**
     * 手持身份证照片中「证件小头像 vs 举证人本人脸」的辅助相似度（2026-12-30）。
     *
     * <p>只作辅助留痕，不自动拦截、不写「人证一致」结论；检不出证件小头像时
     * 返回 {@code NO_ID_FACE}，由前端明确提示「证件头像无法识别」。
     *
     * @param imageBytes      同一张手持身份证照片
     * @param personEmbedding 本人脸特征（通常取同一张照片中最大的那张脸）
     */
    IdCardFaceComparison compareIdCardFace(byte[] imageBytes, float[] personEmbedding);

    /** 是否具备「睁眼/闭眼」微分类能力（动作活体中的眨眼判定依赖它）。 */
    boolean supportsBlink();

    /**
     * 动作活体单帧分析：YuNet 5 点（头部偏转 + 眼部 ROI）+ MiniFASNet 静默活体 + OCEC 睁眼概率。
     * 不提 SFace 特征，比 analyze 更轻，适合连续多帧采集。
     */
    ActionFrame analyzeAction(byte[] imageBytes);
}
