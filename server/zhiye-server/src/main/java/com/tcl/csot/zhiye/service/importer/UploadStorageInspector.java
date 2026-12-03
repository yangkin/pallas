package com.tcl.csot.zhiye.service.importer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

public final class UploadStorageInspector {
    private static final Set<String> TEXT_EXTENSIONS = Set.of(
            ".js", ".jsx", ".ts", ".tsx", ".vue", ".html", ".py", ".java", ".go", ".php");
    private static final Set<String> SKIPPED_DIRS = Set.of(
            ".git", "node_modules", "dist", "build", "target", ".venv", "venv", "__pycache__");
    private static final List<Pattern> BACKEND_PATTERNS = List.of(
            Pattern.compile("\\bmulter\\b|\\bformidable\\b|\\bbusboy\\b|\\bMultipartFile\\b|\\bUploadFile\\b|\\.FormFile\\s*\\(", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\breq\\.(file|files)\\b|\\brequest\\.(file|files)\\b", Pattern.CASE_INSENSITIVE));
    private static final Pattern UPLOAD_URL = Pattern.compile("(?:fetch|axios\\.(?:post|put)|\\$\\.(?:post|ajax))[\\s\\S]{0,500}['\"][^'\"]*(?:upload|attachment)[^'\"]*['\"]", Pattern.CASE_INSENSITIVE);

    private UploadStorageInspector() {}

    public static boolean matches(String path, String source) {
        if (source == null || source.isBlank() || !isTextFile(path)) return false;
        for (Pattern pattern : BACKEND_PATTERNS) {
            if (pattern.matcher(source).find()) return true;
        }
        return source.contains("FormData") && UPLOAD_URL.matcher(source).find();
    }

    public static List<String> inspect(Path workspace) throws IOException {
        if (workspace == null || !Files.isDirectory(workspace)) return List.of();
        Set<String> matches = new LinkedHashSet<>();
        try (var paths = Files.walk(workspace)) {
            for (Path path : paths.filter(Files::isRegularFile).toList()) {
                Path relative = workspace.relativize(path);
                boolean skipped = false;
                for (Path part : relative) {
                    if (SKIPPED_DIRS.contains(part.toString().toLowerCase(Locale.ROOT))) {
                        skipped = true;
                        break;
                    }
                }
                String name = relative.toString().replace('\\', '/');
                if (skipped || !isTextFile(name) || Files.size(path) > 1024 * 1024) continue;
                if (matches(name, Files.readString(path, StandardCharsets.UTF_8))) matches.add(name);
            }
        }
        return new ArrayList<>(matches);
    }

    public static boolean hasPlatformStorageIntegration(Path workspace, boolean service) throws IOException {
        if (workspace == null || !Files.isDirectory(workspace)) return false;
        try (var paths = Files.walk(workspace)) {
            for (Path path : paths.filter(Files::isRegularFile).toList()) {
                Path relative = workspace.relativize(path);
                boolean skipped = false;
                for (Path part : relative) {
                    if (SKIPPED_DIRS.contains(part.toString().toLowerCase(Locale.ROOT))) {
                        skipped = true;
                        break;
                    }
                }
                String name = relative.toString().replace('\\', '/');
                if (skipped || !isTextFile(name) || Files.size(path) > 1024 * 1024) continue;
                String source = Files.readString(path, StandardCharsets.UTF_8);
                if (service ? source.contains("ZHIYE_STORAGE_API")
                        : source.contains("zhiye.storage") || source.contains("zhiye.cloud.storage")) return true;
            }
        }
        return false;
    }

    private static boolean isTextFile(String path) {
        String name = path.toLowerCase(Locale.ROOT);
        return TEXT_EXTENSIONS.stream().anyMatch(name::endsWith);
    }
}
