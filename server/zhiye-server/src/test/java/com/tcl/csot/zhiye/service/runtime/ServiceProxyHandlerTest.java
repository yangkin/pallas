package com.tcl.csot.zhiye.service.runtime;

import com.sun.net.httpserver.HttpServer;
import com.tcl.csot.zhiye.entity.AppRow;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ServiceProxyHandlerTest {

    @Test
    void idempotentGetRetriesBriefConnectivityGapAfterWake() throws Exception {
        int port;
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        AtomicReference<HttpServer> serverRef = new AtomicReference<>();
        CompletableFuture<Void> start = CompletableFuture.runAsync(() -> {
            try {
                Thread.sleep(300);
                HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
                server.createContext("/", exchange -> {
                    byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "text/plain");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
                serverRef.set(server);
                server.start();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });

        try {
            MonolithServiceManager manager = mock(MonolithServiceManager.class);
            ServiceRuntimeProvider provider = mock(ServiceRuntimeProvider.class);
            AppRow app = mock(AppRow.class);
            when(app.id()).thenReturn("app_test");
            when(app.slug()).thenReturn("slug_test");
            when(manager.ensurePreviewAwake("app_test")).thenReturn("http://127.0.0.1:" + port);

            ServiceProxyHandler handler = new ServiceProxyHandler(manager, provider);
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/");
            MockHttpServletResponse res = new MockHttpServletResponse();

            String contentType = handler.proxy(app, "/", req, res, null, false, true);

            assertThat(res.getStatus()).isEqualTo(200);
            assertThat(res.getContentAsString()).isEqualTo("ok");
            assertThat(contentType).isEqualTo("text/plain");
            verify(manager).ensurePreviewAwake("app_test");
        } finally {
            start.join();
            HttpServer server = serverRef.get();
            if (server != null) server.stop(0);
        }
    }
}
