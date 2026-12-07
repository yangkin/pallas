package com.tcl.csot.zhiye.service.task;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 为 modify 任务生成紧凑的仓库结构索引（Repo Map）与最近版本变更摘要，
 * 避免每个新修改任务从零探索目录、重复读取无关文件。
 */
public final class RepoMap {
    private static final int MAX_FILES = 60;
    private static final int MAX_SYMBOLS_PER_FILE = 5;
    private static final int MAX_MAP_CHARS = 2800;
    private static final int MAX_NOTES_CHARS = 1800;
    public static final String PROJECT_NOTES_PATH = "docs/PROJECT_NOTES.md";
    private static final Set<String> IGNORED_DIRS = Set.of(
            ".git", "node_modules", ".zhiye", "dist", "build", "target", "__pycache__", ".venv", ".data", "assets"
    );
    private static final Set<String> TEXT_EXT = Set.of(
            "ts", "tsx", "js", "jsx", "mjs", "cjs", "vue", "html", "css", "scss", "sql", "json",
            "py", "sh", "md", "java", "go", "xml", "yml", "yaml", "properties", "gradle", "kts"
    );
    private static final Pattern TS_SYMBOL = Pattern.compile(
            "(?m)^\\s*(?:export\\s+(?:default\\s+)?)?(?:async\\s+)?(?:function|const|class|interface|type|enum)\\s+([A-Za-z_$][A-Za-z0-9_$]*)"
    );
    private static final Pattern SQL_TABLE = Pattern.compile(
            "(?im)^\\s*create\\s+table\\s+(?:if\\s+not\\s+exists\\s+)?(?:\"([^\"]+)\"|([a-zA-Z0-9_]+))"
    );
    private static final Pattern PY_SYMBOL = Pattern.compile(
            "(?m)^(?:def|class)\\s+([A-Za-z_][A-Za-z0-9_]*)"
    );
    private static final Pattern JAVA_SYMBOL = Pattern.compile(
            "(?m)^\\s*(?:public|protected)?\\s*(?:static\\s+)?(?:final\\s+)?(?:class|interface|record|enum)\\s+([A-Za-z_][A-Za-z0-9_]*)"
    );
    private static final Pattern GO_SYMBOL = Pattern.compile(
            "(?m)^(?:func\\s+(?:\\([^)]*\\)\\s+)?|type\\s+)([A-Za-z_][A-Za-z0-9_]*)"
    );

    public record VersionNote(int number, String kind, String title) {}

    private RepoMap() {}

    public static String build(Path workspace, String projectKind, List<VersionNote> recentVersions) {
        if (workspace == null || !Files.isDirectory(workspace)) return "";
        StringBuilder out = new StringBuilder();
        Path notesPath = workspace.resolve(PROJECT_NOTES_PATH);
        if (Files.isRegularFile(notesPath)) {
            try {
                String notes = Files.readString(notesPath, StandardCharsets.UTF_8).trim();
                if (!notes.isEmpty()) {
                    // 优先保留最新章节（尾部），避免迭代到 V20+ 时只能看到过时的 V1 开头
                    if (notes.length() > MAX_NOTES_CHARS) {
                        int headLen = Math.min(350, MAX_NOTES_CHARS / 4);
                        int tailLen = MAX_NOTES_CHARS - headLen - 40;
                        notes = notes.substring(0, headLen).trim()
                                + "\n…（中间章节已省略，可用 read 查看全文）…\n"
                                + notes.substring(notes.length() - tailLen).trim();
                    }
                    out.append("\n\n## 项目工程笔记（").append(PROJECT_NOTES_PATH).append("，优先展示最新记录）\n").append(notes).append('\n');
                }
            } catch (IOException ignored) { }
        }
        if (recentVersions != null && !recentVersions.isEmpty()) {
            out.append("\n\n## 最近版本演进\n");
            for (VersionNote v : recentVersions) {
                String t = v.title() == null ? "" : v.title().replaceAll("\\s+", " ").trim();
                out.append("- V").append(v.number());
                if (v.kind() != null && !v.kind().isBlank()) out.append(" [").append(v.kind()).append(']');
                if (!t.isEmpty()) out.append("：").append(t.length() > 80 ? t.substring(0, 80) + "…" : t);
                out.append('\n');
            }
        }

        List<Path> files = collectFiles(workspace);
        if (files.isEmpty()) return out.toString();

        // 文件地图独立计算字符预算，绝不被前面的笔记/版本史挤占成 0 个文件
        StringBuilder mapBuf = new StringBuilder("\n## 当前项目地图（").append(projectKind == null ? "template" : projectKind).append("）\n");
        int count = 0;
        for (Path abs : files) {
            if (count >= MAX_FILES || mapBuf.length() >= MAX_MAP_CHARS) {
                if (count < files.size()) mapBuf.append("- … 其余 ").append(files.size() - count).append(" 个文件可用文件工具查看\n");
                break;
            }
            String rel = workspace.relativize(abs).toString().replace('\\', '/');
            String line = summarizeFile(abs, rel);
            if (count > 0 && mapBuf.length() + line.length() > MAX_MAP_CHARS) {
                mapBuf.append("- … 其余 ").append(files.size() - count).append(" 个文件可用文件工具查看\n");
                break;
            }
            mapBuf.append(line);
            count++;
        }
        out.append(mapBuf);
        return out.toString();
    }

    private static List<Path> collectFiles(Path root) {
        List<Path> files = new ArrayList<>();
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(root)) {
                        String name = dir.getFileName().toString();
                        String rel = root.relativize(dir).toString().replace('\\', '/');
                        if (IGNORED_DIRS.contains(name) || name.startsWith(".")
                                || rel.startsWith("public/assets") || rel.startsWith("references/assets")) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (!attrs.isRegularFile() || attrs.size() > 512_000) return FileVisitResult.CONTINUE;
                    String rel = root.relativize(file).toString().replace('\\', '/');
                    if (rel.equals("package-lock.json") || rel.endsWith(".lock")) return FileVisitResult.CONTINUE;
                    String base = file.getFileName().toString();
                    String ext = extOf(rel);
                    if (TEXT_EXT.contains(ext) || "Dockerfile".equals(base) || "Makefile".equals(base)) files.add(file);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) { }

        files.sort(Comparator.comparingInt((Path p) -> priority(root.relativize(p).toString().replace('\\', '/')))
                .thenComparing(p -> root.relativize(p).toString()));
        return files;
    }

    private static int priority(String rel) {
        if (rel.equals("server/index.mjs") || rel.equals("server/index.js") || rel.equals("zhiye.yaml") || rel.equals("zhiye.yml")) return 0;
        if (rel.equals("src/App.tsx") || rel.equals("src/App.vue") || rel.equals("frontend/src/App.vue") || rel.equals("index.html")) return 0;
        if (rel.equals("cloud/schema.sql") || rel.equals("cloud/policies.json") || rel.endsWith("pom.xml")) return 1;
        if (rel.startsWith("server/") || rel.startsWith("backend/src/")) return 1;
        if (rel.startsWith("functions/")) return 2;
        if (rel.startsWith("src/pages/") || rel.startsWith("src/views/") || rel.startsWith("src/components/")
                || rel.startsWith("frontend/src/")) return 3;
        if (rel.startsWith("src/") || (!rel.contains("/") && (rel.endsWith(".js") || rel.endsWith(".css")))) return 4;
        return 5;
    }

    private static String summarizeFile(Path file, String rel) {
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            int lines = text.isEmpty() ? 0 : text.split("\n", -1).length;
            List<String> symbols = extractSymbols(rel, text);
            StringBuilder sb = new StringBuilder("- ").append(rel).append("（").append(lines).append(" 行）");
            if (!symbols.isEmpty()) sb.append("：").append(String.join(", ", symbols));
            sb.append('\n');
            return sb.toString();
        } catch (Exception e) {
            return "- " + rel + "\n";
        }
    }

    private static List<String> extractSymbols(String rel, String text) {
        LinkedHashSet<String> syms = new LinkedHashSet<>();
        String ext = extOf(rel);
        Matcher m;
        if ("sql".equals(ext)) {
            m = SQL_TABLE.matcher(text);
            while (m.find() && syms.size() < MAX_SYMBOLS_PER_FILE) {
                String tbl = m.group(1) != null ? m.group(1) : m.group(2);
                if (tbl != null) syms.add("table " + tbl);
            }
        } else if ("py".equals(ext)) {
            m = PY_SYMBOL.matcher(text);
            while (m.find() && syms.size() < MAX_SYMBOLS_PER_FILE) syms.add(m.group(1));
        } else if ("java".equals(ext)) {
            m = JAVA_SYMBOL.matcher(text);
            while (m.find() && syms.size() < MAX_SYMBOLS_PER_FILE) syms.add(m.group(1));
        } else if ("go".equals(ext)) {
            m = GO_SYMBOL.matcher(text);
            while (m.find() && syms.size() < MAX_SYMBOLS_PER_FILE) syms.add(m.group(1));
        } else if (Set.of("ts", "tsx", "js", "jsx", "mjs", "cjs", "vue").contains(ext)) {
            m = TS_SYMBOL.matcher(text);
            while (m.find() && syms.size() < MAX_SYMBOLS_PER_FILE) syms.add(m.group(1));
        }
        return new ArrayList<>(syms);
    }

    private static String extOf(String rel) {
        int i = rel.lastIndexOf('.');
        return i < 0 ? "" : rel.substring(i + 1).toLowerCase(Locale.ROOT);
    }
}
