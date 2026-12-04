---
name: skill-creator
description: 设计与编写高质量 Agent Skill（SKILL.md、scripts/、references/、assets/）的元规范，涵盖触发描述优化、渐进式披露、allowed-tools 安全边界与自测清单。
allowed-tools: read write edit multi_edit find_files grep_files bash
---

# Agent Skill 编写与质量自检规范

适用于在 Pallas「开发 skill」或向 SkillHub 发布团队技能时，产出可直接落地、可稳定触发且零敏感泄漏的专业技能包。

## 1. 目录结构（渐进式披露，按需加载）
- `SKILL.md`（必需，位于根目录，总行数 **≤ 500 行**）：只写核心触发条件、主工作流、强制约束与文件索引，绝不把上千行参考手册或整套组件源码直接塞进 `SKILL.md`。
- `references/`：放长文档、字段字典、行业标准、反例清单与输出模板，在 `SKILL.md` 中指明「遇到某场景时先读 `references/xxx.md`」。
- `scripts/`：放可独立离线运行的 Node.js（`.mjs`）或 Python（`.py`）工具脚本（如参数推荐、脚手架拷贝、格式 lint、自动校验），减少模型手写出错。
- `assets/`：放可复用的模板代码、样式主题、JSON 映射、组件源码或静态资源（Pallas 会完整挂载整个 `assets/` 目录供编码智能体按需读取或拷贝）。

## 2. YAML Frontmatter 规范
开头必须严格使用 `---` 包裹：
```yaml
---
name: my-domain-skill            # 小写字母/数字/连字符，不带版本号（禁止 -v1 / --）
description: 写清「做什么 + 什么时候触发」（≤ 120 字，直击用户会说的关键词）
compatibility: 仅当依赖特定运行时/工具时填写具体版本，不要写「通用」「无」等空话
allowed-tools: read grep_files find_files   # 可选：声明该技能推荐/允许的工具边界
---
```
- **高召回 `description` 写法**：同时覆盖领域名词与常见口语，例如「处理 8D 质量异常报告、根因分析与改善追踪，支持导出 Word/PDF」。
- **禁止**在 `SKILL.md` 或脚本中硬编码真实密钥、工号、`ou_xxx`/`cli_xxx` 飞书 ID 或内网真实库密码。

## 3. 指令编写 5 条铁律
1. **步骤化可执行**：用编号流程写清「第一步做什么 → 输出什么 → 如何校验」，避免泛泛口号（如「写出优雅的代码」）。
2. **输入输出契约明确**：写清字段名、数据格式、默认值与边界降级策略（空数据、超长文本、缺字段怎么处理）。
3. **脚本优先于手算**：涉及格式校验、汇总计算、模板脚手架、文档导出时，提供 `scripts/` 脚本并在 `SKILL.md` 给出精确调用命令（用 `<skill>` 指代技能根目录）。
4. **反例与红线**：列出 3～5 条最常见踩坑（例如「禁止使用原生 `<select>`」「禁止跳过校验直接交付」）。
5. **验收测试用例（Eval）**：在 `references/evals.md` 或末尾附 2～3 组典型输入与预期检查点，方便团队回归测试技能效果。

## 4. 发布前自检清单
- [ ] `SKILL.md` ≤ 500 行，frontmatter `name` 与 `description` 合法且具体；
- [ ] `SKILL.md` 中引用的每个 `references/`、`scripts/`、`assets/` 相对路径均真实存在；
- [ ] `scripts/` 下所有脚本在离线环境通过语法检查（`node --check` / `python3 -m py_compile`）；
- [ ] 无 `tmp/`、`__pycache__/`、`.DS_Store`、`.env`、真实 Token 或调试日志残留。
