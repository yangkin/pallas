# 云服务（数据库、文件存储、访问控制、云函数、应用内 AI）

生成出来的应用只有前端代码，加上一份数据、存储和权限声明。后端能力由平台统一托管，**不给每个应用起服务端进程**。
预览和发布后的站点都能用；真实的数据库凭据、模型密钥永远不下发到浏览器。

## 1. 能力范围

| 能力 | 前端用法（`window.zhiye`） | 说明 |
| --- | --- | --- |
| 数据库 | `cloud.db.list/insert/update/remove/increment/aggregate` | 每个应用一个 schema `app_{appId}`；表在 `cloud/schema.sql` 声明 |
| 文件存储 | `storage.upload/uploadFile/download/list/remove`（兼容 `cloud.storage`） | 按应用隔离的对象存储前缀；可独立开启，不创建数据库 Schema |
| 当前用户 | `user`（`{id, loginName, name, email, admin}`，未登录为 null）、`auth.login()/logout()` | 发布后按访问设置走公司统一登录 |
| 数据源 | `source.query(name, params)` | 公司内部只读接口，见 `docs/data-sources.md` |
| 云函数 | `fn.call(name, args)` | `functions/{name}.ts`，Deno 沙箱执行 |
| 应用内 AI | `ai.chat({ messages, system?, images?, json? })` | 平台代理模型调用 |

明确不支持：自建服务端（Express / Spring Boot 等）、自建 MySQL / Redis / 消息队列、定时任务。

## 2. 两种调用方式

| 场景 | 地址 | 身份 |
| --- | --- | --- |
| 预览（`/p/{buildId}/`） | `/cloud/{appId}/...`、`/cloud/{appId}/fn/...`、`/cloud/{appId}/ai/chat` | 须通过 `PreviewGrantService` 签名授权；页面注入短期应用令牌；预览路由栏可切换模拟身份：管理员 / 普通员工 / `member:<login>`（自动映射真实 `app_user.id`，未建档回退 `preview:<login>`） / 未登录 |
| 发布站点（应用子域名） | 同源 `/__zhiye/db/...`、`/__zhiye/storage...`、`/__zhiye/fn/...`、`/__zhiye/ai/chat`、`/__zhiye/source/...`、`/__zhiye/me` | 站点会话 cookie（host-only，只在这个应用的子域名上有效）；**HTML 里不放任何令牌** |

SDK 是 `web/public/cloud/sdk.js`，由 `SiteFilter` 按需注入（启用了云服务、绑定了数据源、或构建产物里用到 `zhiye.ai` / `zhiye.fn` 时）。

## 3. 发布访问设置与登录（`app_site_access`，V16 迁移）

- 访问级别：`public` 内网公开（默认）/ `login` 员工登录 / `members` 指定人员（登录名名单，最多 500 人）。
- 管理员 = 作者 + 管理员名单；权限预设里的「管理员」指这些人。
- 非 `public` 级别需要平台接入了统一登录（`zhiye.auth.mode=sso`，见 `docs/sso.md`），否则接口返回 409 `SSO_UNAVAILABLE`。
- 登录流程：站点 `/__zhiye/auth/login` → 平台 `/api/auth/site/start?app=` → 公司 SSO → 平台发 60 秒一次性码（`site_sso_code`）→ 站点 `/__zhiye/auth/finish` 换成站点会话（`site_session`，7 天，库里只存哈希）。退出：`/__zhiye/auth/logout`。
- 发布前检查：表的预设需要识别身份（`own`、`own_admin_read`、`admin_write`），而访问级别是「内网公开」时，拒绝发布并提示改访问设置。

## 4. 表结构与权限规则

- `cloud/schema.sql`：只允许 `create table` / `alter table add column` / `create index`；类型 `text/int/bigint/real/numeric/boolean/date/timestamp/timestamptz/jsonb`（varchar 按 text 处理）。
  任务或代码保存成功后自动补建新表新列，已有的列不删也不改类型。每张表自动带 `id`、`created_by`、`created_by_name`、`created_at`、`updated_at`、`updated_by`。
- `cloud/policies.json`（`CloudPolicy` 解析和校验，在接口层执行）：

  ```json
  { "tables": { "orders": {
      "preset": "own_admin_read",
      "fields": { "qty": { "required": true, "min": 0 }, "code": { "unique": true }, "status": { "enum": ["待审", "通过", "驳回"] } },
      "transitions": { "status": [ { "from": "待审", "to": ["通过", "驳回"], "by": "admin" } ] } } } }
  ```

  | 预设 | 含义 |
  | --- | --- |
  | `shared`（默认） | 所有人可看可改 |
  | `admin_write` | 所有人可看，管理员可改 |
  | `own` | 每人只看和改自己的 |
  | `own_admin_read` | 自己提交，管理员看全部 |
  | `anon_submit` | 免登录可提交，管理员查看 |
  | `function_write` | 所有人可看，仅云函数可写（前端禁止增删改） |

  `transitions.by`：`anyone` / `admin` / `owner` / `function`（只允许云函数改）。新记录的状态只能是流程起点。
- **菜单权限与多角色声明式行级 RBAC**：`cloud/policies.json` 支持声明 `menus`、`roles` 以及表级 `allowMenus`、`allowRoles`、`readRoles`、`writeRoles`、`readAllRoles`、`readAllMenus`、`ownerField`、`assigneeField`（`own`/`own_admin_read` 表配置 `assigneeField` 后，本人创建或指派给本人的记录可读写，禁止非管理员篡改 `ownerField`，删除保持严格仅创建人可删；`readAllRoles`/`readAllMenus` 允许主管等角色只读汇总全部行）。
- **统一指标口径（`cloud/metrics.json`，可选）**：集中声明业务指标的名称、目标表、过滤口径与时间范围，供应用内 AI 助手按版本隔离读取（发布态严格读 `publishedVersionId`）。
- **线上/草稿结构与策略隔离（V75–V79）**：
  - `app_cloud_table` 同时维护草稿列/策略（`columns`/`policy`）与线上快照列/策略（`published_columns`/`published_policy`），`app.published_cloud_state` 明确区分 `initialized`（含空云表上线）、`reconciled_from_git` 与 `uninitialized`；跨 JVM（`api:8080` 与 `site:8083`）元数据缓存以 `publishedCacheScope`（`published_version_id:published_cloud_state:updated_at`）为键，回退或上线即时失效。
  - **统一线上态并发锁与物理列兼容检查**：`AppPublishLockService` 以固定锁顺序（`AppPublishLock → schemaLock → DB tx`）统一协调普通发布、审批上线、回滚、普通下线、管理员强制下线、删除、云服务启停及老应用首次访问对齐（并发冲突返回 `409 PUBLISH_IN_PROGRESS`）；全栈切流后若元数据事务提交失败，自动补偿回退/停机已切流运行时。当已有物理表列类型与目标版本声明不兼容时，无论 `applyMode="submitted"` 还是 `applyMode="current"`（按最新配置发布），预检与发布/审批均拦截并返回 `409 SCHEMA_TYPE_INCOMPATIBLE`。
  - 若线上旧版仍在使用默认占位 `notes` 表，草稿新增正式 `cloud/schema.sql` 表时不会物理删除 `notes`，而是标记 `draft_hidden = true` 仅从草稿隐藏，确保线上旧版 `notes` 读写不断。
  - 老应用升级由 `LegacyReleaseReconciler` 结合 Git 历史与最近已批准的 `publish_request` 自动对齐线上快照；`V79` 自动纳入「同代码版本但在控制台改过访问名单」的存量应用，生成 `effectivePublished`、`verifiedBasis`、`pendingDiffs`、`manualReviewItems`。
- **共享云表容量、查询超时与危险文件拦截（V80–V81）**：
  - 单应用最多 50 张表（每表 ≤ 40 列），**单表行数上限默认 1,000,000 行（100 万行，`ZHIYE_DB_CLOUD_MAX_ROWS_PER_TABLE`）**，远离 80% 阈值时通过 `pg_class`/`pg_stat_user_tables` 做 O(1) 估算、逼近上限时精确 `count(*)`；单应用默认容量 200 MB（管理员可按应用调大）、单行 ≤ 256 KB、单字段 ≤ 128 KB、写入限流 30 次/秒（批量写入/事务仅计 1 次）。
  - 所有共享云表查询、聚合、导出与写入均施加 `SET LOCAL statement_timeout`（查询默认 10s，导出 30s，SQLState `57014` 映射为 `503 CLOUD_BUSY`），防止单个慢查询拖垮连接池。
  - 对象存储（`CloudService.putFile`）单文件 ≤ 10 MB、每应用最多 200 文件，拒绝 `.exe/.dll/.sh/.bat/.msi/.apk/.svg` 等 37 类危险扩展名上传（`.html` 等下载强制 `Content-Disposition: attachment` + `X-Content-Type-Options: nosniff`）。
  - `CloudService`、`ServiceCrypto`、`PreviewGrantService` 在 `prod`/`k8s` Profile 下统一强制校验 `ZHIYE_CLOUD_SECRET` 非默认串且长度 ≥ 24 位。
- **业务数据快照与恢复（`CloudDataSnapshotService`）**：
  - 恢复前先取应用级咨询锁（并发双恢复返回 `409 RESTORE_IN_PROGRESS`）并按表名字典序 `LOCK TABLE ... IN ACCESS EXCLUSIVE MODE`（并发写超时返回 `503 CLOUD_DATA_RESTORING`），再强制生成可用恢复前快照（超限/失败返回 `409 PRE_RESTORE_BACKUP_OVERSIZE` / `PRE_RESTORE_BACKUP_FAILED` 并中止恢复，原表数据零损失）。
  - 捕获采用**流式逐行序列化计数**，累计超 15 MB 立即早退中止不撑爆堆内存；恢复先完成前置备份再加载目标快照 JSON，并以 **500 行分片 JDBC `batchUpdate`** 写入以缩短 `ACCESS EXCLUSIVE` 锁表时间。
  - 发布与回退的自动备份在独立 `REQUIRES_NEW` 事务中执行（位于 `apps.lock(appId)` 之前以避免外键自死锁），结果持久化到 `app_release_snapshot`（`succeeded` / `skipped_oversize` / `failed` / `not_applicable`）。
  - 时间字段往返：`format_version = 2` 记录 `captured_zone`；`timestamp without time zone` 按本地钟表时间 `LocalDateTime` 序列化/回写，`timestamptz` 按精确 `Instant` 往返，`date` 按 `YYYY-MM-DD` 往返；恢复旧版 `format_version = 1` 快照时自动将带 `Z`/偏移量的 `timestamp` 字符串折算回 `captured_zone`（默认系统时区）并在返回中标注 `legacyTimestampCompatApplied: true`。
- **聚合查询增强**：`CloudService.aggregate()` 的 `where` 支持 JSON 数组（如 `status__in: ["待处理","处理中"]`）；`dateGroupBy` 同时兼容 `column`/`unit` 与 `field`/`grain`；对 `timestamp`/`timestamptz` 列传入纯日期 `YYYY-MM-DD` 时自动展开为本地整天半开区间 `[start, nextDay)`。
- 错误：未知字段、类型不符、违反规则返回 400（中文说明，`code` 如 `CLOUD_BAD_VALUE`）；401 需要登录，403 没有权限（菜单越权 `MENU_FORBIDDEN`），409 并发/快照冲突，503 恢复锁表超时。
- 数据控制台（工作台「云服务」→ 数据 / 文件 / 函数 / 访问设置）：表格查看与编辑、CSV / Excel 导入导出、清空测试数据、切换预设、文件管理、函数调用记录。接口在 `CloudConsoleController`（`/api/apps/{id}/cloud/console/...`、`/api/apps/{id}/access`）。

## 5. 云函数（`FunctionService`）

- 代码：`functions/{name}.ts`，默认导出 `async (args, ctx) => 返回值`，跟着版本走；内置技能 `cloud-functions` 给出写法。
- 执行：每次调用起一个 Deno 进程（宿主脚本 `packages/fn-runtime/host.ts`，路径配置 `zhiye.functions.deno`）。不能读写文件、读环境变量、起子进程；网络只能访问平台的 `/fnapi`（带本次调用的临时令牌）。
- `ctx`：`db`（含 `get`、`transaction` 原子事务；不受预设限制，但字段规则和状态流转照样生效）、`storage`、`source`、`ai`、`log`、`user`。
- 限制：分级超时（普通 **10 秒** / 外部数据源或飞书 **30 秒** / 含 `ctx.ai` **90 秒**）、128 MB V8 堆、返回最大 1 MB；单实例受并发信号量保护（`ZHIYE_FUNCTION_MAX_CONCURRENCY`，默认 8，超限返回 `429 FN_CONCURRENCY_LIMIT` + `Retry-After`）；支持 `ZHIYE_DENO_DIR` 指向本地 `emptyDir` 隔离缓存。每次调用写一条记录；对话修改时最近的报错会附进指令（「读取云函数报错日志」）。

## 6. 应用内 AI（`AppAiService`）

- 复用平台的上游模型客户端，密钥只在服务端。
- 单次限制：最多 40 条消息、6 万字、4 张图（单张 4 MB）、`max_tokens` 最大 4096；每个应用每分钟最多 60 次（超过返回 429 `AI_RATE_LIMITED`）。支持流式。
- 内置技能 `app-ai` 给出摘要、分类、字段抽取、看图识别的写法。

## 7. 涉及的代码

| 位置 | 内容 |
| --- | --- |
| `server/.../cloud/CloudService.java` | 控制面（启用、表结构应用）+ 数据面（CRUD、聚合、存储） |
| `server/.../cloud/AppStorageService.java` | V64 独立存储开关、工作空间鉴权、兼容历史前缀、托管服务令牌 |
| `server/.../cloud/CloudPolicy.java` | `policies.json` 解析、预设、字段规则、状态流转 |
| `server/.../cloud/AccessService.java` | 访问级别、管理员、预览身份、站点会话、一次性登录码 |
| `server/.../site/SiteFilter.java` | 预览 / 发布站点、SDK 注入、同源 `/__zhiye/*`、登录拦截 |
| `server/.../cloud/FunctionService.java`、`FnApiController.java` | 云函数执行与 `ctx` 回调接口 |
| `server/.../cloud/AppAiService.java` | 应用内 AI 代理 |
| `server/.../cloud/CloudDataSnapshotService.java` | 业务数据快照（v2 时间往返与 v1 兼容）、强制前置备份、并发恢复锁与 `REQUIRES_NEW` 自动备份 |
| `server/.../cloud/LegacyReleaseReconciler.java` | 存量老应用线上快照对齐与同版本控制台改名单审计 |
| `server/.../app/ReleaseSnapshotService.java` | 发布预检、配置指纹与云状态漂移评估、物理表列类型兼容性校验、持久化发布/回退历史 |
| `server/.../app/AppPublishLockService.java` | 应用级统一线上态并发锁（发布/审批/回滚/管理员下线/删除/云服务启停/老应用对齐） |
| `web/src/workbench/CloudConsole.tsx` | 数据控制台、业务数据快照恢复与访问/RBAC 设置 |

测试：`CloudSchemaTest`、`CloudAccessTest`、`CloudSiteLoginTest`（`support/FakeSsoController`）、`CloudFunctionTest`、`AppAiTest`、`ConfirmCardTest`、`AppMenuAndDataPermissionTest`、`Phase1SafeUpgradeTest`、`GroupAHardeningTest`、`GroupBRbacAndHandoverTest`、`FinalClosureReleaseAndDataTest`、`Item3LiveStateConsistencyTest`、`CapacityRuntimeHardeningTest`、`CapacityDbAndSecurityHardeningTest`、`MultiUserConcurrencyStressTest`。
