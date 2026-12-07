package com.tcl.csot.zhiye.service.skillhub;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.exception.ApiException;
import com.tcl.csot.zhiye.util.Db;
import com.tcl.csot.zhiye.util.Ids;
import com.tcl.csot.zhiye.service.repo.GitService;
import com.tcl.csot.zhiye.repository.VersionRepository;
import com.tcl.csot.zhiye.entity.VersionRow;
import org.springframework.stereotype.Service;

import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;

/**
 * 创建应用 / 对话时引用技能：自己的「开发skill」应用 + 从 SkillHub 安装的技能 + 平台内置技能。
 * 技能的 SKILL.md、references/、scripts/ 文本文件放进 agent 目录（不是用户项目）的 skills/{name}/ 下，
 * 并在指令里要求遵循这些技能。
 */
@Service
public class SkillRefs {
    public static final int MAX_SKILLS = 5;
    public static final String BUILTIN_PREFIX = "builtin:";
    /** 落盘给编码智能体只读目录的总预算（8 MB）：足够容纳含 scripts/ + references/ + assets/ 组件库的完整技能包 */
    public static final int MAX_TOTAL_BYTES = 8 * 1024 * 1024;
    private static final int MAX_SINGLE_FILE_BYTES = 1024 * 1024;

    public static boolean isBuiltinId(String id) {
        return id != null && id.startsWith(BUILTIN_PREFIX)
                && SkillMeta.VALID_NAME.matcher(id.substring(BUILTIN_PREFIX.length())).matches();
    }

    public static String builtinName(String id) {
        return isBuiltinId(id) ? id.substring(BUILTIN_PREFIX.length()) : null;
    }

    public record Placed(String name, Path dir) {}

    public record Builtin(String name, String description, Path dir) {}

    /** 一个被引用的技能（不论来自应用、SkillHub 安装还是内置），以及它的 SKILL.md 原文 */
    public record Resolved(String name, String description, String markdown, Path dir, String appId) {}

    private final AppRepository apps;
    private final VersionRepository versions;
    private final GitService git;
    private final com.tcl.csot.zhiye.config.ZhiyeProperties props;
    private SkillHubInstallService installs;

    public SkillRefs(AppRepository apps, VersionRepository versions, GitService git, com.tcl.csot.zhiye.config.ZhiyeProperties props) {
        this.apps = apps;
        this.versions = versions;
        this.git = git;
        this.props = props;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setInstalls(SkillHubInstallService installs) { this.installs = installs; }

    public List<SkillMeta> builtinCatalog() {
        List<SkillMeta> out = new ArrayList<>();
        Path root = props.rootPath().resolve("packages/builtin-skills");
        if (!Files.isDirectory(root)) return out;
        try (var dirs = Files.list(root)) {
            for (Path d : dirs.sorted().toList()) {
                Path md = d.resolve("SKILL.md");
                if (!Files.isRegularFile(md)) continue;
                SkillMeta m = SkillMeta.parse(Files.readString(md));
                if (m.validName() && m.description() != null) out.add(m);
            }
        } catch (Exception ignored) { }
        return out;
    }

    /**
     * 前端「技能 → 内置技能」高频高收益精选清单（按命中率与价值排序）：
     * 用户既可依赖系统自动命中加载，也可点击任意一项强制挂载（builtin:<name>）。
     */
    private static final List<String> USER_FACING_BUILTIN_ORDER = List.of(
            "frontend-design-system",
            "forms-and-tables",
            "charts-dashboard",
            "docx-report-export",
            "pptx-slide-deck",
            "excel-csv-to-dashboard",
            "excel-import-export",
            "feishu-ecosystem",
            "mfg-spc-quality-closed-loop",
            "skill-creator"
    );

    /** 给前端展示的精选内置技能：name、标题（SKILL.md 第一个 # 标题）、说明 */
    public List<Map<String, String>> builtinList() {
        Map<String, SkillMeta> byName = new LinkedHashMap<>();
        for (SkillMeta m : builtinCatalog()) byName.put(m.rawName(), m);
        List<Map<String, String>> out = new ArrayList<>();
        for (String key : USER_FACING_BUILTIN_ORDER) {
            SkillMeta m = byName.get(key);
            if (m == null) continue;
            String md = readBuiltin(m.rawName(), "SKILL.md");
            String title = md == null ? m.rawName() : md.lines().filter(l -> l.startsWith("# ")).map(l -> l.substring(2).trim()).findFirst().orElse(m.rawName());
            out.add(Map.of("name", m.rawName(), "title", title, "description", m.description()));
        }
        return out;
    }

    /** 已安装的 SkillHub 技能（给「我的技能」列表和技能名解析用） */
    public List<Map<String, Object>> hubList(String ws) {
        if (installs == null) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        for (SkillHubInstallService.Install i : installs.list(ws)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", i.id());
            m.put("name", i.name());
            m.put("title", i.name());
            m.put("description", i.description());
            m.put("version", i.version());
            m.put("source", "skillhub");
            m.put("skillId", i.skillId());
            m.put("updatedAt", i.updatedAt() == null ? null : Db.iso(i.updatedAt()));
            out.add(m);
        }
        return out;
    }

    /** 读取内置技能里的一个文本文件（问答的 read_skill 用）；名称或路径不合法返回 null */
    public String readBuiltin(String name, String rel) {
        if (name == null || !SkillMeta.VALID_NAME.matcher(name).matches()) return null;
        Path dir = props.rootPath().resolve("packages/builtin-skills").resolve(name).normalize();
        Path f = dir.resolve(rel == null || rel.isBlank() ? "SKILL.md" : rel).normalize();
        if (!f.startsWith(dir) || !Files.isRegularFile(f)) return null;
        try {
            if (Files.size(f) > 64 * 1024) return null;
            byte[] data = Files.readAllBytes(f);
            return isText(data) ? new String(data, StandardCharsets.UTF_8) : null;
        } catch (Exception e) {
            return null;
        }
    }

    public List<Builtin> placeBuiltin(Path agentDir, Set<String> taken) throws Exception {
        List<Builtin> out = new ArrayList<>();
        Path root = props.rootPath().resolve("packages/builtin-skills");
        for (SkillMeta m : builtinCatalog()) {
            if (taken.contains(m.rawName())) continue;
            Path src = root.resolve(m.rawName());
            if (!Files.isRegularFile(src.resolve("SKILL.md"))) continue;
            Path dst = agentDir.resolve("skills").resolve(m.rawName());
            try (var walk = Files.walk(src)) {
                for (Path f : walk.toList()) {
                    Path t = dst.resolve(src.relativize(f).toString());
                    if (Files.isDirectory(f)) Files.createDirectories(t);
                    else if (Files.isRegularFile(f) && Files.size(f) <= 64 * 1024) { Files.createDirectories(t.getParent()); Files.copy(f, t, java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
                }
            }
            out.add(new Builtin(m.rawName(), m.description(), dst));
        }
        return out;
    }

    public static String catalogInstruction(List<Builtin> builtins) {
        if (builtins.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("\n\n## 其他可用内置技能（按需加载）\n如后续需要用到以下补充技能，可用 `read` 读取对应 `SKILL.md`；不相关不用读：\n");
        for (Builtin b : builtins) sb.append("- ").append(b.name()).append("：").append(b.description()).append("（")
                .append(b.dir().resolve("SKILL.md").toString().replace('\\', '/')).append("）\n");
        return sb.toString();
    }

    private static final java.util.regex.Pattern RE_VISUAL = java.util.regex.Pattern.compile("(?i)视觉|风格|主题|美化|配色|布局|改版|设计|高级感|大屏|排版|界面优化|(?<![a-z0-9])(ui|ux)(?![a-z0-9])");
    private static final java.util.regex.Pattern RE_EXCEL_DASH = java.util.regex.Pattern.compile("(?i)(?<![a-z0-9])(excel|xlsx|csv)(?![a-z0-9]).*(看板|分析|报表|图表|大屏|仪表盘)|(看板|分析|报表|仪表盘).*(?<![a-z0-9])(excel|xlsx|csv)(?![a-z0-9])");
    private static final java.util.regex.Pattern RE_EXCEL_IO = java.util.regex.Pattern.compile("(?i)(?<![a-z0-9])(excel|xlsx|csv)(?![a-z0-9])|导入表格|导出表格|导出.*表");
    private static final java.util.regex.Pattern RE_DOCX = java.util.regex.Pattern.compile("(?i)(?<![a-z0-9])(word|docx|8d)(?![a-z0-9])|打印.*pdf|导出.*pdf|报告.*导出|评审单|对账单|周报|月报|验收报告|公文");
    private static final java.util.regex.Pattern RE_PPTX = java.util.regex.Pattern.compile("(?i)(?<![a-z0-9])(ppt|pptx)(?![a-z0-9])|幻灯片|演示文稿|演示稿|述职|复盘|路演|宣讲|汇报页");
    private static final java.util.regex.Pattern RE_CHARTS = java.util.regex.Pattern.compile("(?i)数据面板|看板|大屏|驾驶舱|仪表盘|图表|折线|柱状|饼图|面积图|趋势|统计|(?<![a-z0-9])kpi(?![a-z0-9])|指标卡|报表|分析|可视化");
    private static final java.util.regex.Pattern RE_FORMS = java.util.regex.Pattern.compile("(?i)台账|表单|审批|申请|登记|录入|列表|管理系统|工作台|(?<![a-z0-9])crud(?![a-z0-9])|工单|排班|库存|索赔|巡检|明细|筛选");
    private static final java.util.regex.Pattern RE_MFG = java.util.regex.Pattern.compile("(?i)良率|(?<![a-z0-9])(spc|cpk|fab|8d|mes|oee)(?![a-z0-9])|产线|晶圆|面板厂|液晶面板|显示面板|机台|点检|缺陷|制程|华星|良率异常");
    private static final java.util.regex.Pattern RE_FEISHU = java.util.regex.Pattern.compile("(?i)飞书|(?<![a-z0-9])(feishu|bitable)(?![a-z0-9])|多维表格|飞书机器人|群通知|飞书卡片");
    private static final java.util.regex.Pattern RE_SPRING = java.util.regex.Pattern.compile("(?i)(?<![a-z0-9])(spring\\s*boot|springboot|maven)(?![a-z0-9])|(?<![a-z0-9])java(?![a-z0-9]).*后端");

    /**
     * 高命中率内置技能自动匹配器：按项目形态、上传附件与用户需求精准挑选 1～2 个收益最高的内置技能直接内联生效，
     * 避免被动软提示导致模型跳过读取，同时不塞入无关规范浪费 Token。
     */
    public static List<String> autoMatchBuiltinSkills(String text, String projectKind, List<String> assetPaths, boolean isGenerate) {
        String kind = projectKind == null ? "template" : projectKind;
        if ("skill".equals(kind)) return List.of("skill-creator");
        if ("script".equals(kind)) return List.of("python-js-automation-scripts");

        String probe = text == null ? "" : text;
        boolean hasSpreadsheet = assetPaths != null && assetPaths.stream()
                .anyMatch(p -> p != null && (p.toLowerCase(Locale.ROOT).endsWith(".xlsx") || p.toLowerCase(Locale.ROOT).endsWith(".csv")));

        LinkedHashSet<String> domain = new LinkedHashSet<>();
        if (hasSpreadsheet || RE_EXCEL_DASH.matcher(probe).find()) domain.add("excel-csv-to-dashboard");
        if (RE_MFG.matcher(probe).find()) domain.add("mfg-spc-quality-closed-loop");
        if (RE_PPTX.matcher(probe).find()) domain.add("pptx-slide-deck");
        if (RE_DOCX.matcher(probe).find()) domain.add("docx-report-export");
        if (RE_FEISHU.matcher(probe).find()) domain.add("feishu-ecosystem");
        if ("service".equals(kind) && RE_SPRING.matcher(probe).find()) domain.add("vue-springboot-enterprise");
        if (!"static".equals(kind) && !"vue".equals(kind) && RE_CHARTS.matcher(probe).find()) domain.add("charts-dashboard");
        if (!"static".equals(kind) && RE_FORMS.matcher(probe).find()) domain.add("forms-and-tables");
        if (!domain.contains("excel-csv-to-dashboard") && RE_EXCEL_IO.matcher(probe).find()) domain.add("excel-import-export");

        LinkedHashSet<String> picked = new LinkedHashSet<>();
        // 首次生成网页类应用或明确要求视觉/改版时，必装 frontend-design-system 显著抬升首屏设计完成度
        boolean wantVisual = isGenerate || RE_VISUAL.matcher(probe).find();
        for (String d : domain) {
            if (picked.size() >= (wantVisual ? 1 : 2)) break;
            picked.add(d);
        }
        if (wantVisual && picked.size() < 2) {
            picked.add("frontend-design-system");
        }
        // 若首次生成且没命中具体垂类，再补一个最通用的高收益交互基线
        if (isGenerate && picked.size() < 2 && !"static".equals(kind)) {
            if (!picked.contains("forms-and-tables") && !picked.contains("charts-dashboard")) {
                picked.add("forms-and-tables");
            }
        }
        return List.copyOf(picked);
    }

    /** 将自动命中的高频内置技能精炼内联到编码指令中（单技能最多 3200 字，总计最多 6000 字），确保 100% 生效且省去额外 read 轮次。 */
    public String inlinedBuiltinInstruction(List<Builtin> autoLoaded) {
        if (autoLoaded == null || autoLoaded.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("\n\n## 已自动加载的高频内置技能（直接遵循，无需再用 read 重复读取以下 SKILL.md）\n");
        int budget = 6000;
        for (Builtin b : autoLoaded) {
            if (budget <= 200) break;
            String md = readBuiltin(b.name(), "SKILL.md");
            if (md == null || md.isBlank()) continue;
            // 去掉 frontmatter 节省 Token
            String body = md.replaceFirst("(?s)^---\\r?\\n.*?\\r?\\n---\\r?\\n*", "").trim();
            int cap = Math.min(3200, budget);
            if (body.length() > cap) body = body.substring(0, cap) + "\n…（详细扩展见 " + b.dir().resolve("SKILL.md").toString().replace('\\', '/') + "）";
            budget -= body.length();
            sb.append("\n### [内置技能：").append(b.name()).append("]\n").append(body).append('\n');
        }
        return sb.toString();
    }

    public String builtinTitle(String name) {
        String md = readBuiltin(name, "SKILL.md");
        if (md == null) return name;
        return md.lines().filter(l -> l.startsWith("# ")).map(l -> l.substring(2).trim()).findFirst().orElse(name);
    }

    /** 校验 skillAppIds：最多 MAX_SKILLS 个；支持「开发skill」应用、SkillHub 安装（hub_ 前缀）与平台内置技能（builtin: 前缀） */
    public List<String> validate(String ws, JsonNode ids) {
        if (ids == null || ids.isNull()) return List.of();
        if (!ids.isArray()) throw ApiException.validation("skillAppIds 必须是数组");
        if (ids.size() > MAX_SKILLS) throw ApiException.validation("一次最多引用 " + MAX_SKILLS + " 个技能");
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (JsonNode n : ids) {
            String id = n.asText("");
            if (isBuiltinId(id)) {
                String bName = builtinName(id);
                if (readBuiltin(bName, "SKILL.md") == null) throw ApiException.validation("引用的内置技能不存在：" + bName);
            } else if (SkillHubInstallService.isHubId(id)) {
                if (installs == null || installs.find(ws, id).isEmpty()) throw ApiException.validation("引用的 SkillHub 技能不存在或已卸载");
            } else {
                AppRow app = apps.find(ws, id).filter(a -> a.visible() && a.isSkill())
                        .orElseThrow(() -> ApiException.validation("引用的技能不存在或不属于你"));
                if (app.currentVersionId() == null) throw ApiException.validation("技能「" + app.name() + "」还没有生成完成，暂时不能引用");
            }
            out.add(id);
        }
        return List.copyOf(out);
    }

    public List<String> validate(String ws, List<String> ids) {
        return validate(ws, ids == null ? null : com.tcl.csot.zhiye.util.Json.M.valueToTree(ids));
    }

    /** 解析引用的技能（应用 + SkillHub 安装 + 内置技能），供问答 / 计划使用 */
    public List<Resolved> resolveAll(String ws, List<String> skillAppIds) {
        List<String> ids = normalizeIds(skillAppIds);
        if (ids.isEmpty()) return List.of();
        List<Resolved> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String id : ids) {
            Resolved r = isBuiltinId(id) ? resolveBuiltin(builtinName(id))
                    : SkillHubInstallService.isHubId(id) ? resolveHub(ws, id) : resolveApp(id);
            if (r == null || !seen.add(r.name())) continue;
            out.add(r);
        }
        return out;
    }

    private Resolved resolveBuiltin(String name) {
        if (name == null) return null;
        String md = readBuiltin(name, "SKILL.md");
        if (md == null) return null;
        SkillMeta meta = SkillMeta.parse(md);
        Path dir = props.rootPath().resolve("packages/builtin-skills").resolve(name).normalize();
        return new Resolved(name, meta.description() != null ? meta.description() : "", md, dir, null);
    }

    private static List<String> normalizeIds(List<String> ids) {
        if (ids == null || ids.isEmpty()) return List.of();
        LinkedHashSet<String> set = new LinkedHashSet<>();
        for (String id : ids) if (id != null && !id.isBlank()) set.add(id.trim());
        return set.stream().limit(MAX_SKILLS).toList();
    }

    private Resolved resolveHub(String ws, String id) {
        if (installs == null) return null;
        return installs.find(ws, id).map(i -> {
            Path dir = i.existingDir(props, ws);
            String md = readText(dir.resolve("SKILL.md"), 128 * 1024);
            if (md == null) return null;
            SkillMeta meta = SkillMeta.parse(md);
            String name = meta.rawName() != null && meta.validName() ? meta.rawName() : i.skillSlug();
            return new Resolved(name, meta.description() != null ? meta.description() : i.description(), md, dir, null);
        }).orElse(null);
    }

    private Resolved resolveApp(String id) {
        Optional<AppRow> appOpt = apps.findById(id).filter(a -> a.deletedAt() == null && a.currentVersionId() != null);
        if (appOpt.isEmpty()) return null;
        AppRow app = appOpt.get();
        VersionRow v = versions.find(app.currentVersionId()).orElse(null);
        if (v == null) return null;
        String md;
        try {
            md = git.readFile(app.id(), v.gitCommit(), "SKILL.md").map(b -> new String(b, StandardCharsets.UTF_8)).orElse(null);
        } catch (java.io.IOException e) {
            return null;
        }
        if (md == null) return null;
        SkillMeta meta = SkillMeta.parse(md);
        String name = SkillHubService.folderName(app, md);
        return new Resolved(name, meta.description(), md, null, app.id());
    }

    /** 过滤技能包内不该落盘/暴露的系统或无关目录，完整保留 scripts/、references/、assets/、templates/ 等全部技能资源 */
    public static boolean shouldCopySkillPath(String rel) {
        if (rel == null || rel.isBlank()) return false;
        String p = rel.replace('\\', '/');
        while (p.startsWith("/")) p = p.substring(1);
        if (p.isEmpty() || p.equals("SKILL.md")) return false;
        String[] segs = p.split("/");
        for (String seg : segs) {
            if (seg.isEmpty() || seg.equals(".") || seg.equals("..")) return false;
            if (seg.equals(".git") || seg.equals("node_modules") || seg.equals("__MACOSX")
                    || seg.equals(".DS_Store") || seg.equals(".zhiye") || seg.equals(".pi")) return false;
            if (seg.toLowerCase(Locale.ROOT).startsWith(".env")) return false;
        }
        return true;
    }

    /** 写入 {agentDir}/skills/{name}/…（完整拷贝 SKILL.md、scripts/、references/、assets/ 等技能资源，总量不超过 8 MB） */
    public List<Placed> place(Path agentDir, List<String> skillAppIds) throws Exception {
        List<Placed> placed = new ArrayList<>();
        Set<String> names = new HashSet<>();
        int[] budget = {MAX_TOTAL_BYTES};
        List<Resolved> resolved = resolveAllFromAnyWorkspace(skillAppIds);
        for (Resolved r : resolved) {
            String unique = r.name();
            for (int i = 2; !names.add(unique); i++) unique = r.name() + "-" + i;
            Path dir = agentDir.resolve("skills").resolve(unique);
            Files.createDirectories(dir);
            if (!write(dir, "SKILL.md", r.markdown().getBytes(StandardCharsets.UTF_8), budget)) continue;
            if (r.dir() != null) {
                copyTree(r.dir(), dir, budget);
            } else if (r.appId() != null) {
                VersionRow v = versions.find(apps.findById(r.appId()).orElseThrow().currentVersionId()).orElse(null);
                if (v != null) {
                    List<GitService.FileEntry> entries = new ArrayList<>(git.listFiles(r.appId(), v.gitCommit()));
                    entries.sort(Comparator.comparingInt((GitService.FileEntry f) -> copyPriority(f.path()))
                            .thenComparing(GitService.FileEntry::path));
                    for (var f : entries) {
                        if (!shouldCopySkillPath(f.path())) continue;
                        if (f.size() > MAX_SINGLE_FILE_BYTES || f.size() > budget[0]) continue;
                        byte[] data = git.readFile(r.appId(), v.gitCommit(), f.path()).orElse(null);
                        if (data == null || data.length > MAX_SINGLE_FILE_BYTES) continue;
                        write(dir, f.path(), data, budget);
                    }
                }
            }
            placed.add(new Placed(unique, dir));
        }
        return placed;
    }

    private static int copyPriority(String p) {
        if (p.startsWith("scripts/")) return 0;
        if (p.startsWith("references/")) return 1;
        if (p.startsWith("assets/")) return 2;
        return 3;
    }

    /** place 的解析不做工作空间校验（任务里的 id 已经在创建 / 发送时校验过）；SkillHub 安装按记录里的工作空间找目录 */
    private List<Resolved> resolveAllFromAnyWorkspace(List<String> skillAppIds) {
        List<String> ids = normalizeIds(skillAppIds);
        if (ids.isEmpty()) return List.of();
        List<Resolved> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String id : ids) {
            Resolved r;
            if (isBuiltinId(id)) {
                r = resolveBuiltin(builtinName(id));
            } else if (SkillHubInstallService.isHubId(id)) {
                r = installs == null ? null : installs.findAny(id).map(i -> {
                    Path dir = i.existingDir(props, i.workspaceId());
                    String md = readText(dir.resolve("SKILL.md"), 128 * 1024);
                    if (md == null) return null;
                    SkillMeta meta = SkillMeta.parse(md);
                    String name = meta.rawName() != null && meta.validName() ? meta.rawName() : i.skillSlug();
                    return new Resolved(name, meta.description() != null ? meta.description() : i.description(), md, dir, null);
                }).orElse(null);
            } else {
                r = resolveApp(id);
            }
            if (r != null && seen.add(r.name())) out.add(r);
        }
        return out;
    }

    private void copyTree(Path src, Path dst, int[] budget) throws Exception {
        if (!Files.isDirectory(src)) return;
        try (var walk = Files.walk(src)) {
            List<Path> files = walk.filter(f -> !Files.isDirectory(f)).sorted((a, b) -> {
                String pa = src.relativize(a).toString().replace('\\', '/');
                String pb = src.relativize(b).toString().replace('\\', '/');
                int cmp = Integer.compare(copyPriority(pa), copyPriority(pb));
                return cmp != 0 ? cmp : pa.compareTo(pb);
            }).toList();
            for (Path f : files) {
                String p = src.relativize(f).toString().replace('\\', '/');
                if (!shouldCopySkillPath(p)) continue;
                long size = Files.size(f);
                if (size > MAX_SINGLE_FILE_BYTES || size > budget[0]) continue;
                byte[] data = Files.readAllBytes(f);
                write(dst, p, data, budget);
            }
        }
    }

    /**
     * 计划阶段用：只读每个技能的 SKILL.md，拼成一段文本（总预算 8KB）。
     * 计划阶段没有 agent 目录，不需要落文件；内容只用于让计划遵循技能的规范。
     */
    public String planContext(String ws, List<String> skillAppIds) throws Exception {
        List<Resolved> all = resolveAll(ws, skillAppIds);
        if (all.isEmpty()) return "";
        StringBuilder out = new StringBuilder();
        int budget = 8000;
        for (Resolved r : all) {
            if (budget <= 0) break;
            String md = r.markdown();
            String text = md.length() > budget ? md.substring(0, budget) + "\n…（已截断）" : md;
            budget -= text.length();
            String title = r.appId() != null ? apps.findById(r.appId()).map(AppRow::name).orElse(r.name()) : r.name();
            out.append("\n【技能：").append(title).append("】\n").append(text).append('\n');
        }
        return out.toString();
    }

    /** 解析并返回成功加载的技能名称列表（用于实时状态反馈与测试校验） */
    public List<String> resolvedNames(String ws, List<String> skillAppIds) {
        List<Resolved> all = resolveAll(ws, skillAppIds);
        if (all.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(all.size());
        for (Resolved r : all) {
            String title = r.appId() != null ? apps.findById(r.appId()).map(AppRow::name).orElse(r.name())
                    : (r.dir() != null && r.dir().startsWith(props.rootPath().resolve("packages/builtin-skills").normalize()) ? builtinTitle(r.name()) : r.name());
            out.add(title);
        }
        return out;
    }

    /** 问答用：每个技能的文件清单（含 scripts/、references/、assets/）+ SKILL.md 与精选文本（总预算 12KB），并提示可用 read_skill 按需读取任意文件 */
    public String chatContext(String ws, List<String> skillAppIds) {
        List<Resolved> all = resolveAll(ws, skillAppIds);
        if (all.isEmpty()) return "";
        StringBuilder out = new StringBuilder();
        out.append("\n\n【用户本轮显式选用的技能（必须严格遵循其中的流程、规则、格式与输出模板，不要忽略）】\n")
                .append("【技能读取与执行说明】以下内联了每个技能的 SKILL.md、部分参考文档及完整文件清单；")
                .append("如需查看任意脚本或组件源码（如 scripts/*.mjs、assets/**、references/**），请直接调用 read_skill(name, path) 按需读取真实内容（path 传目录前缀如 assets/core 可列出该目录文件）。")
                .append("当你启动代码生成或 start_modify 编码任务时，系统会自动把技能包完整目录（全部 SKILL.md、scripts/、references/、assets/）挂载到编码智能体只读目录，编码智能体可直接读取/拷贝 assets/ 源码并执行 node scripts/*.mjs —— 切勿因为问答摘要未全量展开而误判「技能包里没有代码文件」或「脚本无法执行」。");
        int[] budget = { 16000 };
        for (Resolved r : all) {
            if (budget[0] <= 0) break;
            StringBuilder files = new StringBuilder();
            SkillMeta sm = SkillMeta.parse(r.markdown());
            if (sm.allowedTools() != null && !sm.allowedTools().isEmpty()) {
                files.append("\n--- 声明工具边界（allowed-tools）：").append(String.join(", ", sm.allowedTools())).append(" ---");
            }
            List<String> paths = listSkillPaths(r);
            if (!paths.isEmpty()) {
                files.append("\n--- 技能包文件清单（共 ").append(paths.size() + 1).append(" 个文件，均可用 read_skill 读取，编码任务自动完整挂载） ---\n")
                        .append(formatManifest(paths, null));
            }
            String md = truncate(r.markdown(), budget[0]);
            files.append("\n--- SKILL.md ---\n").append(md);
            budget[0] -= md.length();
            if (r.dir() != null) appendTree(r.dir(), files, budget);
            else if (r.appId() != null) appendGit(r.appId(), files, budget);
            out.append("\n【技能包：").append(r.name()).append("】").append(files);
        }
        return out.toString();
    }

    /** 供问答工具 read_skill 读取用户选中的技能包（或工作空间已安装/创建的技能包、或平台内置技能）里的任意文本文件或子目录清单 */
    public String readSkillFile(String ws, List<String> selectedSkillIds, String nameOrId, String relPath) {
        String key = nameOrId == null ? "" : nameOrId.trim();
        Resolved matched = findWorkspaceSkill(ws, selectedSkillIds, key);
        if (matched != null) {
            String rel = relPath == null ? "" : relPath.trim().replace('\\', '/');
            while (rel.startsWith("/")) rel = rel.substring(1);
            if (rel.isEmpty()) rel = "SKILL.md";
            if ("SKILL.md".equals(rel)) return matched.markdown();
            if (".".equals(rel) || "list".equalsIgnoreCase(rel) || "*".equals(rel)) {
                List<String> paths = listSkillPaths(matched);
                return "【技能包：" + matched.name() + " 文件清单（共 " + (paths.size() + 1) + " 个文件）】\n- SKILL.md\n" + formatManifest(paths, null);
            }
            if (!shouldCopySkillPath(rel)) return "不支持读取该路径：" + rel;
            String text = readResolvedText(matched, rel);
            if (text != null) return text;
            // 若调用方传的是目录前缀（如 assets/core 或 scripts），返回该目录下的文件列表
            String dirPrefix = rel.endsWith("/") ? rel : rel + "/";
            List<String> sub = listSkillPaths(matched).stream().filter(p -> p.startsWith(dirPrefix)).toList();
            if (!sub.isEmpty()) {
                return "【目录 " + dirPrefix + "（共 " + sub.size() + " 个文件）】\n" + formatManifest(sub, dirPrefix);
            }
            return "技能「" + matched.name() + "」中未找到文本文件：" + rel;
        }
        return readBuiltin(key, relPath);
    }

    private Resolved findWorkspaceSkill(String ws, List<String> selectedSkillIds, String key) {
        List<Resolved> selected = resolveAll(ws, selectedSkillIds);
        if (key.isEmpty() && selected.size() == 1) return selected.get(0);
        for (Resolved r : selected) {
            if (matchesSkillKey(r, key)) return r;
        }
        if (selected.size() == 1 && !key.isEmpty()) {
            // 仅选了 1 个技能且名字有中英文/别名差异时，若不是内置技能则优先匹配该选中技能
            if (readBuiltin(key, "SKILL.md") == null) return selected.get(0);
        }
        if (key.isEmpty() || ws == null || ws.isBlank()) return null;
        if (installs != null) {
            for (SkillHubInstallService.Install i : installs.list(ws)) {
                if (key.equalsIgnoreCase(i.id()) || key.equalsIgnoreCase(i.skillSlug()) || key.equalsIgnoreCase(i.name())) {
                    Resolved r = resolveHub(ws, i.id());
                    if (r != null) return r;
                }
            }
        }
        for (AppRow a : apps.listVisible(ws)) {
            if (!a.isSkill() || a.currentVersionId() == null) continue;
            if (key.equalsIgnoreCase(a.id()) || key.equalsIgnoreCase(a.name())) {
                Resolved r = resolveApp(a.id());
                if (r != null) return r;
            }
        }
        return null;
    }

    private boolean matchesSkillKey(Resolved r, String key) {
        if (key == null || key.isBlank()) return false;
        if (key.equalsIgnoreCase(r.name())) return true;
        if (r.appId() != null) {
            if (key.equalsIgnoreCase(r.appId())) return true;
            String title = apps.findById(r.appId()).map(AppRow::name).orElse("");
            if (!title.isBlank() && key.equalsIgnoreCase(title)) return true;
        }
        return false;
    }

    private List<String> listSkillPaths(Resolved r) {
        List<String> out = new ArrayList<>();
        if (r.dir() != null && Files.isDirectory(r.dir())) {
            try (var walk = Files.walk(r.dir())) {
                for (Path f : walk.sorted().toList()) {
                    if (Files.isDirectory(f)) continue;
                    String p = r.dir().relativize(f).toString().replace('\\', '/');
                    if (shouldCopySkillPath(p)) out.add(p);
                }
            } catch (Exception ignored) { }
        } else if (r.appId() != null) {
            try {
                AppRow app = apps.findById(r.appId()).orElse(null);
                VersionRow v = app == null || app.currentVersionId() == null ? null : versions.find(app.currentVersionId()).orElse(null);
                if (v != null) {
                    for (var f : git.listFiles(r.appId(), v.gitCommit())) {
                        if (shouldCopySkillPath(f.path())) out.add(f.path());
                    }
                    Collections.sort(out);
                }
            } catch (Exception ignored) { }
        }
        return out;
    }

    private String readResolvedText(Resolved r, String rel) {
        if (r.dir() != null) {
            Path root = r.dir().normalize();
            Path target = root.resolve(rel).normalize();
            if (!target.startsWith(root) || !Files.isRegularFile(target)) return null;
            return readText(target, 128 * 1024);
        }
        if (r.appId() != null) {
            try {
                AppRow app = apps.findById(r.appId()).orElse(null);
                VersionRow v = app == null || app.currentVersionId() == null ? null : versions.find(app.currentVersionId()).orElse(null);
                if (v == null) return null;
                byte[] data = git.readFile(r.appId(), v.gitCommit(), rel).orElse(null);
                if (data == null || data.length > 128 * 1024 || !isText(data)) return null;
                return new String(data, StandardCharsets.UTF_8);
            } catch (Exception ignored) { }
        }
        return null;
    }

    private static String formatManifest(List<String> paths, String stripPrefix) {
        if (paths.isEmpty()) return "";
        // 目录浏览（传入了具体前缀）时最多展示 80 条具体路径；摘要清单按二级目录分组汇总，既完整又省 token
        if (stripPrefix != null) {
            StringBuilder sb = new StringBuilder();
            int limit = Math.min(paths.size(), 80);
            for (int i = 0; i < limit; i++) sb.append("- ").append(paths.get(i)).append('\n');
            if (paths.size() > limit) sb.append("… 其余 ").append(paths.size() - limit).append(" 个文件\n");
            return sb.toString();
        }
        Map<String, List<String>> groups = new LinkedHashMap<>();
        for (String p : paths) {
            String[] segs = p.split("/");
            String grp = segs.length >= 3 ? segs[0] + "/" + segs[1] + "/" : (segs.length == 2 ? segs[0] + "/" : "");
            groups.computeIfAbsent(grp, k -> new ArrayList<>()).add(p);
        }
        StringBuilder sb = new StringBuilder();
        for (var e : groups.entrySet()) {
            List<String> list = e.getValue();
            int show = list.size() <= 12 ? list.size() : 6;
            if (!e.getKey().isEmpty()) {
                sb.append("- ").append(e.getKey()).append("（").append(list.size()).append(" 个文件）：");
                for (int i = 0; i < show; i++) {
                    if (i > 0) sb.append("、");
                    sb.append(list.get(i));
                }
                if (list.size() > show) sb.append(" 等共 ").append(list.size()).append(" 个");
                sb.append('\n');
            } else {
                for (String item : list) sb.append("- ").append(item).append('\n');
            }
        }
        return sb.toString();
    }

    private void appendTree(Path dir, StringBuilder sb, int[] budget) {
        try (var walk = Files.walk(dir)) {
            for (Path f : walk.sorted().toList()) {
                if (budget[0] <= 0 || Files.isDirectory(f)) continue;
                String p = dir.relativize(f).toString().replace('\\', '/');
                if (p.equals("SKILL.md") || !(p.startsWith("references/") || p.startsWith("scripts/") || p.endsWith(".md") || p.endsWith(".txt"))) continue;
                byte[] data = Files.readAllBytes(f);
                if (!isText(data)) continue;
                String t = truncate(new String(data, StandardCharsets.UTF_8), budget[0]);
                sb.append("\n--- ").append(p).append(" ---\n").append(t);
                budget[0] -= t.length();
            }
        } catch (Exception ignored) { }
    }

    private void appendGit(String appId, StringBuilder sb, int[] budget) {
        try {
            AppRow app = apps.findById(appId).orElse(null);
            if (app == null || app.currentVersionId() == null) return;
            VersionRow v = versions.find(app.currentVersionId()).orElse(null);
            if (v == null) return;
            for (var f : git.listFiles(appId, v.gitCommit())) {
                if (budget[0] <= 0) break;
                String p = f.path();
                if (p.equals("SKILL.md") || !(p.startsWith("references/") || p.startsWith("scripts/") || p.endsWith(".md") || p.endsWith(".txt"))) continue;
                byte[] data = git.readFile(appId, v.gitCommit(), p).orElse(null);
                if (data == null || !isText(data)) continue;
                String t = truncate(new String(data, StandardCharsets.UTF_8), budget[0]);
                sb.append("\n--- ").append(p).append(" ---\n").append(t);
                budget[0] -= t.length();
            }
        } catch (Exception ignored) { }
    }

    private static String truncate(String s, int budget) {
        if (s == null) return "";
        return s.length() > budget ? s.substring(0, budget) + "\n…（已截断）" : s;
    }

    private static String readText(Path p, int max) {
        try {
            if (!Files.isRegularFile(p) || Files.size(p) > max) return null;
            byte[] data = Files.readAllBytes(p);
            return isText(data) ? new String(data, StandardCharsets.UTF_8) : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean write(Path dir, String rel, byte[] data, int[] budget) throws Exception {
        if (data.length > budget[0]) return false;
        Path target = dir.resolve(rel).normalize();
        if (!target.startsWith(dir)) return false;
        Files.createDirectories(target.getParent());
        Files.write(target, data);
        budget[0] -= data.length;
        return true;
    }

    static boolean isText(byte[] data) {
        for (byte b : data) if (b == 0) return false;
        try {
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 指令里的技能说明 */
    public static String instruction(List<Placed> placed) {
        if (placed.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("\n\n## 参考技能\n以下用户选用的技能包已完整挂载到只读目录（包含全部 SKILL.md、scripts/、references/、assets/ 等文件），请遵循其中的规范完成任务：\n");
        for (Placed p : placed) {
            String root = p.dir().toString().replace('\\', '/');
            sb.append("- ").append(p.name()).append("（技能根目录：").append(root)
                    .append("，说明见 ").append(root).append("/SKILL.md）\n");
        }
        sb.append("先读取这些 SKILL.md；若技能指引执行脚本（如 `node <技能根目录>/scripts/...`）或复用/拷贝 `<技能根目录>/assets/` 中的组件与模板到当前项目，请直接按技能流程执行。不要原地修改只读技能目录本身。\n");
        return sb.toString();
    }
}
