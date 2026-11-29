package com.tcl.csot.zhiye.service.skillhub;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SkillHubPortalUrlTest {

    @Test
    void portalLinksOpenMyCreatedContext() {
        assertThat(SkillHubService.portalUrl(
                "https://testmetis.csot.tcl.com/fivestar-front/skillHub?type=detail&id={id}", "2126188379046617089"))
                .isEqualTo("https://testmetis.csot.tcl.com/fivestar-front/skillHub?type=detail&id=2126188379046617089&from=my-created");
        assertThat(SkillHubService.portalUrl("https://hub.example/skills/", "42"))
                .isEqualTo("https://hub.example/skills/42?from=my-created");
        assertThat(SkillHubService.portalUrl("https://hub.example/skills?type=detail&id={id}&from=market", "7"))
                .isEqualTo("https://hub.example/skills?type=detail&id=7&from=market");
        assertThat(SkillHubService.portalUrl("", "1")).isNull();
    }
}
