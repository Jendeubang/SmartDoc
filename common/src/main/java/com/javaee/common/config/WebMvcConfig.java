package com.javaee.common.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * @description: Web配置（跨域/拦截器/全局 UTF-8 字符串编码）
 */
@Configuration
public class WebMvcConfig implements WebMvcConfigurer {

    @Value("${security.cors.allowed-origins:${CORS_ALLOWED_ORIGINS:}}")
    private String allowedOrigins;

    @Value("${spring.profiles.active:}")
    private String activeProfiles;

    /**
     * 强制所有 StringHttpMessageConverter 默认使用 UTF-8，彻底避免 text/plain 未带 charset 时被 ISO-8859-1 解码导致中文乱码。
     */
    @Override
    public void extendMessageConverters(List<HttpMessageConverter<?>> converters) {
        boolean found = false;
        for (HttpMessageConverter<?> converter : converters) {
            if (converter instanceof StringHttpMessageConverter strConv) {
                strConv.setDefaultCharset(StandardCharsets.UTF_8);
                found = true;
            }
        }
        if (!found) {
            converters.add(0, new StringHttpMessageConverter(StandardCharsets.UTF_8));
        }
    }

    /**
     * 配置跨域请求
     * @param registry 跨域注册器
     */
    @Override
    public void addCorsMappings(CorsRegistry registry) {
        List<String> origins = CorsOriginPolicy.parse(allowedOrigins, isProduction());
        registry.addMapping("/**")
                .allowedOrigins(origins.toArray(String[]::new))
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                .allowedHeaders("Authorization", "Content-Type", "Accept", "X-Organization-Id", "X-Requested-With")
                .exposedHeaders("Content-Disposition")
                .allowCredentials(false)
                .maxAge(3600);
    }

    private boolean isProduction() {
        return Arrays.stream(activeProfiles == null ? new String[]{""} : activeProfiles.split(","))
                .map(String::trim)
                .anyMatch(profile -> profile.equalsIgnoreCase("prod")
                        || profile.equalsIgnoreCase("production"));
    }
}
