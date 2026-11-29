package com.tcl.csot.zhiye.service.app;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AppNamingTest {

    @Test
    void placeholderNamesStripCreateVerbsAndSkillSuffix() {
        assertThat(AppService.placeholderName("开发一个每日拉取新闻的技能")).isEqualTo("每日拉取新闻");
        assertThat(AppService.placeholderName("帮我做一个部门报修工单")).isEqualTo("部门报修工单");
        assertThat(AppService.placeholderName("做一个跨部门的审批工作台，带飞书卡片")).isEqualTo("跨部门的审批工作台");
        assertThat(AppService.placeholderName("创建一个设备巡检记录 skill")).isEqualTo("设备巡检记录");
    }
}
