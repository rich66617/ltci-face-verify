package com.ltci.face.web;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 统一异常 → JSON。手机端（尤其安卓第三方浏览器）上传失败时，如果后台返回 HTML 500，
 * 前端 {@code resp.json()} 会直接抛错，页面只能显示"网络异常"，排查成本很高。
 * 这里保证任何失败都以 {code, msg, data} 结构返回，前端能显示真实原因。
 */
@RestControllerAdvice
public class FaceExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(FaceExceptionHandler.class);

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public Map<String, Object> tooLarge(MaxUploadSizeExceededException e) {
        log.warn("上传超限: {}", e.getMessage());
        return wrap(413, "图片超过服务端上限，请重拍或降低相机分辨率");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public Map<String, Object> badRequest(IllegalArgumentException e) {
        log.warn("请求参数错误: {}", e.getMessage());
        return wrap(400, e.getMessage() == null ? "请求参数有误" : e.getMessage());
    }

    @ExceptionHandler(Exception.class)
    public Map<String, Object> any(Exception e) {
        log.error("接口异常", e);
        return wrap(500, "服务端处理失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
    }

    private Map<String, Object> wrap(int code, String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("msg", msg);
        m.put("data", null);
        return m;
    }
}
