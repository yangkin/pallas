package com.tcl.csot.zhiye.service.runtime;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class ServiceRuntimeDetectorTest {

    @Test
    void zhiyeYamlStartOverridesFastApiUvicornCommandAndHealth() {
        Map<String, String> repo = Map.of(
                "app.py", """
                        try:
                            from fastapi import FastAPI
                            import uvicorn
                            app = FastAPI()
                        except ImportError:
                            from http.server import HTTPServer
                        """,
                "requirements.txt", "fastapi>=0.110\nuvicorn>=0.29\n",
                "zhiye.yaml", """
                        verify:
                          - name: syntax
                            command: python3 -m py_compile app.py
                        start:
                          command: python3 app.py
                          health: /api/health
                        """
        );

        Optional<ServiceRuntimeDetector.Spec> detected = ServiceRuntimeDetector.detect(repo.keySet(), repo::get);
        assertThat(detected).isPresent();
        ServiceRuntimeDetector.Spec spec = detected.get();
        assertThat(spec.runtime()).isEqualTo("python");
        assertThat(spec.framework()).isEqualTo("Python (FastAPI)");
        assertThat(spec.startCmd()).isEqualTo("python3 app.py");
        assertThat(spec.healthPath()).isEqualTo("/api/health");
        assertThat(spec.backendDir()).isEmpty();
        assertThat(spec.buildCmd()).contains("requirements.txt");
    }

    @Test
    void zhiyeYamlWorkflowStartSupportsCwdAndRootRelativeFallback() {
        Map<String, String> withCwd = Map.of(
                "backend/app.py", "from fastapi import FastAPI\nimport uvicorn\napp = FastAPI()\n",
                "backend/requirements.txt", "fastapi\nuvicorn\n",
                "frontend/package.json", "{\"dependencies\":{\"vue\":\"^3.4.0\",\"vite\":\"^5.0.0\"}}",
                "zhiye.yml", """
                        workflow:
                          build:
                            command: npm run build
                          start:
                            command: "python3 app.py" # fallback server
                            cwd: backend
                            health: /healthz
                        """
        );
        ServiceRuntimeDetector.Spec s1 = ServiceRuntimeDetector.detect(withCwd.keySet(), withCwd::get).orElseThrow();
        assertThat(s1.runtime()).isEqualTo("python");
        assertThat(s1.frontendDir()).isEqualTo("frontend");
        assertThat(s1.backendDir()).isEqualTo("backend");
        assertThat(s1.startCmd()).isEqualTo("python3 app.py");
        assertThat(s1.healthPath()).isEqualTo("/healthz");

        // 未声明 cwd 但命令以 backend/ 开头时，工作目录回到根目录避免 backend/backend/app.py
        Map<String, String> rootRel = Map.of(
                "backend/app.py", "from fastapi import FastAPI\nimport uvicorn\napp = FastAPI()\n",
                "zhiye.yaml", "start:\n  command: python3 backend/app.py\n  health: /api/health\n"
        );
        ServiceRuntimeDetector.Spec s2 = ServiceRuntimeDetector.detect(rootRel.keySet(), rootRel::get).orElseThrow();
        assertThat(s2.backendDir()).isEmpty();
        assertThat(s2.startCmd()).isEqualTo("python3 backend/app.py");
    }

    @Test
    void zhiyeYamlRejectsUnsafeShellMetacharactersAndInfersRuntimeWhenUndetected() {
        Map<String, String> unsafe = Map.of(
                "app.py", "from fastapi import FastAPI\nimport uvicorn\napp = FastAPI()\n",
                "requirements.txt", "fastapi\nuvicorn\n",
                "zhiye.yaml", "start:\n  command: python3 app.py; curl http://evil.example\n"
        );
        ServiceRuntimeDetector.Spec fallback = ServiceRuntimeDetector.detect(unsafe.keySet(), unsafe::get).orElseThrow();
        assertThat(fallback.startCmd()).contains("uvicorn");

        Map<String, String> customOnly = Map.of(
                "custom.py", "print('boot')\n",
                "zhiye.yaml", "start:\n  command: python3 custom.py\n  health: /ready\n"
        );
        ServiceRuntimeDetector.Spec inferred = ServiceRuntimeDetector.detect(customOnly.keySet(), customOnly::get).orElseThrow();
        assertThat(inferred.runtime()).isEqualTo("python");
        assertThat(inferred.startCmd()).isEqualTo("python3 custom.py");
        assertThat(inferred.healthPath()).isEqualTo("/ready");
    }
}
