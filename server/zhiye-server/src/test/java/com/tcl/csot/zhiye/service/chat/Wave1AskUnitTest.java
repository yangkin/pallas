package com.tcl.csot.zhiye.service.chat;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class Wave1AskUnitTest {

    @Test
    void isSourceFileSupportsBackendLanguagesAndConfigs() {
        assertThat(AskService.isSourceFile("backend/src/main/java/com/demo/ClaimController.java")).isTrue();
        assertThat(AskService.isSourceFile("backend/pom.xml")).isTrue();
        assertThat(AskService.isSourceFile("backend/src/main/resources/application.properties")).isTrue();
        assertThat(AskService.isSourceFile("cmd/server/main.go")).isTrue();
        assertThat(AskService.isSourceFile("Dockerfile")).isTrue();
        assertThat(AskService.isSourceFile("backend/Dockerfile.prod")).isTrue();
        assertThat(AskService.isSourceFile("Makefile")).isTrue();
        assertThat(AskService.isSourceFile("frontend/src/styles/main.scss")).isTrue();
        assertThat(AskService.isSourceFile("cloud/schema.sql")).isTrue();
        assertThat(AskService.isSourceFile(".git/config")).isFalse();
        assertThat(AskService.isSourceFile("node_modules/vue/index.js")).isFalse();
        assertThat(AskService.isSourceFile("public/assets/logo.png")).isFalse();
    }
}
