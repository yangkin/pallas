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

    @Test
    void overwriteReplacesBaseWithWikiAndClearsStaleAppTokens() {
        ObjectNode cfg = Json.obj();
        cfg.put("appToken", "bascnOld");
        cfg.put("bitableAppToken", "bascnOld");
        cfg.put("tableId", "tblOld");
        cfg.put("bitableTableId", "tblOld");

        EnterpriseConnectorService.extractBitableUrl(
                "https://tcl-csot.feishu.cn/wiki/WikiNew123?table=tblNew456", cfg, true);

        assertThat(cfg.path("wikiToken").asText()).isEqualTo("WikiNew123");
        assertThat(cfg.has("appToken")).isFalse();
        assertThat(cfg.has("bitableAppToken")).isFalse();
        assertThat(cfg.path("tableId").asText()).isEqualTo("tblNew456");
        assertThat(cfg.path("bitableTableId").asText()).isEqualTo("tblNew456");
    }

    @Test
    void overwriteReplacesWikiWithBaseAndClearsStaleWikiToken() {
        ObjectNode cfg = Json.obj();
        cfg.put("wikiToken", "WikiOld999");
        cfg.put("tableId", "tblOld");
        cfg.put("bitableTableId", "tblOld");

        EnterpriseConnectorService.extractBitableUrl(
                "https://tcl-csot.feishu.cn/base/bascnNew888?table=tblNew777", cfg, true);

        assertThat(cfg.path("appToken").asText()).isEqualTo("bascnNew888");
        assertThat(cfg.path("bitableAppToken").asText()).isEqualTo("bascnNew888");
        assertThat(cfg.has("wikiToken")).isFalse();
        assertThat(cfg.path("tableId").asText()).isEqualTo("tblNew777");
        assertThat(cfg.path("bitableTableId").asText()).isEqualTo("tblNew777");
    }

    @Test
    void nonOverwritePreservesExistingExplicitFields() {
        ObjectNode cfg = Json.obj();
        cfg.put("appToken", "bascnManual");
        cfg.put("tableId", "tblManual");

        EnterpriseConnectorService.extractBitableUrl(
                "https://tcl-csot.feishu.cn/wiki/WikiFallback?table=tblFallback", cfg, false);

        assertThat(cfg.path("appToken").asText()).isEqualTo("bascnManual");
        assertThat(cfg.path("tableId").asText()).isEqualTo("tblManual");
        assertThat(cfg.path("wikiToken").asText()).isBlank();
    }
}
