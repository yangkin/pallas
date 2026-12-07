package com.tcl.csot.zhiye.service.app;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class Wave1AppUnitTest {

    @Test
    void appendEcosystemBlockMatchesBothEnterpriseAndLegacyMarkers() {
        String rawEnterprise = "帮我对接审批流\n\n【已选企业生态能力】\n- MCP: oa-approval";
        String out1 = AppService.appendEcosystemBlockIfMissing("修改审批按钮对接接口", rawEnterprise);
        assertThat(out1).contains("【已选企业生态能力】").contains("oa-approval");

        String rawLegacy = "帮我查数据\n\n【已选生态能力】\n- Source: crm_list";
        String out2 = AppService.appendEcosystemBlockIfMissing("展示客户列表", rawLegacy);
        assertThat(out2).contains("【已选生态能力】").contains("crm_list");

        // 已包含时不重复追加
        String out3 = AppService.appendEcosystemBlockIfMissing(out1, rawEnterprise);
        assertThat(out3).isEqualTo(out1);
    }

    @Test
    void assetAlreadyInRepoHandlesAllAssetDirsAndSafeNameNormalization() {
        assertThat(AppService.extractRepoAssetName("public/assets/客户-索赔单.pdf")).isEqualTo("客户-索赔单.pdf");
        assertThat(AppService.extractRepoAssetName("assets/客户-索赔单.pdf")).isEqualTo("客户-索赔单.pdf");
        assertThat(AppService.extractRepoAssetName("references/assets/客户-索赔单.pdf")).isEqualTo("客户-索赔单.pdf");
        assertThat(AppService.extractRepoAssetName("src/App.tsx")).isNull();

        // TaskExecutor.safeName turns spaces into '-', so "客户 索赔单.pdf" -> "客户-索赔单.pdf"
        Set<String> existing = Set.of("客户-索赔单.pdf", "legacy_file.png");
        assertThat(AppService.isAssetAlreadyInRepo(existing, "客户 索赔单.pdf")).isTrue();
        assertThat(AppService.isAssetAlreadyInRepo(existing, "legacy file.png")).isTrue();
        assertThat(AppService.isAssetAlreadyInRepo(existing, "全新文件.pdf")).isFalse();
    }
}
