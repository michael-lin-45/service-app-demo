/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent.acceptance.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 验收驱动器：向被测 runtime 的 {@code /a2a/} 入口发 {@code SendStreamingMessage}，收集 SSE
 * {@code data:} 事件，解析 Task 终态与 taskId。
 *
 * <p>与示例自带 {@code smoke-bank-intent.sh} 的口径一致：续接轮仍发
 * {@code SendStreamingMessage}，只是把首轮返回的 {@code taskId} 放进 {@code message.taskId}；
 * 首轮 {@code taskId} 传 {@code null}。新 {@code contextId} 表示新会话（F 组用同一
 * {@code contextId} + 不带 taskId 发起新任务）。
 *
 * @since 0.1.0
 */
public final class A2aServiceClient {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_EVENTS = 5000;

    /** 真实 LLM + Reranker 场景单轮可能超过 1 分钟，超时放宽到 10 分钟。 */
    private static final Duration TIMEOUT = Duration.ofMinutes(10);

    private final String a2aEndpoint;

    public A2aServiceClient(String baseUrl) {
        this.a2aEndpoint = baseUrl.replaceAll("/+$", "") + "/a2a/";
    }

    /**
     * 驱动一轮。
     *
     * @param contextId
     *            会话 id（多轮贯穿）
     * @param taskId
     *            续接时复用的 taskId；新任务传 {@code null}
     * @param userText
     *            用户本轮输入
     * @return 归一后的 Task 终态 + 原始事件 + taskId
     */
    public DriveResult send(String contextId, String taskId, String userText) {
        return sendInternal(contextId, taskId, userText, null);
    }

    /**
     * 携带 {@code params.tenant} 发起一轮（G2 tenant 负向断言：tenant 为 OUT 不实现项，带与不带
     * 应返回同结构 Task，不因 tenant 改变结果或报错）。
     *
     * @param contextId 会话 id
     * @param userText 用户本轮输入
     * @param tenant 注入到 {@code params.tenant} 的值
     * @return 归一后的 Task 终态 + 原始事件 + taskId
     */
    public DriveResult sendWithTenant(String contextId, String userText, String tenant) {
        return sendInternal(contextId, null, userText, tenant);
    }

    /**
     * 携带顶层 {@code pushNotificationConfig} 发起一轮（F1 callback 出站安全：callbackUrl 指向
     * 测试驱动的 HTTPS mock receiver，token 为 A2A 标准认证材料）。
     *
     * @param contextId 会话 id
     * @param userText 用户本轮输入
     * @param callbackUrl runtime 任务完成后回投的 callback URL（HTTPS）
     * @param token A2A 标准认证 token
     * @return 归一后的 Task 终态 + 原始事件 + taskId
     */
    public DriveResult sendWithPushNotification(String contextId, String userText, String callbackUrl, String token) {
        String body = buildPushRequest(contextId, userText, callbackUrl, token);
        try {
            HttpResponse<InputStream> response = sendRequest(body);
            StreamResult streamed = readStream(response.body());
            return new DriveResult(classify(streamed.terminalState()), response.statusCode(), streamed.events(),
                    streamed.taskId());
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException("A2A drive failed for contextId=" + contextId, e);
        }
    }

    private DriveResult sendInternal(String contextId, String taskId, String userText, String tenant) {
        String body = buildRequest(contextId, taskId, userText, tenant);
        try {
            HttpResponse<InputStream> response = sendRequest(body);
            StreamResult streamed = readStream(response.body());
            return new DriveResult(classify(streamed.terminalState()), response.statusCode(), streamed.events(),
                    streamed.taskId());
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException("A2A drive failed for contextId=" + contextId, e);
        }
    }

    private HttpResponse<InputStream> sendRequest(String body) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(a2aEndpoint))
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofInputStream());
    }

    private static StreamResult readStream(InputStream body) throws IOException {
        List<String> events = new ArrayList<>();
        String terminalState = null;
        String resolvedTaskId = null;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null && events.size() < MAX_EVENTS) {
                if (!line.startsWith("data:")) {
                    continue;
                }
                String payload = line.substring(5).trim();
                if (payload.isBlank()) {
                    continue;
                }
                events.add(payload);
                JsonNode event = MAPPER.readTree(payload);
                JsonNode result = event.path("result");
                JsonNode statusUpdate = result.path("statusUpdate");
                JsonNode artifactUpdate = result.path("artifactUpdate");
                if (!statusUpdate.isMissingNode()) {
                    JsonNode state = statusUpdate.path("status").path("state");
                    if (state.isTextual() && !state.asText().isBlank()) {
                        terminalState = state.asText();
                    }
                    JsonNode tid = statusUpdate.path("taskId");
                    if (tid.isTextual() && !tid.asText().isBlank()) {
                        resolvedTaskId = tid.asText();
                    }
                }
                if (!artifactUpdate.isMissingNode()) {
                    JsonNode tid = artifactUpdate.path("taskId");
                    if (tid.isTextual() && !tid.asText().isBlank()) {
                        resolvedTaskId = tid.asText();
                    }
                }
            }
        }
        return new StreamResult(events, terminalState, resolvedTaskId);
    }

    private static DriveResult.TaskState classify(String stateToken) {
        if (stateToken == null) {
            return DriveResult.TaskState.UNKNOWN;
        }
        return switch (stateToken) {
        case "TASK_STATE_COMPLETED" -> DriveResult.TaskState.COMPLETED;
        case "TASK_STATE_INPUT_REQUIRED" -> DriveResult.TaskState.INPUT_REQUIRED;
        case "TASK_STATE_FAILED" -> DriveResult.TaskState.FAILED;
        case "TASK_STATE_CANCELED" -> DriveResult.TaskState.CANCELED;
        case "TASK_STATE_REJECTED" -> DriveResult.TaskState.REJECTED;
        default -> DriveResult.TaskState.UNKNOWN;
        };
    }

    private static String buildRequest(String contextId, String taskId, String userText, String tenant) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("jsonrpc", "2.0");
        root.put("id", UUID.randomUUID().toString());
        root.put("method", "SendStreamingMessage");

        ObjectNode params = root.putObject("params");
        if (tenant != null) {
            params.put("tenant", tenant);
        }
        ObjectNode message = params.putObject("message");
        message.put("role", "ROLE_USER");
        message.put("messageId", "m-" + UUID.randomUUID());
        message.put("contextId", contextId);
        if (taskId != null && !taskId.isBlank()) {
            message.put("taskId", taskId);
        }
        ArrayNode parts = message.putArray("parts");
        parts.addObject().put("text", userText);

        return root.toString();
    }

    private static String buildPushRequest(String contextId, String userText, String callbackUrl, String token) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("jsonrpc", "2.0");
        root.put("id", UUID.randomUUID().toString());
        root.put("method", "SendStreamingMessage");

        ObjectNode params = root.putObject("params");
        ObjectNode message = params.putObject("message");
        message.put("role", "ROLE_USER");
        message.put("messageId", "m-" + UUID.randomUUID());
        message.put("contextId", contextId);
        ArrayNode parts = message.putArray("parts");
        parts.addObject().put("text", userText);

        ObjectNode pushConfig = params.putObject("pushNotificationConfig");
        pushConfig.put("id", "push-" + UUID.randomUUID());
        pushConfig.put("callbackUrl", callbackUrl);
        pushConfig.put("token", token);

        return root.toString();
    }

    /**
     * 一轮 SSE 流的中间解析结果。
     */
    private record StreamResult(List<String> events, String terminalState, String taskId) {
    }
}