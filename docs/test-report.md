# 最近一次测试结果

日期：2026-12-10（macOS 本地，OpenJDK 21 / Node v24.14.1 / PostgreSQL 16.15 on `127.0.0.1:5433`，Flyway `V81`；同步内网 `f18ed43` / `v0.3.125` + 云表 100 万行上限与百人级容量加固）。

## 2026-12-10 内网 `f18ed43`（`v0.3.125`）合并、云表 100 万行上限（`V81`）与多用户容量回归

| 项目 | 命令 / 范围 | 结果 |
| --- | --- | --- |
| 前端单测与生产构建 | `cd web && npm test && npm run build`（含 AGW 数据源只读弹窗、工作台 KPI 筛选、聊天智能贴底、帮助页 100 万行文案） | **102 / 102 通过**（0 失败；产出 `web/dist/index.html` 与 `dist/cloud/assistant.js` `187.44 kB`） |
| Runner 单测 | `cd runner && npm test` | **196 / 196 通过**（0 失败，37.3s） |
| K8s Kustomize 清单校验 | `kubectl kustomize deploy/k8s/base` & `deploy/k8s/overlays/prod`（含 `zhiye-server:v0.3.125`、Nexus PyPI/Maven、`/tmp` 回归容器可写层 `10Gi`、`ZHIYE_DB_CLOUD_MAX_ROWS_PER_TABLE=1000000`、`ZhiyeNodeDiskLowRancher` 告警） | **全部通过**（`KUSTOMIZE_BASE_OK` + `KUSTOMIZE_PROD_OK`） |
| 服务端 15 类核心与并发压测回归 | `ConfigBindingAndHealthMetricsTest` (5) + `SandboxPodFactoryTest` (3) + `K8sWiringTest` (3) + `DeployEngineV2Test` (4) + `K8sServiceRuntimeTest` (6) + `DatabaseQuotaProtectionTest` (2) + `DataSourceTest` (5) + `IntranetBugFixesTest` (6) + `CapacityRuntimeHardeningTest` (5) + `CapacityDbAndSecurityHardeningTest` (8) + `MultiUserConcurrencyStressTest` (5) + `PlatformHardeningAuditTest` (11) + `HelpTest` (10) + `ThinkingAndChangesTest` (3) + `GenerationViewTest` (2) | **78 / 78 通过**（0 失败、0 跳过；含 `V80–V81` Flyway 迁移与 `1,000,000` 行配额绑定校验） |
| 服务端打包 | `cd server && mvn -o -B -DskipTests package` | **BUILD SUCCESS**（产出 `zhiye-server.jar`） |

---

## 2026-12-08 创造页开工授权与输入区状态收口回归

| 项目 | 命令 / 范围 | 结果 |
| --- | --- | --- |
| 前端单测与构建 | `cd web && npm test && npm run build`（含 `groupDAutonomy` Scenario 12/13 与 `deferBuildGuard`） | **102 / 102 通过**（0 失败；产出 `assets/index-DHmDUAup.js` 与 `dist/cloud/assistant.js` `183K`） |
| 服务端会话与开工授权回归 | `GroupDAutonomyTest` (10) + `DataSourceTest` (5) + `PlanAndResumeAttachmentsTest` (7) + `ConversationStopTest` (4) + `ConversationBuildDirectiveTest` (4) + `ConversationDocTest` (3) + `AskDeferralUnitTest` (3) + `AskIntentTest` (2) + `EcosystemChatToolsTest` (2) + `AppTokenUsageLifecycleTest` (1) | **41 / 41 通过**（0 失败；重打包 `zhiye-server.jar` `61M`） |
| 真实 DeepSeek 接口对照（`127.0.0.1:8080`） | 修复前 vs 修复后 | 修复前 `负责人签完字以后我们就可以开始做` 与 `我们产线目前用 Excel 记录设备点检，每天三班倒。` 返回 `buildAuthorized=true`；修复后 5 类未授权输入（含 `签完字以后我们就可以开始做`、无问号字段追问 `请问设备编号字段怎么填`、`没问题`）均返回 `buildAuthorized=false`、`POST /build`（含 `auto` 与省略 `triggerSource`）一律 `409 BUILD_NOT_AUTHORIZED`，建应用 **0** 次 |
| 桌面浏览器实测（Chromium 1440×900） | `conv_8qviamgnywdkfmq9`（同一会话 5 轮）+ `conv_z0ct0scsot06jl27`（首轮直达） | - **场景 A**：Turn 1 `…负责人签完字以后我们就可以开始做`（`等待审核`，0 创建）→ Turn 2 纯提问 `设备编号和状态字段要不要设为必填？`（保持 `等待审核`，0 创建）→ Turn 3 补充字段与枚举（切为 `已收到补充材料`，0 创建）→ Turn 4 `签完字以后我们就可以开始做`（切回 `等待审核`，0 创建）→ Turn 5 `已经签字通过，按当前方案开始做`（恰好 `1` 次 `POST /build` `200`，创建 `app_qwerjdj5gmx02min` 并生成 `V1` 就绪）<br>- **场景 B**：首轮 `直接创建一个纯静态单页设备巡检计数器…` 无需额外确认，恰好 `1` 次 `POST /build` `200`，直达 `app_4r6bju507fgo6ym5` 并生成 `V1` 就绪；全程无 HTTP 4xx/5xx |
| 顶部内嵌横条与整句条件复验（14:14，PID `16152`/`16168`） | 前端 **102/102**（`index-CSMq_H7R.js`）、后端 10 类 **41/41**；桌面 `conv_e7hwjskiesz75mgi` + `conv_2g9zz1zm4j73i286` | - 输入框顶部 `.conversation-composer-status` 内嵌左对齐、沿用输入框圆角边框，等待时仅显示 `等待负责人签字` 与 `签字通过后，回复「按当前方案开始做」`，隐藏 `开始生成`，发送按钮照常可用<br>- Turn 1 `生产流程还在由工艺和安环部门会签` → `等待负责人签字`（0 创建）；Turn 2 `系统评估报告经总经理批过之后，请直接创建台账页面` → 保持 `等待负责人签字`（0 创建）；Turn 3 `已经审批通过，按当前方案开始做` → 恰好 `1` 次 `POST /build` `200`（`app_lz5pluo641qxscm3`）<br>- 首轮直达 `直接创建一个纯静态单页设备状态计数器…` → 恰好 `1` 次 `POST /build` `200` 直达 `/apps/app_6q7uc9bxk02w99z0`；接口探针 4 条未发生条件均 `409 BUILD_NOT_AUTHORIZED` |

---

## 2026-12-08 桌面试用验收 5 项加固结果（第 1～5 项）

| 项目 | 命令 / 范围 | 结果 |
| --- | --- | --- |
| 前端单测 | `cd web && npm test`（含 `groupDAutonomy`、`assistantAccuracy`、`appAssistant`、`deferBuildGuard`、`appStatus` 等） | **101 / 101 通过**（0 失败；含随后补 `countMaterialTurns` 多轮补料断言重跑全绿） |
| 前端类型检查与构建 | `cd web && npm run build`（`tsc -b && vite build && vite build -c vite.assistant.config.ts`） | **通过**（0 报错；产出 `web/dist/index.html` 与 `web/dist/cloud/assistant.js` `183K`） |
| Runner 单测 | `cd runner && npm test`（含 `agent.mjs` `message_start` 真实消费回执） | **196 / 196 通过**（0 失败，38.7s） |
| 服务端 16 类门禁与回归套件 | `Item2AssistantIdentityTest` (1) + `Item3LiveStateConsistencyTest` (4) + `GroupDAutonomyTest` (9) + `GroupCAssistantAccuracyTest` (11) + `GroupBRbacAndHandoverTest` (2) + `AppMenuAndDataPermissionTest` (1) + `FinalClosureReleaseAndDataTest` (7) + `GroupAHardeningTest` (3) + `Phase1SafeUpgradeTest` (6) + `DataSourceTest` (5) + `AppAssistantReliabilityTest` (13) + `AskDeferralUnitTest` (3) + `ConversationBuildDirectiveTest` (4) + `ConfirmCardTest` (4) + `TaskSignalRelayTest` (2) + `DeployEngineV2Test` (4) | **79 / 79 通过**（0 失败，重新打包 `zhiye-server.jar` `61M`） |
| 真实 DeepSeek 接口记录（第 1、4 项） | `127.0.0.1:8080`（`deepseek-flash`） | - **第 1 项**：`等负责人审核通过后，我们可以开始做`、`我觉得可以开始做，但还缺两份材料`、`我还没想好`、`两个选项分别是什么意思` 全部返回 `buildAuthorized=false`、`hasBuild=false`、`POST /build(auto) → 409 BUILD_NOT_AUTHORIZED`，建应用 **0** 次<br>- **第 4 项**：`昨天日报完成率是多少` 走 `DIRECT_LOOKUP`（无 `:::report`），直接答出 `25%`，返回 `done.expectedVM=true`、`done.vmCount=1` 与逐来源 `visitor`/`repo_snapshot` 身份 |
| 合成设备表桌面全流程验收（第 5 项） | Chromium 1440×900 实测 `http://127.0.0.1:8080` + `http://127.0.0.1:8083`（`app_6easn309t0t4lqli`） | **讨论 → 开工 → 预览 V1 → 只移除车间筛选项并保留权限 V2 → 刷新验收**：Turn 1/2 建应用 `0` 次且无「创建应用未完成」卡；Turn 3 `材料齐了，按这个方案开始做...` 恰好触发 `1` 次 `POST /build`（`200`）进入工作台生成 `V1`（`3` 文件、`5/5` 通过、3 条设备数据、`状态`/`车间`/`关键字` 3 筛选、`管理员`/`普通操作员` 权限切换生效）；发送 `只移除车间筛选项...` 生成 `V2`（仅改 `app.js`/`index.html` `+3/-22` 行，`5/5` 通过）；`page.reload()` 刷新后仍为 `V2`，`#filterWorkshop=0`，`#filterStatus`/`#filterKeyword` 与角色权限切换全部保留，0 个 HTTP 5xx |

---

## 2026-12-08 最终收口轮验证结果（V75–V79，项 一～九）

| 项目 | 命令 / 范围 | 结果 |
| --- | --- | --- |
| 前端单测 | `cd web && npm test`（含 `appStatus`、`assistantAccuracy`、`groupDAutonomy`、`deferBuildGuard`、`appAssistant` 等） | **97 / 97 通过**（0 失败，176ms） |
| 前端类型检查与构建 | `cd web && npm run build`（`tsc -b && vite build && vite build -c vite.assistant.config.ts`） | **通过**（0 报错；产出 `web/dist/index.html` 与 `web/dist/cloud/assistant.js` `176K`） |
| Runner 单测 | `cd runner && npm test` | **196 / 196 通过**（0 失败，35.1s） |
| 服务端 6 组新增套件 | `Phase1SafeUpgradeTest` (6) + `GroupAHardeningTest` (3) + `GroupBRbacAndHandoverTest` (2) + `GroupCAssistantAccuracyTest` (8) + `GroupDAutonomyTest` (7) + `FinalClosureReleaseAndDataTest` (7) | **33 / 33 通过**（0 失败） |
| 服务端全量回归 | `cd server && mvn -o -B package -pl zhiye-server` | 首轮 **493 / 494 通过**（0 Failures，1 Skipped；唯一 1 Error 为复用测试 schema 触发 `FinalClosureReleaseAndDataTest` 单空间 5 服务配额上限），补齐测试残留清理后重跑 `FinalClosureReleaseAndDataTest` **7 / 7 通过**，打包产出 `zhiye-server.jar`（`61M`） |
| 真实 DeepSeek & 桌面端实测 | `api:8080` + `site:8083`（`deepseek-flash`） | - **项 四**：`先别开始做，我会分两次给你材料` → `开始做之前，能把字段列出来让我确认吗？` 保持 `waiting_materials` / `buildAuthorized=false` / `POST /api/apps=0` / `POST /build=0` → `材料齐了，开始做` 切换 `ready_to_build`<br>- **项 三/八**：`昨天日报有哪些待处理巡检`、`解释日报里这一列：status 字段` 走 `DIRECT_LOOKUP`（无 `:::report`），逐来源返回 `authIdentity`（`visitor` / `repo_snapshot`）与 `done.verifiedMetrics`<br>- **项 五**：工作台「交接体检」执行写入探针并原子回滚，明确区分 `已执行实时读写探针（已回滚）` 与 `仅配置检查`；「发布与回退记录 (3)」刷新后仍持久化保留<br>- **项 九**：三角色报修台账（`app_256cz07eiy6pm1wv`）在桌面工作台发 `只把筛选栏移到顶部，保留字段、权限和查询逻辑`，真实 runner 17s 完成 `V3`（仅改 `index.html` `+9 / -7` 行，`cloud/schema.sql` 与 `cloud/policies.json` 零改动），筛选栏由 `250×369.5` 左侧栏移至 `1232×89` 顶部栏（表格上方 `65.5px`），`CompletionCard` 6/6 验证明细与 `版本回退` 正常；修正测试种子 `order: 'id.desc' → '-id'` 为 `V4` 后 3 行渲染、`待接单` → 1 行、`重置` → 3 行全部 0 报错 |

> 本轮同时捕获并修复一处真实并发死锁：`VersionService.publishInternal` 原在 `REQUIRES_NEW` 自动备份前调用 `apps.lock(appId)`（`FOR UPDATE`），与子连接插入 `app_cloud_data_snapshot` 校验 `app_id` 外键（`FOR KEY SHARE`）形成单线程自死锁；调整顺序至自动备份之后已彻底消除。

---

## 历史记录：2026-11-24 全仓门禁（Windows 本地，PostgreSQL 5433；公司测试环境真实联调）

执行：`ZHIYE_MODEL=kimi KIMI_API_KEY=test-key INCLUDE_INTRANET=1 bash scripts/ci.sh`，使用重新创建的干净 `zhiye_test`，业务库 `zhiye` 未用于服务端测试。

| 项目 | 结果 |
| --- | --- |
| Eval 基线与评分器检查 | 通过 |
| Runner 单测 | 136 项：125 通过、11 跳过、0 失败 |
| 前端 TypeScript 类型检查 | 通过 |
| 前端生产构建 | 通过 |
| 服务端全量测试 | 196 项：除 `MonolithServiceE2ETest`（10 项，需本机真实 Go/Python 等运行时，Windows 环境受限）外，其余 186 项全部通过 |
| 全仓门禁整体 | **通过（除上述环境受限项）** |

此前的 `QuotaTest.tenAppsPerPerson` 竞态本次全量未复现，2 项均通过。`DataSourceTest`、`AgwClientTokenServiceTest`、`CapabilityLimitTest`、`SkillHubTest`、`SkillHubEnabledTest` 和 k8s 沙箱测试均包含在全量通过结果中。

## GitHub main 大改动合并（2026-11-24 深夜）

- 以远端 `399d54e` 为基线对 `ec73553` 做逐文件三路合并：55 处冲突全部人工解决；agent 自主工具链、全栈单体托管、工作空间记忆、动态帮助知识库等新功能全部并入，同时保留已实测的 AGW callable-apis 链路、数据源 403 防线和弹窗修复。
- 合并修复：`AppRow` 可见性字段错位（AppService/ImportService）、`LocalServiceRuntimeProvider` 的 Windows PATH 分隔符、Deno 的 Windows 可执行文件查找、`FakeSkillHubController` 重复方法、`LightLayout`/`DataSourceDialog` 结构残留；测试断言同步到 `verify_app` 新文案，会话测试改为从 `BODIES` 按内容取请求。
- AGW 旧目录/AppKey 导入链路（`AgwCatalogTest`、`MockAgwController`、旧端点）随新链路移除。

## 人员管理（登录白名单，2026-11-25）

- 新增 `V40 platform_login_allowlist`、`PlatformAccessController`（管理员增删改查）、治理页「人员管理」页签（`AdminLoginAllowlistPanel`）；`AuthService.login` 在开关 `zhiye.auth.login-allowlist-enabled` 开启时拒绝名单外账号（403 `PLATFORM_ACCESS_DENIED`）。
- `PlatformAccessTest` + `AdminGovernanceTest` 通过：默认拒绝、管理员放行、添加/停用/启用/删除的完整链路、未登录 401、非管理员 403、工号格式校验。
- 人员管理增强（同日）：员工目录搜索添加（前端直连公司 TPFM `/tpfm/v2/31/employeeVos`）、多选与批量粘贴、添加时/列表内指定管理员（V41 `role` 列，登录同步 `app_user.role`，改角色立即生效）。新增批量与角色测试通过；mock 实例浏览器实测：面板表格、过滤、添加弹窗（搜索/批量两种模式）与批量添加闭环均正常。

## 真实测试环境联调

使用真实统一认证账号、openclaw、llm-gateway 和 fivestar-service，不是本地 Mock：

- SSO 登录、回调、退出、工作空间归属与管理员身份通过。
- 内部可用模型列表、个人默认路由和虚拟 Key 获取通过；直接调用 llm-gateway 返回 HTTP 200。
- 真实问答完整收到 `done`，个人额度异步入账减少。
- 真实应用完成计划、生成、修改并形成第 2 版；预览中的计数器交互正常，发布站点可访问且发布记录正确。
- SkillHub 分类、搜索、详情、真实 ZIP 下载和安装通过；安装的 `salary-hire` 技能按消息挂载后，编码任务实际读取 `SKILL.md` 并生成可预览的新版本。
- SkillHub 新增私有草稿、我的技能和发布记录刷新通过。当时把提交审核失败归因为扫描服务；2026-11-25 根据平台「暂无文件 / 检测超时」进一步定位，实际原因是 multipart 直传 ZIP 未持久化，并非已证实的扫描服务故障，修复与复验见下节。

## SkillHub 两步上传与发布范围（2026-11-25）

- `SkillHubEnabledTest`、`SkillHubTest` 共 4 项通过：TFLE 上传参数、`fileId/fileUrl` 发布引用、私有草稿不提交人工审核、公开必须选择组织、组织路径随 `/edit` 保存、发布后 ZIP 再下载且内容一致。
- 前端 `npx tsc --noEmit -p .` 通过；`bash scripts/dev-up.sh` 完成生产构建并重启，8080 / 8083 均返回 200。
- 发布弹窗与 SkillHub 一致为「仅个人使用 / 公开至 SkillHub」，公开后显示组织范围选择。真实公司 SkillHub 的再次发布仍需用有效平台账号做最终验收。
- AGW 已改为 `/apiInfo/me/callable-apis` 主链路，不使用市场或应用挂载列表。真实返回当前用户 9 条可调用 API、3 个消费项目；服务端复核 `projectCode + apiId`、读取详情、添加契约、用户 Metis Token + `X-Project-Id` 数据面调用和业务返回值断言全部通过。Token 按身份缓存且不落地；项目 Key / V1 签名兼容保留。

## 部署清单检查

- `kubectl kustomize deploy/k8s/overlays/test` 渲染成功。
- 测试 overlay 使用 `ingressClassName: traefik`，Traefik 长连接 3600 秒、请求体 100 MiB，域名已配置为 `zhiye.csot.tcl.com` / `preview.zhiye.csot.tcl.com` / `*.zhiye.csot.tcl.com`。
- 集群 IngressClass 和 `kube-system` 中的 `rke2-traefik` DaemonSet 已确认；NetworkPolicy 已对应到 `kube-system`。
- 当前账号可在目标命名空间创建 Deployment；`netapp-sc-qtree` StorageClass 存在。
- 远程 PostgreSQL 18.6 已连接成功，`zhiye` 账号有建 Schema 权限；S3 私有桶签名列举成功。
- 测试环境改为 `zhiye` 单命名空间，api、site 与沙箱复用现有 200Gi RWX PVC；RBAC 和仅匹配沙箱 Pod 的网络策略已同步，服务端 dry-run 通过，不再需要第二套 NAS。
- `zhiye-secrets` 与 `zhiye-registry` 已在集群创建；Harbor `aiplatform` 已获 `zhiye` 项目推送权限。`zhiye-server` / `zhiye-runner` `v0.1.0-test` 镜像已由本机 WSL Docker 构建并推送（集群出口对 npm registry / 多数 apt 镜像有 URL 过滤，不适合在集群内用 Kaniko 构建）。TLS Secret `zhiye-test-tls` 暂为自签证书，正式证书到位后替换。
- 待网络/基础架构：RDS `10.110.170.10:5432` 对 worker `10.110.251.101/102` 的 5432 白名单（Pod ping 通但 TCP 被丢包）；`preview.zhiye.csot.tcl.com` 与 `*.zhiye.csot.tcl.com` 的 DNS 记录（指向 `10.110.19.105`）。

## Playwright 与布局

完整 49 项首轮结果：34 通过、4 失败、11 项因串行依赖未运行。失败涉及动态列表添加节奏、缩放 iframe 的 Playwright 点击坐标、自定义下拉和折叠改动汇总；已修正对应测试并逐项重跑。布局巡检在 1440 / 1024 / 390px 下全部通过，创造页类型标签已从不合规的 10.5px 调整为 11px。

## 范围说明

全仓 CI 使用假上游、假 runner，不消耗真实模型额度；真实联调单独消耗了测试账号额度。集群内实际沙箱创建、共享 PVC 读写、S3 与外部服务的集群内连通仍需部署后验收，不能由本地测试代替。
