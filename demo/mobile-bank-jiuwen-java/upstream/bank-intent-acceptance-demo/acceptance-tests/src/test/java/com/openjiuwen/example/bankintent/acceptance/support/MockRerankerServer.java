/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent.acceptance.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * 本地 mock Reranker（OpenAI-compatible {@code /rerank}）进程管家：拉起 {@code mock_reranker.py}，
 * 通过 {@code POST /set_scores} 钉死「近分/远分/同分/阈值边界」的精确分数序列，替代真实 Reranker 服务。
 *
 * <p>多候选边界断言依赖分数确定性；本例 mock 用「意图描述子串 → 分数」映射打分（未命中的描述一律
 * 0.01，低于 matchThreshold 0.45 → fallback），测试按场景通过 {@link #setScores(Map)} 切换分数。</p>
 *
 * @since 0.1.0
 */
public final class MockRerankerServer implements AutoCloseable {
    private static final int PORT = 18099;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final Logger LOG = Logger.getLogger(MockRerankerServer.class.getName());

    private final String baseUrl;
    private final Process process;
    private final HttpClient http = HttpClient.newHttpClient();

    /**
     * 拉起 mock reranker 进程并等其 {@code /health} 就绪。
     *
     * @param scriptDir 包含 {@code mock_reranker.py} 的目录（demo 根目录）
     */
    public MockRerankerServer(Path scriptDir) {
        this.baseUrl = "http://127.0.0.1:" + PORT;
        Path script = scriptDir.resolve("mock_reranker.py").toAbsolutePath().normalize();
        if (!Files.exists(script)) {
            throw new IllegalStateException("missing mock_reranker.py: " + script);
        }
        if (portInUse(PORT)) {
            throw new IllegalStateException("port " + PORT
                    + " already in use — a previous mock reranker may still be running; "
                    + "kill it first (netstat -ano | findstr " + PORT + ")");
        }
        Path logFile = scriptDir.resolve("target").resolve("mock-reranker.log").toAbsolutePath().normalize();
        try {
            Files.createDirectories(logFile.getParent());
        } catch (IOException e) {
            throw new IllegalStateException("cannot create mock reranker log dir", e);
        }
        ProcessBuilder pb = new ProcessBuilder("python", script.toString(), String.valueOf(PORT));
        pb.directory(scriptDir.toFile());
        pb.redirectOutput(logFile.toFile());
        pb.redirectErrorStream(true);
        try {
            this.process = pb.start();
        } catch (IOException e) {
            throw new IllegalStateException("cannot start mock_reranker.py (python must be on PATH)", e);
        }
        try {
            awaitHealthy();
        } catch (IllegalStateException startupFailure) {
            process.destroyForcibly();
            throw startupFailure;
        }
    }

    private static boolean portInUse(int port) {
        try (ServerSocket socket = new ServerSocket()) {
            socket.setReuseAddress(false);
            socket.bind(new InetSocketAddress("127.0.0.1", port));
            return false;
        } catch (IOException e) {
            return true;
        }
    }

    private void awaitHealthy() {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            if (!process.isAlive()) {
                throw new IllegalStateException("mock reranker exited early with code " + process.exitValue());
            }
            try {
                HttpResponse<String> resp = http.send(HttpRequest.newBuilder(URI.create(baseUrl + "/health"))
                        .timeout(Duration.ofSeconds(2)).GET().build(), HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() == 200 && resp.body().contains("\"healthy\"")) {
                    return;
                }
            } catch (IOException | InterruptedException ignored) {
                // retry
            }
            try {
                TimeUnit.MILLISECONDS.sleep(200);
            } catch (InterruptedException ignored) {
                break;
            }
        }
        throw new IllegalStateException("mock reranker did not become healthy at " + baseUrl + "/health");
    }

    /**
     * 钉死后续 {@code /rerank} 打分：{意图描述子串, 分数}。清空后回退关键词模式。
     *
     * @param scores 分数映射（子串按 Set_scores 请求体里的顺序匹配首个命中）
     */
    public void setScores(Map<String, Double> scores) {
        ObjectNode root = MAPPER.createObjectNode();
        ObjectNode scoreNode = root.putObject("scores");
        scores.forEach(scoreNode::put);
        post("/set_scores", root.toString());
    }

    /**
     * 清空分数映射，回退 mock 的关键词粗粒度打分。
     */
    public void clearScores() {
        post("/clear_scores", "{}");
    }

    private void post(String path, String body) {
        try {
            HttpResponse<String> resp = http.send(
                    HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(TIMEOUT)
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build(),
                    HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                throw new IllegalStateException("mock reranker " + path + " returned " + resp.statusCode() + ": "
                        + resp.body());
            }
            JsonNode parsed = MAPPER.readTree(resp.body());
            if (!"ok".equals(parsed.path("status").asText())) {
                throw new IllegalStateException("mock reranker " + path + " failed: " + resp.body());
            }
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException("mock reranker " + path + " request failed", e);
        }
    }

    @Override
    public void close() {
        if (process.isAlive()) {
            process.destroy();
            try {
                if (!process.waitFor(5, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                }
                if (process.isAlive() && !process.waitFor(2, TimeUnit.SECONDS)) {
                    LOG.warning("[mock-reranker] WARN: process " + process.pid()
                            + " still alive after destroy+destroyForcibly; port " + PORT + " may remain occupied");
                }
            } catch (InterruptedException ignored) {
                process.destroyForcibly();
            }
        }
    }

    /**
     * mock reranker 进程是否仍在运行，供 @AfterAll 校验 close() 是否真正释放了端口。
     *
     * @return 进程仍在运行返回 true
     */
    public boolean isAlive() {
        return process.isAlive();
    }

    /**
     * 便捷：构造分数映射（保持插入顺序，匹配顺序即候选顺序）。
     *
     * @param key1 第一个候选描述子串
     * @param value1 第一个候选分数
     * @param key2 第二个候选描述子串
     * @param value2 第二个候选分数
     * @return 按插入顺序排列的分数映射
     */
    public static Map<String, Double> scores(String key1, double value1, String key2, double value2) {
        Map<String, Double> map = new LinkedHashMap<>();
        map.put(key1, value1);
        map.put(key2, value2);
        return map;
    }
}