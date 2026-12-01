package com.tcl.csot.zhiye.service.conversation;

import com.tcl.csot.zhiye.repository.ConversationRepository;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证会话建应用指令解析：
 * 1) 否定词「别直接生成 / 不要直接生成 / 先帮我出个创造计划」绝不被误判为跳过计划；
 * 2) 明确「直接生成 / 跳过计划」或模型 [[build:...|direct]] 才跳过计划；
 * 3) 多轮中先要求出计划、后来改口直接生成时，按最新一轮意图生效。
 */
class ConversationBuildDirectiveTest {

    private static ConversationRepository.MessageRow msg(String role, String content) {
        return new ConversationRepository.MessageRow("m", "c", role, content, Instant.now(), null, null);
    }

    @Test
    void negationDoNotDirectGenerateAlwaysKeepsPlanCard() {
        var rows = List.of(
                msg("user", "我想做一个企业研发项目排期与工时成本核算系统，先帮我出个创造计划，别直接生成"),
                msg("assistant", "[[build:日常开发]] 我会先整理创造计划供你确认范围与页面结构，再开始搭建。")
        );
        var d = ConversationService.inferBuildDirective(rows, "开发网站");
        assertThat(d.skipPlan()).isFalse();
        assertThat(d.type()).isEqualTo("日常开发");
    }

    @Test
    void explicitWantPlanOverridesAccidentalDirectTag() {
        var rows = List.of(
                msg("user", "先帮我出个方案，不要直接生成代码"),
                msg("assistant", "[[build:日常开发|direct]] 好的，先整理方案。")
        );
        var d = ConversationService.inferBuildDirective(rows, "日常开发");
        assertThat(d.skipPlan()).isFalse();
    }

    @Test
    void clearDirectRequestSkipsPlan() {
        var rows = List.of(
                msg("user", "帮我直接做一个科技蓝风格的个人番茄钟网页，单页HTML就行，直接生成"),
                msg("assistant", "[[build:开发网站|static|direct]] 收到，马上开始搭建。")
        );
        var d = ConversationService.inferBuildDirective(rows, "开发网站");
        assertThat(d.skipPlan()).isTrue();
        assertThat(d.preferredShape()).isEqualTo("static");
    }

    @Test
    void laterSkipPlanOverridesEarlierWantPlan() {
        var rows = List.of(
                msg("user", "先帮我出个创造计划，别直接生成"),
                msg("assistant", "好的，你希望包含哪些模块？"),
                msg("user", "算了不用出计划了，直接生成吧"),
                msg("assistant", "[[build:日常开发|direct]] 好的，直接开工。")
        );
        var d = ConversationService.inferBuildDirective(rows, "日常开发");
        assertThat(d.skipPlan()).isTrue();
    }
}
