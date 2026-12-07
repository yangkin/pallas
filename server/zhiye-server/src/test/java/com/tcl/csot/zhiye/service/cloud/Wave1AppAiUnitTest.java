package com.tcl.csot.zhiye.service.cloud;

import com.tcl.csot.zhiye.util.Json;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class Wave1AppAiUnitTest {

    @Test
    void extractMessageTextHandlesStringAndMultipartArray() {
        assertThat(AppAiService.extractMessageText(Json.read("{\"content\":\"hello\"}"))).isEqualTo("hello");
        assertThat(AppAiService.extractMessageText(Json.read(
                "{\"content\":[{\"type\":\"text\",\"text\":\"第一段\"},{\"type\":\"text\",\"text\":\"第二段\"}]}")))
                .isEqualTo("第一段第二段");
        assertThat(AppAiService.extractMessageText(Json.read("{\"content\":null}"))).isEmpty();
    }

    @Test
    void extractSafeUpstreamErrorParsesAndRedactsSecrets() {
        String raw = "{\"error\":{\"message\":\"invalid model input, Authorization: Bearer sk-1234567890abcdef\"}}";
        String safe = AppAiService.extractSafeUpstreamError(raw);
        assertThat(safe).contains("invalid model input").doesNotContain("sk-1234567890abcdef");
    }
}
