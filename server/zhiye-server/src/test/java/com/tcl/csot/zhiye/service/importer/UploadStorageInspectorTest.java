package com.tcl.csot.zhiye.service.importer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class UploadStorageInspectorTest {
    @TempDir Path workspace;

    @Test
    void detectsPersistentUploadsWithoutFlaggingBrowserOnlyFileReads() throws Exception {
        Files.writeString(workspace.resolve("local.ts"), "const input = document.createElement('input'); input.type='file'; new FileReader().readAsArrayBuffer(file)");
        Files.writeString(workspace.resolve("server.ts"), "import multer from 'multer'; const upload = multer({ dest: 'uploads/' })");
        Files.writeString(workspace.resolve("api.py"), "from fastapi import UploadFile\nasync def upload(file: UploadFile): pass");
        Files.writeString(workspace.resolve("page.tsx"), "const form = new FormData(); form.append('file', file); fetch('/api/upload', { method: 'POST', body: form })");
        Files.writeString(workspace.resolve("Application.java"), "void upload(@RequestParam MultipartFile file) {}");

        List<String> paths = UploadStorageInspector.inspect(workspace);
        assertFalse(paths.contains("local.ts"));
        assertTrue(paths.containsAll(List.of("server.ts", "api.py", "page.tsx", "Application.java")));
    }

    @Test
    void ignoresDependenciesAndBuildOutputs() throws Exception {
        Files.createDirectories(workspace.resolve("node_modules/pkg"));
        Files.writeString(workspace.resolve("node_modules/pkg/index.js"), "import multer from 'multer'");
        assertTrue(UploadStorageInspector.inspect(workspace).isEmpty());
    }
}
