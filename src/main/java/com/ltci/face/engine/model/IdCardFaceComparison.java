package com.ltci.face.engine.model;

/**
 * 手持身份证照片里「证件小头像 vs 举证人本人脸」的辅助相似度结果（2026-12-30）。
 *
 * <p><b>定位：辅助留痕，不是身份认证结论。</b>
 * 即使算出了较高相似度，也只能说明「卡上印的脸像本人」，证明不了证件真伪、
 * 也证明不了卡上姓名/身份证号属于这个人；检不出证件小头像时明确返回
 * {@code NO_ID_FACE}，不猜、不补零、不出结论。
 *
 * @param status       COMPARED 已算出辅助相似度 / NO_ID_FACE 证件头像无法识别 / UNAVAILABLE 引擎或特征不可用
 * @param cosine       SFace 余弦相似度，仅 COMPARED 时有值
 * @param idFaceWidth  证件小头像在精检图中的宽度（像素），便于排查小脸是否过小
 * @param note         给人看的中文说明，明确「仅供参考」
 */
public record IdCardFaceComparison(String status, Double cosine, int idFaceWidth, String note) {

    public static IdCardFaceComparison unavailable(String note) {
        return new IdCardFaceComparison("UNAVAILABLE", null, 0, note);
    }

    public static IdCardFaceComparison noIdFace() {
        return new IdCardFaceComparison("NO_ID_FACE", null, 0, "证件头像无法识别，请人工核对");
    }
}
