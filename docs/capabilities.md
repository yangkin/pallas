# 能力边界、已知限制与可优化 / 扩展项

生成规模能力的**唯一来源**是 `server/.../constants/Capabilities.java`：计划、创造页会话、生成、修改、小织的提示词都引用它；数据源绑定上限在 `DataSourceService.MAX_PER_APP`。调整后同步本文和离线 FAQ `web/src/lib/helpFaq.ts`。本文是给人看的汇总，数字以代码为准。

## 一、一次能做多大

| 项目 | 上限 | 位置 |
|---|---|---|
| 页面数量 | 不限 | `Capabilities.LIMITS` |
| 云数据库表 | 每个应用 ≤ 50 张（表结构校验硬限制） | `Capabilities.MAX_TABLES`、`CloudService` |
| 角色 / 每条流程的状态 | 不限，按业务需要设计 | `Capabilities.LIMITS` |
| 应用绑定的数据源 | 每个应用 ≤ 100 个 | `DataSourceService.MAX_PER_APP` |
| 执行步数 | 不限；每 60 步弹「要继续吗？」 | `zhiye.task.max-agent-turns` |
| 任务 token | 不设上限；只受五星AI岛个人额度约束 | `LlmRouter`、`QuotaText` |
| 一段运行时长 | 60 分钟（防卡死，继续后重新计时） | `zhiye.task.max-duration-minutes` |
| 等待「继续」 | 30 分钟，超时暂停（可重试接着做） | `zhiye.task.continue-wait-minutes` |
| 沙箱存活 | 8 小时 | `zhiye.task.sandbox-max-hours` |
| 自检修复 | 校验失败自动交回 AI 修 3 轮 | `zhiye.task.verify-fix-rounds` |

超过规模时：计划只写「第一期」并附「## 分期计划」；有做不到的部分附「## 做不到的部分」，计划卡上会显示说明。

## 二、平台做不到的事（以及替代做法）

| 做不到的需求 | 替代做法 |
|---|---|
| 原生 App、小程序、桌面客户端、扫码从外网访问 | 网页应用，公司内网电脑或手机浏览器打开 |
| 直连生产数据库，或往 MES / ERP / SAP 写数据 | 接口在 AGW 侧登记后，通过「数据源 → 选择可调用 API」添加并只读使用；没有接口先用 Excel / CSV 导入 |
| 自建后端、消息队列、定时任务、长时间后台程序 | 页面 + 云数据库 + 云函数（单次 10 秒、128 MB、返回 1 MB）；批处理做成「命令行脚本」项目 |
| 支付、短信、邮件群发、开放给外部用户 | 不做；内部用状态提醒、待办列表 |
| 实时多人协同、音视频、直播、3D、语音识别 | 不做；协作改成「提交 → 审批」 |
| 训练模型、自建 AI 服务 | 应用内 AI（对话、抽取、总结、识图） |
| 统一登录以外的账号体系 | 平台的「员工登录」 |

## 三、使用配额

| 项目 | 默认值 |
|---|---|
| 每个工作空间的应用数 | 10（删除的不算，导入中的算）`zhiye.workspace.max-apps` |
| 同时进行的写任务 | 每人 1 个（含计划任务）；其余消息排队 |
| 每天创建任务数 | 本地 200 / 生产 50 `zhiye.workspace.daily-task-limit` |
| 每条消息可选技能 | 5 个 |
| 导入代码 | 压缩包 50 MB、5000 个文件；跳过 `node_modules`、`.git` |
| 应用内 AI | 每应用每分钟 60 次（`RateLimitService` 数据库全局滑动窗口计数），单次 40 条消息 / 6 万字 / 4 张图 |

## 四、已知限制（技术）

| 限制 | 影响 | 处理 / 建议 |
|---|---|---|
| 「思考过程」的逐字增量只推给同实例的连接 | 多副本时，连到别的实例的页面按 500ms 落库批次看到思考内容 | 可接受；需要时用 PostgreSQL LISTEN/NOTIFY 或 Redis 转发 |
| 没有沙箱预热池 | 每个任务冷启动沙箱，取决于 OpenSandbox 调度与镜像拉取 | 节点预拉镜像；以后可做预热池 |
| NAS 上构建 | 大量小文件的导入项目 `npm install` 慢 | 导入任务把依赖放到沙箱临时目录 |
| llm-gateway 的项目来源标记尚未由对方日志确认 | 个人额度和真实扣减已验证；需确认 `X-Project-Id: zhiye` 的统计归属 | 见 `fivestar-integration.md` 第三节 |
| SkillHub 发布后的文件与安全检测 | 已定位并修复直传 ZIP 未持久化的问题，改为 TFLE 两步上传；个人/公开审核参数、组织范围和包再下载已有回归测试，真实环境复验见联调记录 | `fivestar-integration.md` 联调清单 |
| Vue 项目只支持对话修改 | 没有可视化编辑 | 有需要再给 Vue 模板接编辑桥 |
| `zhiye-common`、`zhiye-api` 两个模块目前为空 | 只是按五星AI岛的模块划分预留 | 有对外契约或共享 DTO 时再放进去 |
| 业务数据快照上限（10,000 行 / 15 MB） | 恢复业务数据若超限/失败会**强制中止**（`409 PRE_RESTORE_BACKUP_OVERSIZE` / `FAILED`）；恢复期间按表名字典序加 `ACCESS EXCLUSIVE` 锁，并发写超时返回 `503 CLOUD_DATA_RESTORING` | 大表恢复前改用按表 CSV 导出备份；普通发布/回退超限自动跳过并在「发布与回退记录」持久化留痕 |
| 交接体检的外部凭据检查范围 | 站点、外部数据源、飞书连接器与定时任务目前执行 `config_only` 配置/绑定检查，未主动外呼发消息 | 工作台「交接体检」明确展示每项校验范围与 `nextManualStep` 人工复核指引 |
| 历史 `format_version = 1` 快照无时区时间 | 早期版本在 JDBC 下可能将 `timestamp without time zone` 序列化为带 `Z` 的 UTC 字符串 | 新快照默认 `format_version = 2`（记录 `captured_zone` 与本地钟表时间）；恢复 v1 快照自动按 `captured_zone` / 系统时区折算并在结果标注 `legacyTimestampCompatApplied: true` |

## 四（补）、已落地安全升级与治理能力（2026-12，V75–V79）

- **安全发布与回退**：线上/草稿云表结构与策略隔离（含空云表快照、`draft_hidden` 保护默认占位 `notes` 表）；提审配置指纹与云服务状态漂移校验（`409 REVIEW_CONFIG_DRIFT` / `SUBMITTED_CLOUD_CONFIG_UNAVAILABLE`）；全栈服务旧「秒级回滚」统一复用正式发布回滚规则（拒绝仅预览构建 `409 VERSION_NOT_PUBLISHED`）；应用级发布生命周期锁 `app_publish_lock`（`409 PUBLISH_IN_PROGRESS`）；三类恢复入口分离；发布与回退自动备份结果持久化可回查。
- **双态展示**：桌面应用列表分离发布状态（`线上 V3 已发布`）、真实运行健康（`liveHealth`：`可用`/`休眠中`/`异常`，无实时探测时不伪造）与草稿状态（如 `草稿 V4 修改失败`）。
- **多角色权限与交接**：声明式菜单权限与行级 RBAC（`ownerField` / `assigneeField` / `readRoles` / `writeRoles` / `readAllRoles` / `readAllMenus`）；预览 `?__as=member:<login>` 映射真实 `app_user.id`；6 大类应用交接预检、转移报告与工作台「交接体检」弹窗（含原子回滚写探针）。
- **应用内 AI 助手可信度**：`cloud/metrics.json` 统一指标口径；单气泡唯一核验主数字（`reset_delta` + `canonicalContent` 原位纠偏并净化下轮历史）；明确区分表总行数/命中行数/实际返回数/分组数与 `partial` 部分数据告警；全局加权 `avg`/`min`/`max`；逐来源真实凭据身份溯源；`verified_metric` 丢帧经 `done` 恢复或标记未完成禁止导出；图表 PNG / 表格 CSV 统一导出保护与公式注入转义。
- **创造与修改自主性**：独立开工授权守卫（拦截纯咨询、引号提及、疑问句、`开始做之前…` 及模型误吐 `[[build]]`）；`conversation.build_wait_state`（V78）跨轮持久化等待补料；计划阶段结合上文判断 `没问题`；运行/暂停/待确认态短句只读问答；两阶段真实纠偏状态（`已收到` → 执行端 `steer_applied` 后 `已用于本轮`）；局部修改 `CompletionCard` 展示真实改动、验证结果与版本回退入口。
- **管理侧可观测**：单应用累计 Token 消耗统计；预览路由 `/p/{buildId}/` 强制签名授权（`PreviewGrantService`）。

## 四（再补）、容量稳定性与安全护栏加固（2026-12-10，V80–V81，v0.3.125）

- **高并发防雪崩与排队可观测**：任务 SSE 按 `taskId` 独立信号唤醒消除全局惊群；排队任务返回 `queuePosition`/`queueDepth`/`estimatedWaitMinutes` 与全局队列上限；Deno 云函数、脚本运行、应用内 AI 助手与 Kaniko 镜像构建全链路配置并发闸门（429 + `Retry-After`）；单体代理热路径启用 5s 单飞 TTL 状态缓存（消除 1:1 打 `kube-apiserver`）及独立预览槽位休眠时间（`preview_last_access_at`）；全部定时巡检增加 PG 咨询锁与 8 线程调度池。
- **云表 100 万行与数据库/外部源韧性**：共享云表默认单表上限提升至 **100 万行**（远离 80% 阈值走 PG 元信息 O(1) 估算）并全路径补齐 `statement_timeout`；业务快照流式早熔断 + 500 行批量恢复；AGW 换票改按用户分锁；外部数据源增加按主机 5 连败熔断、已知模式 401 收窄重试与 AGW 契约只读保护；MCP 接入域名白名单与只读/破坏性工具拦截；自动化触发器强制 Cron ≥ 5 分钟且连续失败 5 次自动暂停；对象存储拦截 37 类危险扩展名；助手浮窗展示免责声明。
- **生产监控、探针与内网构建适配**：新增 `/api/health/{live,ready}` 与集群内 `/internal/metrics/prometheus`（JVM + HikariCP + 并发闸门 + 缓存队列指标）；K8s `site` 与 `api` 均启用 2–6 副本 HPA 与 `ServiceMonitor`/`PrometheusRule`（含 `/var/lib/rancher` 磁盘告警）；沙箱 `/tmp` 写 containerd 容器可写层（`ephemeral-storage` 1Gi/10Gi）；内网接入 Nexus PyPI/Maven 代理并修复多阶段前端及 Java `app.jar` 启动改写。

## 五、可优化与扩展项（建议的优先级）

**P0：上内网前**

1. 剩余内网验收：额度耗尽的 429 与恢复续做、应用内 AI 的作者额度归属、SkillHub 安全扫描与人工审核、真实业务数据源调用。SSO、模型路由、真实问答、生成 / 修改 / 发布和技能安装使用已通过。
2. 由 openclaw / llm-gateway 团队确认网关日志里的 `X-Project-Id: zhiye` 来源统计；`/internal/llm/route` 和个人额度扣减已实测。
3. 集群配置：`ZHIYE_CLOUD_SECRET`、正式 SSO 回调、站点通配符域名与证书、自建 k8s 沙箱和 PVC、Traefik 的 SSE 超时与请求体限制。外部服务走可跨集群访问的平台网关 / Ingress，不能填对方集群的 `*.svc` 地址。

**P1：功能补齐**

4. 星claw 飞书多维表格只读数据源：经星claw `feishu/tool-proxy` 以员工飞书身份读取，织页侧只放行多维表格只读接口；缓存、限流，默认仅自己可见；飞书令牌刷新以星claw 为准。
5. 错误信息国际化：业务异常改成 messageKey + `i18n/messages*.properties`（对齐五星AI岛写法），前端仍展示中文。
6. 看板模板的真实生成抽测与调优（9 个模板逐个生成，检查联动筛选、下钻、导出、结论文字）。
7. 数据源访问者身份透传：当前运行时固定使用应用身份；需要按员工隔离上游数据时，再与 API 网关定义并验证员工身份传递。

**P2：体验与运维**

8. ~~「继续」检查点：在确认卡上显示这一段做了什么（待办完成情况）~~（已实现：`TaskExecutor.continueProgressItems` + `ConfirmCard`）。
9. ~~版本卡位置：一个任务里有「继续」补充消息时，版本卡显示在补充消息之后~~（已实现：`orderMessagesWithSteers`）。
10. ~~没有草稿时 `GET /draft` 返回 404 会在浏览器控制台留一条红字~~（已改为 HTTP `200 null`）。
11. ~~监控：任务耗时 / 失败码分布、沙箱冷启动时间、模型调用延迟与额度错误率~~（已通过 `V29__runtime_metrics.sql` + `RuntimeMetricsService` 实现跨实例持久化汇总、p95、24h 小时级趋势、阈值告警与 Prometheus 导出，接口 `GET /api/meta/metrics` 与 `/api/meta/metrics/prometheus`）。
12. 沙箱预热池、构建缓存，缩短首个版本的等待时间。
13. 多人协作（同一应用多人编辑）、应用级审批流模板、更多领域模板。
14. ~~测试稳定性：`Client.createApp` 不应假设计划任务在创建响应里仍是 `activeTask`~~（已修复：`activeTask` 为空时直接回查应用状态）。
