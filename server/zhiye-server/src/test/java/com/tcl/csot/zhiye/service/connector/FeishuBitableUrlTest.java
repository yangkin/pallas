package com.tcl.csot.zhiye.service.connector;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tcl.csot.zhiye.util.Json;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class FeishuBitableUrlTest {

    @Test
    void extractsBaseLinkAppTokenAndTable() {
        ObjectNode cfg = Json.obj();
        EnterpriseConnectorService.extractBitableUrl("https://tcl-csot.feishu.cn/base/bascnAbCdEf?table=tblXyZ123&view=vew1", cfg);
        assertThat(cfg.path("appToken").asText()).isEqualTo("bascnAbCdEf");
        assertThat(cfg.path("bitableAppToken").asText()).isEqualTo("bascnAbCdEf");
        assertThat(cfg.path("tableId").asText()).isEqualTo("tblXyZ123");
        assertThat(cfg.path("bitableTableId").asText()).isEqualTo("tblXyZ123");
        assertThat(cfg.path("wikiToken").asText()).isBlank();
    }

    @Test
    void extractsWikiNodeTokenAndTable() {
        ObjectNode cfg = Json.obj();
        EnterpriseConnectorService.extractBitableUrl(
                "https://tcl-csot.feishu.cn/wiki/A8dLwgEkIiibr7k5z1Gckt2Jnue?table=tblMEL2085IRLFu1&view=vewqDeBrau", cfg);
        assertThat(cfg.path("wikiToken").asText()).isEqualTo("A8dLwgEkIiibr7k5z1Gckt2Jnue");
        assertThat(cfg.path("tableId").asText()).isEqualTo("tblMEL2085IRLFu1");
        assertThat(cfg.path("bitableTableId").asText()).isEqualTo("tblMEL2085IRLFu1");
        assertThat(cfg.path("appToken").asText()).isBlank();
    }
}
