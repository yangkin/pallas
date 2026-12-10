# 织页（Zhiye）内网交接包

内部 AI 应用创建工作台：对话生成应用、计划确认、预览修改、版本管理、发布部署、
云数据/权限/云函数、应用级 AI、技能（内置 / 自建 / SkillHub）、模板社区。

## 包内容

| 路径 | 说明 |
|---|---|
| `server/` | Spring Boot 3 / Java 17 多模块（zhiye-server 主服务，zhiye-common / zhiye-api 占位） |
| `web/` | React + TS 前端；`web/dist` 已构建好 |
| `runner/` | Node agent runner（任务执行、沙箱内构建） |
| `packages/` | 应用模板、内置技能、云函数宿主 |
| `scripts/` | `dev-up.sh` 本地一键启动（`ZHIYE_MOCK_INTRANET=1` 模拟内网全套） |
| `deploy/` | Dockerfile、k8s kustomize（base + overlays）、OpenSandbox 配置 |
| `docs/` | 架构、能力边界、部署、测试、API 契约、技术设计、五星AI岛对接清单 |
| `e2e/` | Playwright 端到端 + 布局审计/功能回归脚本 |
| `zhiye-server-prebuilt.jar` | 已构建的服务端 jar（57MB，源码改动后需重新 `mvn package`） |

## 快速开始

```bash
# 本地开发（默认：免登录 + 本地 DeepSeek，需要 DEEPSEEK_API_KEY）
bash scripts/dev-up.sh

# 模拟内网（SSO 登录 + 五星AI岛模型/额度 + SkillHub，工号任意填）
ZHIYE_MOCK_INTRANET=1 bash scripts/dev-up.sh
# → http://127.0.0.1:8080 ，登录页输入工号即可
```

内网部署见 `docs/deployment.md`；与五星AI岛（fivestar-service / openclaw-service）
及平台 SSO 的对接清单见 `docs/fivestar-integration.md`。

## 构建

```bash
cd server && mvn -DskipTests package        # → zhiye-server/target/zhiye-server.jar
cd web && npm ci && npm run build          # → web/dist
cd runner && npm ci                        # runner 依赖
```

测试：`cd server && mvn test`（需本地 PostgreSQL，测试库配置见
`server/zhiye-server/src/test/resources/application-test.yml`）。

## 当前集成状态

- **SSO**：测试环境真实登录、回调、会话、退出和管理员身份已验证；部署时登记正式回调并复测。
- **五星AI岛模型与额度**：`/internal/llm/models`、`/internal/llm/route`、个人虚拟 Key 调 llm-gateway、真实问答及额度扣减均已验证；应用生成、修改和发布链路也已通过。仍需对方确认网关日志中的项目来源标记。
- **SkillHub**：真实分类、搜索、详情、ZIP 下载、安装、新增私有草稿和发布记录已验证；安装技能已在真实编码任务中读取并生效。提交审核被测试环境安全扫描 `SECURITY_BLOCKED` 拦截，需五星AI岛排查后才能进入人工审核。
- **AGW API**：已接入当前用户 `/me/callable-apis` → 授权复核 → API 详情/参数契约 → 应用绑定与代理调用；Token 按身份缓存在服务端内存。真实清单、添加、用户态数据面调用和业务返回值均验证通过；项目 Key / V1 签名兼容保留。
- 飞书多维表格只读数据源（星Claw）**尚未实现**，见 `docs/capabilities.md` 待办。
- 最新构建与测试结果见 `docs/test-report.md`；真实模型端到端测试说明见 `docs/testing.md`。

## 当前状态（2026-12-10，Flyway V81，镜像 v0.3.125 / runner v0.2.7）

- **2026-12-10 多百人容量稳定性、安全护栏与内网 `f18ed43` 同步收口（V80–V81）**：
  - **高并发与多副本韧性**：`TaskEvents` 改为按 `taskId` 独立信号唤醒（消除 SSE 全局惊群，纯 `thinkingDelta` 不打库）并支持客户端断开即停；全局任务队列暴露 `queuePosition`/`queueDepth`/`estimatedWaitMinutes` 与 `ZHIYE_TASK_MAX_QUEUE_DEPTH`（默认 200，429 `TASK_QUEUE_FULL`）；`AppAssistantController` 共享心跳调度器 + 并发闸门；`FunctionService`（Deno 默认 8 + 本地 `ZHIYE_DENO_DIR`）、`ScriptRunnerService`（默认 4 + Node 256MB 堆限）、`KubernetesServiceRuntimeProvider`（Kaniko 默认 4）并发信号量保护 + `GlobalExceptionHandler` 429/503 返回 `Retry-After: 5`；`MonolithServiceManager` 新增 5s 单飞 TTL 状态缓存（消除热路径每请求打 `kube-apiserver`）、独立 `preview_last_access_at`（V80）与预览槽位配额计入；Spring 调度线程池扩至 8，`DatabaseQuotaService` / `MonolithServiceManager` / `LiveWorkspaceService`（`owner_instance_id`） / `SandboxPodReaper` 统一加 PG 咨询锁防多副本竞争。
  - **数据库安全、100 万行云表上限与快照升级**：共享云表默认单表上限上调至 **100 万行**（`ZHIYE_DB_CLOUD_MAX_ROWS_PER_TABLE=1000000`，V81 同步帮助知识库，80% 以下走 `pg_class`/`pg_stat_user_tables` O(1) 快速估算）；全量共享云表读/写/聚合/导出加 `SET LOCAL statement_timeout`（默认 10s，57014 → 503 `CLOUD_BUSY`）；`CloudDataSnapshotService` 升级为流式字节计数早熔断 + 非重叠堆前置备份 + 500 行分片批量 `batchUpdate` 恢复；`RateLimitService` 合并原子 CTE；`AgwClientTokenService` 按用户分锁；`DataSourceService` 增加按主机 5 连败熔断（503 `SOURCE_CIRCUIT_OPEN`）、收窄已知模式 401 重试并保护 AGW 数据源只读（403 `SOURCE_AGW_READONLY`）；`S3ObjectStore` 补齐显式超时与 1000 键批量删除。
  - **安全护栏与内网生产适配（`f18ed43`）**：`McpRegistryService` 接入 `allowedHosts` 与只读/破坏性工具拦截；对象存储拦截 37 类危险扩展名；三处统一校验 `prod`/`k8s` 下 `ZHIYE_CLOUD_SECRET` ≥ 24 位强密钥；`AutomationTriggerService` 强制 Cron ≥ 5 分钟、连续失败 5 次自动暂停（V80）与批量行事件防刷；助手浮窗新增免责声明；新增免登录且不建匿名空间的 `/api/health/{live,ready}` 与集群内 `/internal/metrics/prometheus`（JVM + HikariCP + 并发闸门 + 20s 缓存队列指标）；K8s `site` 升级 2–6 副本 HPA（`2Gi` + `preStop`）、`api` 2–6 副本 HPA（`4Gi` + 本地 `deno-cache`）、`-XX:MaxRAMPercentage=55`、补齐 `ServiceMonitor`/`PrometheusRule`（含 `/var/lib/rancher` 磁盘告警）、沙箱 `/tmp` 写容器可写层（`ephemeral-storage` 1Gi req / 10Gi lim）及内网 Nexus PyPI/Maven 代理与 `DockerfileGenerator` 构建修复。
  - 其余安全升级、多角色 RBAC、应用交接、AI 助手可信度与创造自主性收口（V75–V79）均完整保留，最新测试数据见 `docs/test-report.md`。

## 历史状态（2026-12-08，Flyway V79）

- **已完成安全升级、多角色 RBAC、应用交接、AI 助手可信度与创造自主性收口（V75–V79）**：
  - 安全发布与回退：线上/草稿云表与策略隔离（含空云表快照、`draft_hidden` 保护默认占位 `notes` 表）；跨 JVM 缓存键 `publishedCacheScope`；全栈服务旧「秒级回滚」统一复用 `rollbackLive`（拒绝未正式发布预览构建 `409 VERSION_NOT_PUBLISHED`）；应用级发布生命周期锁 `app_publish_lock`（`409 PUBLISH_IN_PROGRESS`）；提审云状态变更检测（`409 SUBMITTED_CLOUD_CONFIG_UNAVAILABLE`）与二次漂移校验（`409 REVIEW_CONFIG_DRIFT`）；发布与回退自动备份结果持久化到 `app_release_snapshot` 可在「发布与回退记录」刷新回查。
  - 业务数据快照与老应用迁移：恢复前强制备份中止 + 应用咨询锁 + 按表名字典序 `ACCESS EXCLUSIVE` 表锁（并发写返回 `503 CLOUD_DATA_RESTORING`）；快照升级 `format_version = 2`（`timestamp` 保持本地钟表时间、`timestamptz` 保持精确 `Instant`、`date` 保持 `YYYY-MM-DD`，兼容恢复 `format_version = 1` 旧快照）；`V79` + `LegacyReleaseReconciler` 自动覆盖从 `V74` 升级的同版本控制台改名单与分叉老应用。
  - 权限与交接：预览路由 `/p/{buildId}/` 强制签名授权（`PreviewGrantService`）；声明式菜单权限与行级 RBAC（`assigneeField` / `readRoles` / `writeRoles` / `readAllRoles` / `readAllMenus`）；`?__as=member:<login>` 映射真实 `app_user.id`；6 大类应用交接预检、转移报告与工作台「交接体检」弹窗（含原子回滚写探针与 `verificationScope` 标注）。
  - 应用内 AI 助手：`cloud/metrics.json` 统一口径；单气泡唯一核验主数字（`reset_delta` + `canonicalContent` 原位纠偏并净化下轮历史）；明确展示表总行数/命中行数/实际返回数/分组数与 `partial` 告警；全局加权 `avg`/`min`/`max`；逐来源真实凭据身份溯源；`verified_metric` 丢帧恢复；图表 PNG / 表格 CSV 统一导出保护与公式注入转义。
  - 创造与修改自主性：独立开工授权守卫（拦截纯咨询、引号提及、疑问句、`开始做之前…` 与模型误吐 `[[build]]`）；`conversation.build_wait_state`（V78）跨轮持久化；计划阶段结合上文判断 `没问题`；运行/暂停/待确认态短句只读问答；两阶段真实纠偏状态（`已收到` → 执行端 `steer_applied` 后 `已用于本轮`）；`CompletionCard` 真实 diff、验证明细与 `版本回退` 入口；管理侧单应用累计 Token 统计。
- **2026-12-08 桌面试用验收 5 项收口加固（第 1～5 项）**：
  - 服务端整轮开工授权：`AskService` 整轮一票否决（条件未来、缺材料、犹豫、选项追问、字段确认 `没问题`）；`POST /conversations/{id}/build` 与 `POST /apps/{id}/generate` 按 `triggerSource`（`auto` vs `manual_button`）区分服务端校验并防重（并发连点严格建 1 个应用），未授权一律返回 `409 BUILD_NOT_AUTHORIZED` / `GENERATE_NOT_AUTHORIZED`。
  - 助手取数身份 fail-closed：`AppAssistantController` 与 `DataSourceService` 改用白名单 `WORKSPACE_OWNER_ORIGINS`，`site_assistant` / `preview_assistant_anon` / `preview_assistant_member` 严禁回落工作空间所有者，匿名访问个人数据源返回 `401 LOGIN_REQUIRED`，来源卡如实展示取数身份。
  - 统一线上态锁顺序与物理列校验：`AppPublishLockService` 统一协调发布、审批、回滚、管理员强制下线、删除、云服务开关与老应用首次访问对齐；全栈切流后元数据提交失败自动补偿回退；字段类型不兼容时 `applyMode="current"` 与 `"submitted"` 均返回 `409 SCHEMA_TYPE_INCOMPATIBLE`。
  - 核验指标驱动助手回答：单数查询首屏直出数值+时间范围+来源并折叠明细（`昨天日报完成率是多少` 走 `DIRECT_LOOKUP`）；纠偏覆盖中文数字、零值否定、同段双数；均值分母仅计非空数字；截断与无 `total`（飞书 `has_more=true`）透传至二次聚合与导出；模型空正文时有核验值直出结果、无核验值保留已完成内容并可重试。
  - 桌面状态栏与三态 `steer`：`等你确认` 不再出现误导性 `创建应用未完成 · 点击重试`；输入框旁展示真实系统状态胶囊；`runner/src/agent.mjs` 仅在 Pi `message_start` 真实消费时回报 `steer_applied`（`本轮已采用`），未消费仅在真实写入 `task_message_queue` 并带 `queuedId` 后才标 `已加入下一轮`；合成设备台账桌面端完整走通「讨论 → 开工 → 预览 → 仅删 1 个筛选项并保留权限 → 刷新验收」。
- **最新构建与测试**：Web **101/101** + `web/dist`（含 `dist/cloud/assistant.js` `183K`）、Runner **196/196**、Server 16 类门禁与回归套件 **79/79**（前序全仓 494 项已绿，详阅 `docs/test-report.md`）；Jar：`server/zhiye-server/target/zhiye-server.jar`（`61M`）。
- **上线前企业环境必验项**：替换默认开发密钥 `ZHIYE_CLOUD_SECRET`；在真实企业 SSO IdP、真实飞书 OAuth/机器人、真实外部 AGW 数据源与多副本 K8s 环境中验收管理员 `/admin` 交接/并发审批抽屉、私有连接器换绑与真实定时任务触发。

## 历史状态（2026-11-24 深夜）

- 已把 GitHub 最新 main（agent 自主工具链 verify_app/find_files/grep_files、choice 确认、全栈单体托管、工作空间记忆、动态帮助知识库、场景模板新封面）三路合并到本地；合并时修复了远端新代码的 AppRow `visible` 字段错位（技能/导入应用被误置为不可见）和 Windows PATH 分隔符问题。
- 数据源只能在 AGW 侧登记：前端无手工登记入口，`POST /api/sources` 一律 403 `SOURCE_MANUAL_DISABLED`；AGW 旧目录/AppKey 导入流程已移除（保留 callable-apis 新链路）。
- 输入框弹层修复：模型/技能弹层跟随滚动与锚点尺寸变化；「生成模式」滑杆已去掉；模型显示短名（`shortModelLabel`，去供应商前缀与日期版本后缀）；技能/数据源芯片区有高度上限和省略号。
- 测试：除 `MonolithServiceE2ETest`（真实起 Python/Node/Go/Java 进程，本机 Windows 缺 Go 等运行时，环境受限）外全绿。
- 集群：server / runner `v0.1.0-test` 镜像由本机 WSL Docker 构建并推入 Harbor（集群出口对 npm/apt 有 URL 过滤，不适合在集群内构建）；overlay 已应用到 `zhiye` 命名空间，api/site 因 RDS 网络暂未就绪。
- 集群：`zhiye` 命名空间下 api/site 已 Running（合并后最新镜像），Flyway 迁移到 v34；主域名 `https://zhiye.csot.tcl.com` 200，`/api/meta` 显示 sso + fivestar + skillhub 全开，预览与泛域名 DNS 均已生效，TLS 暂用自签证书 `zhiye-test-tls`。RDS 白名单与 DNS 已于当日由网络同事开通。
- 剩余用户验收：SSO 登录 → 模型菜单列出个人模型与额度 → 创建应用跑通沙箱生成 → 发布站点打开。
