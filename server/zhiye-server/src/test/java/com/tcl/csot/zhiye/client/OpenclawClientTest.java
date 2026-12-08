package com.tcl.csot.zhiye.client;

import com.sun.net.httpserver.HttpServer;
import com.tcl.csot.zhiye.config.AuthProperties;
import com.tcl.csot.zhiye.config.FivestarProperties;
import com.tcl.csot.zhiye.util.ServerPort;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OpenclawClientTest {

    @Test
    void modelListAndRouteUseQuotaBillingWithoutMovingUsage() throws Exception {
        List<String> paths = new ArrayList<>();
        try (ServerFixture fixture = new ServerFixture(paths)) {
            FivestarProperties props = fixture.props();
            when(props.quotaBillingBaseUrl()).thenReturn(fixture.base() + "/quota-billing-service");
            OpenclawClient client = new OpenclawClient(props, mock(AuthProperties.class), new ServerPort());

            client.availableModels("alice");
            client.route("alice", "provider", "model", "FREE");
            client.usage("platform-token");

            assertThat(paths).containsExactly(
                    "/quota-billing-service/internal/llm/models",
                    "/quota-billing-service/internal/llm/route",
                    "/openclaw-service/31/tokenCostDetail/usage");
        }
    }

    @Test
    void modelListFallsBackToOpenclawWhenQuotaBaseIsNotConfigured() throws Exception {
        List<String> paths = new ArrayList<>();
        try (ServerFixture fixture = new ServerFixture(paths)) {
            FivestarProperties props = fixture.props();
            when(props.quotaBillingBaseUrl()).thenReturn("");
            OpenclawClient client = new OpenclawClient(props, mock(AuthProperties.class), new ServerPort());

            client.availableModels("alice");

            assertThat(paths).containsExactly("/openclaw-service/internal/llm/models");
        }
    }

    private static final class ServerFixture implements AutoCloseable {
        private final HttpServer server;
        private final List<String> paths;

        ServerFixture(List<String> paths) throws Exception {
            this.paths = paths;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                paths.add(exchange.getRequestURI().getPath());
                byte[] body = "{\"code\":\"ok\",\"data\":[]}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.start();
        }

        String base() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        FivestarProperties props() {
            FivestarProperties props = mock(FivestarProperties.class);
            when(props.openclawBaseUrl()).thenReturn(base() + "/openclaw-service");
            when(props.organizationId()).thenReturn("31");
            when(props.timeoutSeconds()).thenReturn(2);
            when(props.internalToken()).thenReturn("test-internal-token");
            when(props.publicKey()).thenReturn("test-public-key");
            return props;
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
