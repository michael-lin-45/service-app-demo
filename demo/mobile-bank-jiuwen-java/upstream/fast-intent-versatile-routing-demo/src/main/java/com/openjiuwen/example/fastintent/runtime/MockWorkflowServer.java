/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent.runtime;

import com.openjiuwen.example.handoff.mock.MockControllerController;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Hosts the original controller implementation without copying its SSE generators.
 *
 * @since 0.1.1
 */
public final class MockWorkflowServer implements AutoCloseable {
    private final HttpServer server;
    private final ExecutorService executor = new ThreadPoolExecutor(8, 8, 0L, TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<>(64), new ThreadPoolExecutor.CallerRunsPolicy());

    public MockWorkflowServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(executor);
        MockControllerController controller = new MockControllerController();
        server.createContext("/v1/proj/agents/", exchange -> {
            try {
                String[] parts = exchange.getRequestURI().getPath().split("/");
                if (!"POST".equals(exchange.getRequestMethod()) || parts.length != 7
                        || !"conversations".equals(parts[5])) {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
                byte[] bytes = exchange.getRequestBody().readNBytes(65537);
                if (bytes.length > 65536) {
                    exchange.sendResponseHeaders(413, -1);
                    return;
                }
                var response = controller.mockVersatile(parts[4], parts[6], new String(bytes, StandardCharsets.UTF_8));
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(response.getStatusCode().value(), 0);
                try (var output = exchange.getResponseBody()) {
                    response.getBody().writeTo(output);
                }
            } finally {
                exchange.close();
            }
        });
        server.start();
    }

    /**
     * Returns the local workflow endpoint template for the supplied workflow ID.
     *
     * @param workflow workflow agent identifier
     * @return local workflow URL template containing a conversation placeholder
     */
    public String url(String workflow) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/proj/agents/" + workflow
                + "/conversations/{conversation_id}";
    }

    /**
     * Closes the resources owned by this component.
     */
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
