package com.ltci.face.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 跨域配置。
 * <p>
 * 微信小程序走 uni.request / uni.uploadFile，不受浏览器同源策略约束，不需要 CORS；
 * 但 uni-app 编译到 H5 时（vite dev server 在 5173）跨端口访问 8090 会被浏览器拦掉，
 * 联调期必须放开。同理，手机浏览器直接打开静态页走的是同源，也无需 CORS。
 * <p>
 * 上线时把 allowedOriginPatterns 收紧到小程序管理端域名，不要保留 {@code *}。
 */
@Configuration
public class WebCorsConfig implements WebMvcConfigurer {

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/api/**")
                // 允许携带 Cookie/凭据时不能用 "*"，必须用 origin patterns
                .allowedOriginPatterns("*")
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .exposedHeaders("Content-Disposition")
                .allowCredentials(true)
                .maxAge(3600);
    }
}
