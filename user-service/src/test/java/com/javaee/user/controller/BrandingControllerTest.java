package com.javaee.user.controller;

import com.javaee.common.model.Result;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class BrandingControllerTest {

    @Test
    void returnsRuntimeWhiteLabelBrandingConfiguration() {
        BrandingController controller = new BrandingController();
        ReflectionTestUtils.setField(controller, "brandName", "星澜知识中台");
        ReflectionTestUtils.setField(controller, "subtitle", "私有化企业知识库");
        ReflectionTestUtils.setField(controller, "pageTitle", "星澜知识中台");
        ReflectionTestUtils.setField(controller, "logoUrl", "https://cdn.example.com/logo.png");
        ReflectionTestUtils.setField(controller, "edition", "enterprise");

        Result<Map<String, Object>> res = controller.branding();
        assertThat(res.getCode()).isEqualTo(200);
        assertThat(res.getData().get("brandName")).isEqualTo("星澜知识中台");
        assertThat(res.getData().get("logoUrl")).isEqualTo("https://cdn.example.com/logo.png");
        assertThat(res.getData().get("edition")).isEqualTo("enterprise");
    }
}
