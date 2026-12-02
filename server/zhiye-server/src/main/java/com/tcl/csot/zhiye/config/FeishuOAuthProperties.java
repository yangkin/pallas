package com.tcl.csot.zhiye.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 飞书 OAuth 2.0 Device Flow（RFC 8628）端点与引导配置。
 * <p>不依赖平台级全局飞书应用，也无需配回调域名：引导员工直接复用五星AI岛星Claw已有的飞书应用
 * App ID / App Secret 发起个人授权，自动适配星Claw全套文档权限（多维表格/知识库/云文档/电子表格/云空间搜索）。
 */
@ConfigurationProperties("zhiye.feishu.oauth")
public class FeishuOAuthProperties {
    /** 飞书 OpenAPI 基址（默认 https://open.feishu.cn）。 */
    private String apiBase = "https://open.feishu.cn";

    /** 飞书账号/Device Flow 授权基址（默认 https://accounts.feishu.cn）。 */
    private String accountsBase = "https://accounts.feishu.cn";

    /** 五星AI岛星Claw页面地址，用于前端一键引导员工复制已有飞书应用凭证。 */
    private String starclawUrl = "http://metis.csot.tcl.com/fivestar-front/x-claw";

    /** 首选全量读写文档权限集合（自动适配模式下优先尝试）。 */
    private String defaultScopes = "bitable:app bitable:app:readonly wiki:wiki:readonly docx:document docs:doc:readonly sheets:spreadsheet:readonly drive:drive:readonly drive:drive.search:readonly offline_access";

    /** 星Claw应用默认预批权限集合（含多维表格只读 + 知识库 + 云文档 + 电子表格 + 云空间搜索）。 */
    private String starclawScopes = "bitable:app:readonly wiki:wiki:readonly docx:document docs:doc:readonly sheets:spreadsheet:readonly drive:drive:readonly drive:drive.search:readonly offline_access";

    /** 仅测试/本地验证开关：允许覆写为 loopback/mock HTTP 端点。生产保持 false。 */
    private boolean allowLoopbackForTest = false;

    public String getApiBase() { return apiBase; }
    public void setApiBase(String apiBase) { this.apiBase = apiBase; }

    public String getAccountsBase() { return accountsBase; }
    public void setAccountsBase(String accountsBase) { this.accountsBase = accountsBase; }

    public String getStarclawUrl() { return starclawUrl; }
    public void setStarclawUrl(String starclawUrl) { this.starclawUrl = starclawUrl; }

    public String getDefaultScopes() { return defaultScopes; }
    public void setDefaultScopes(String defaultScopes) { this.defaultScopes = defaultScopes; }

    public String getStarclawScopes() { return starclawScopes; }
    public void setStarclawScopes(String starclawScopes) { this.starclawScopes = starclawScopes; }

    public boolean isAllowLoopbackForTest() { return allowLoopbackForTest; }
    public void setAllowLoopbackForTest(boolean allowLoopbackForTest) { this.allowLoopbackForTest = allowLoopbackForTest; }
}
