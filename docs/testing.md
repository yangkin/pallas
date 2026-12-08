# 测试

## 1. 分层

| 层 | 位置 | 依赖 | 命令 |
|---|---|---|---|
| 前端类型检查 / 单测 / 构建 | `web/` | — | `cd web && npm test && npm run build`（含 `tsc -b`、主包与 `dist/cloud/assistant.js`） |
| runner 单测 | `runner/test/*.test.mjs` | `runtime/template-cache`（`dev-up.sh` 会准备） | `cd runner && npm test` |
| 黄金评测基准（离线 / 在线） | `evals/` | 离线：模板缓存 + Chrome；在线：本地 8080 | `node evals/run-eval.mjs --offline`；`node evals/run-eval.mjs --live` |
| 服务端集成测试 | `server/zhiye-server/src/test` | PostgreSQL `zhiye_test`（5433）；假上游 / 假统一认证 / 假 runner 都在测试里 | 见下 |
| 全量 CI 门禁 | `scripts/ci.sh` | PostgreSQL + Node + JDK | `bash scripts/ci.sh` |
| 功能回归（不调模型） | `e2e/qa-func.mjs` | 本地 8080 / 8083 | `cd e2e && node qa-func.mjs` |
| 页面布局巡检 | `e2e/layout-audit.mjs` | 本地 8080 | `cd e2e && node layout-audit.mjs /tmp/zhiye-audit` |
| 端到端（真实模型） | `e2e/tests/*.spec.ts`（Playwright，api / ui 两个项目） | 本地 8080 / 8083 + 模型密钥 | `cd e2e && npx playwright test` |
| 登录过期引导、继续检查点（界面） | `e2e/qa-auth-expiry.mjs`、`e2e/qa-continue.mjs` | 模拟内网实例（见第 3 节） | `ZHIYE_BASE_URL=http://127.0.0.1:8090 node e2e/qa-…mjs` |

服务端测试：

```bash
cd server && JAVA_HOME=/opt/homebrew/opt/openjdk@21 \
  JAVA_TOOL_OPTIONS="-DsocksNonProxyHosts=127.0.0.1|localhost|*.localhost" mvn -o test
# 只跑几个类
mvn -o test -pl zhiye-server -Dtest='ContinueCheckpointTest,TaskSignalRelayTest' -Dsurefire.failIfNoSpecifiedTests=false
```

本机全仓重跑建议显式隔离本机模型选择：`ZHIYE_MODEL=kimi KIMI_API_KEY=test-key INCLUDE_INTRANET=1 bash scripts/ci.sh`。测试全部使用假上游，不会消耗真实模型额度；如果不固定这两个变量，`runtime/local.env` 里的 DeepSeek 选择可能让测试因本机未加载对应密钥而返回 503。测试库会保留数据，重复全量运行前应使用干净的 `zhiye_test`，不要直接在日常业务库上运行。

- 这台机器有系统级 SOCKS 代理，不加 `socksNonProxyHosts` 时 JDBC 连 127.0.0.1 会失败。
- 配置不同的测试类（`@TestPropertySource`：`FivestarQuotaTest`、`CloudSiteLoginTest`、`SkillHubEnabledTest`）会各起一个 Spring 上下文；它们用 `currentSchema=ctx_*` 各用一个 schema，否则各上下文的任务工作进程会领走彼此的任务（配置不同，会随机失败）。新增这类测试时照抄。
- 假上游 / 假 runner 的指令开关：需求里带 `[big]`（返回分期计划）、`[turnlimit]`（撞一次步数检查点）、`[confirm]`（申请启用云服务）、`[slowstream]`（会话慢速流）、`[doc]`（会话返回文件块）、`[vue]`（计划返回 Vue 形态）等，见 `support/FakeUpstreamController.java`、`server/dev/fake-runner.mjs`。

## 2. 端到端注意事项

- 端到端用例用的是**真实模型**，每次跑都会消耗额度，全量约 30～60 分钟；每个用例用新的工作空间，不影响已有数据。
- 跑之前确认本地没有进行中的任务（会抢同一个工作进程的并发名额），并且 8080 / 8083 是最新代码（`bash scripts/dev-up.sh` 会重新打包）。
- 多个 Playwright 进程同目录跑会互相清 `test-results`，配置已按启动时间隔离；需要固定目录时 `ZHIYE_PW_OUT=test-results/xxx`。
- `qa-func.mjs` 的 K01 会让 AI 设计表结构（真实模型），之后表的数量和顺序不固定；K06 已改成按名字切到 K02 写入数据的那张表。

## 3. 模拟内网实例

不想重启 8080 时，可以另起一个只用测试库、开了模拟统一认证 / 五星AI岛 / llm-gateway、用假 runner 的实例（不打包、不覆盖 8080 正在用的 jar）：

```bash
cd server
export JAVA_HOME=/opt/homebrew/opt/openjdk@21 ZHIYE_ROOT=$(cd .. && pwd) LC_ALL=en_US.UTF-8 LANG=en_US.UTF-8 \
       JAVA_TOOL_OPTIONS="-DsocksNonProxyHosts=127.0.0.1|localhost|*.localhost"
set -a; . /tmp/claude-501/zhiye-secrets/deepseek.env; set +a; . ../scripts/env.sh   # 计划阶段走真实模型
mvn -o -q install -N -DskipTests && mvn -o -q install -DskipTests -pl zhiye-common,zhiye-api && mvn -o -q compile
P=http://127.0.0.1:8090
mvn -o -q spring-boot:run -pl zhiye-server -Dspring-boot.run.profiles=api,dev,mock -Dspring-boot.run.arguments="\
--server.port=8090 --spring.datasource.url=jdbc:postgresql://127.0.0.1:5433/zhiye_test \
--zhiye.runtime-dir=/tmp/zhiye-mockcheck/runtime --zhiye.public-base-url=$P \
--zhiye.auth.sso.gateway-url=$P/mock/sso --zhiye.auth.sso.redirect-url=$P/access_token \
--zhiye.fivestar.openclaw-base-url=$P/mock/openclaw --zhiye.fivestar.llm-gateway-base-url=$P/mock/llm-gateway \
--zhiye.runner.script=server/dev/fake-runner.mjs --zhiye.sandbox.seatbelt=false"
```

这个实例没有 site 进程，预览区会显示 404，属正常。

## 4. 黄金评测与回归覆盖

- 核心回归套件：`e2e/tests/ui-flows.spec.ts`、`api-core.spec.ts`、`api-tasks.spec.ts`、`api-import.spec.ts`、`api-cloud.spec.ts`、`ui-timeline.spec.ts`。
- 2026-12 新增后端集成/单元测试套件：
  - `Phase1SafeUpgradeTest`（`ctx_phase1`）：草稿/线上隔离、空云表快照、强制前置备份中止。
  - `GroupAHardeningTest`（`ctx_group_a`）：恢复并发写窗口、并发双恢复、同角色键扩容、同版本改名单、自动备份可见性与并发审批/二次漂移。
  - `GroupBRbacAndHandoverTest`（`ctx_group_b`）：三角色报修台账全链路 RBAC 与 6 大类交接预检/转移/体检/恢复闭环。
  - `GroupCAssistantAccuracyTest`（纯 JUnit/Mockito，11 项）：5 行点检表时区与口径、单气泡唯一主数字与 `canonicalContent`、中文数字/零值否定/同段双数纠偏、空值非数字分母 `avg`、二次聚合与导出截断透传（含飞书无 `total` + `has_more=true`）、模型空正文回退与截断保护、日报查数/完成率直答与逐来源身份。
  - `GroupDAutonomyTest`（`ctx_group_d`，9 项）：服务端整轮开工授权与 `409 BUILD_NOT_AUTHORIZED` / `GENERATE_NOT_AUTHORIZED`、条件未来/缺材料/犹豫/选项追问/字段确认 `没问题` 零创建、并发授权严格只创建一次、运行/暂停/待确认态短句只读问答、三态诚实 `steer`（`received` / `applied_current_turn` / 带真实 `queuedId` 的 `queued_next_round`）。
  - `Item2AssistantIdentityTest`（`ctx_item2_identity`）：发布站点（`site_assistant`）与工作台预览（`preview_assistant_anon` / `preview_assistant_member`）严格 fail-closed，匿名、员工 A、员工 B、应用凭据 4 场景取数身份核验。
  - `Item3LiveStateConsistencyTest`（`ctx_item3_live_state`）：统一应用级锁顺序（发布/审批/回滚/管理员强制下线/删除/云服务开关/老应用首次访问对齐）、全栈切流后元数据提交失败补偿回退、`applyMode="current"` 与 `"submitted"` 物理列类型不兼容 `409 SCHEMA_TYPE_INCOMPATIBLE`。
  - `FinalClosureReleaseAndDataTest`（`ctx_final_closure` + 临时 `ctx_legacy_v74_mig`）：全栈统一回滚与拒绝预览构建、应用级发布/回退/下线并发锁、默认 `notes` 隔离、提审后云状态变更拦截、`timestamp`/`timestamptz`/`date` v2 + v1 往返精度、真实 `V74 → V79` Flyway 迁移与交接体检 `verificationScope`。
- 2026-12 新增前端单测：`web/tests/appStatus.test.ts`、`web/tests/assistantAccuracy.test.ts`、`web/tests/groupDAutonomy.test.ts`。
- 12 个黄金业务场景评测集：`evals/cases.json`（覆盖 React CRUD、Recharts 看板、多页哈希路由、云数据库权限、云函数流水账本、应用内 AI、Vue 3 + ECharts、Python CLI 脚本、Skill 技能包、沙箱存储降级安全、390px 移动端适配、多轮增量修改）。在线评测完成后自动在 `runtime/eval-report.json` 输出通过率、平均耗时与 Token 消耗。
