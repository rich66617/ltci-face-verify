package com.ltci.face.engine.model;

import java.util.List;

/**
 * 多帧动作活体结论。
 *
 * @param action 随机下发的动作：BLINK / SHAKE_HEAD
 * @param pass   静默活体与动作是否都通过
 * @param reason 给前端展示的文案
 * @param detail 判据摘要（供留痕与调阈值）
 * @param frames 逐帧指标
 */
public record ActionLivenessResult(
        String action,
        boolean pass,
        String reason,
        String detail,
        List<ActionFrame> frames
) {
}
