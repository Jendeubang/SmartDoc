package com.javaee.user.controller;

import com.javaee.common.model.Result;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Zero-code runtime white-label branding endpoint (modeled on InfoHub runtime branding).
 * Customers customize brand name, subtitle, page title, and logo URL solely via .env variables.
 */
@RestController
@RequestMapping("/api/system")
public class BrandingController {

    @Value("${smartdoc.brand.name:${SMARTDOC_BRAND_NAME:SmartDoc}}")
    private String brandName;

    @Value("${smartdoc.brand.subtitle:${SMARTDOC_BRAND_SUBTITLE:企业知识中台}}")
    private String subtitle;

    @Value("${smartdoc.brand.page-title:${SMARTDOC_BRAND_PAGE_TITLE:SmartDoc 企业知识中台}}")
    private String pageTitle;

    @Value("${smartdoc.brand.logo-url:${SMARTDOC_BRAND_LOGO_URL:}}")
    private String logoUrl;

    @Value("${smartdoc.edition:${SMARTDOC_EDITION:enterprise}}")
    private String edition;

    @GetMapping("/branding")
    public Result<Map<String, Object>> branding() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("brandName", brandName);
        out.put("subtitle", subtitle);
        out.put("pageTitle", pageTitle);
        out.put("logoUrl", logoUrl);
        out.put("edition", edition);
        return Result.success(out);
    }
}
