package com.ltci.face.engine;

import com.ltci.face.engine.model.FaceAnalysis;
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
}
