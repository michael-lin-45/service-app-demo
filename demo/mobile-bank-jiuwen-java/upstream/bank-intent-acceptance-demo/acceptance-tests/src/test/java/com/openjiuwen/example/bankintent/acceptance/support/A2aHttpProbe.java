/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent.acceptance.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * 直发 HTTP 探测 Agent Card（{@code /.well-known/agent-card.json}），供 A1/A2 组断言
 * Skill 声明。不经过 A2A 会话，只做协议契约探测。
 *
 * @since 0.1.0
 */
public final class A2aHttpProbe {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private A2aHttpProbe() {
    }

    /**
     * 拉取某个 Agent 的 Agent Card。
     *
     * @param baseUrl
     *            Agent 根地址（如 {@code http://127.0.0.1:18200}）
     * @return 解析后的 Card JSON
     */
    public static JsonNode agentCard(String baseUrl) {
        String url = baseUrl.replaceAll("/+$", "") + "/.well-known/agent-card.json";
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(TIMEOUT).GET().build();
            HttpResponse<String> response = HttpClient.newHttpClient()
                    .send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IllegalStateException("agent card HTTP " + response.statusCode() + " for " + url);
            }
            return MAPPER.readTree(response.body());
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException("agent card probe failed for " + url, e);
        }
    }

    /**
     * 提取 Card 的 skill id 列表（按声明顺序）。
     *
     * @param card
     *            Agent Card JSON
     * @return skill id 列表
     */
    public static List<String> skillIds(JsonNode card) {
        List<String> ids = new ArrayList<>();
        JsonNode skills = card.path("skills");
        if (skills.isArray()) {
            for (JsonNode skill : skills) {
                JsonNode id = skill.path("id");
                if (id.isTextual()) {
                    ids.add(id.asText());
                }
            }
        }
        return ids;
    }

    /**
     * 以 trust-all HTTPS 拉取 Agent Card（A1/A2：下游 feat043 入站自签证书，测试侧信任全部）。
     *
     * @param baseUrl Agent 根地址（如 {@code https://127.0.0.1:18201}）
     * @return 解析后的 Card JSON
     */
    public static JsonNode httpsAgentCard(String baseUrl) {
        String url = baseUrl.replaceAll("/+$", "") + "/.well-known/agent-card.json";
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(TIMEOUT).GET().build();
            HttpResponse<String> response = trustAllHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IllegalStateException("https agent card HTTP " + response.statusCode() + " for " + url);
            }
            return MAPPER.readTree(response.body());
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException("https agent card probe failed for " + url, e);
        }
    }

    /**
     * 探测目标 URL 的 HTTP 状态码（A1 入站 TLS：明文访问应被拒、HTTPS 应可达）。
     *
     * @param url 完整 URL（含 scheme）
     * @param https true 走 HTTPS（trust-all），false 走明文 HTTP
     * @return HTTP 状态码；连接失败（如明文访问 HTTPS 端口被拒）返回 -1
     */
    public static int status(String url, boolean https) {
        try {
            HttpClient client = https ? trustAllHttpClient() : HttpClient.newHttpClient();
            HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5)).GET().build();
            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
            return response.statusCode();
        } catch (IOException | InterruptedException e) {
            return -1;
        }
    }

    /**
     * POST 探测目标 URL 的状态码（B1：入站授权拒绝 SendMessage 应 403）。
     *
     * @param url 完整 URL（含 scheme）
     * @param https true 走 HTTPS（trust-all），false 走明文 HTTP
     * @param body 请求体（JSON）
     * @return HTTP 状态码；连接失败返回 -1
     */
    public static int postStatus(String url, boolean https, String body) {
        try {
            HttpClient client = https ? trustAllHttpClient() : HttpClient.newHttpClient();
            HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body == null ? "{}" : body)).build();
            HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());
            return response.statusCode();
        } catch (IOException | InterruptedException e) {
            return -1;
        }
    }

    private static HttpClient trustAllHttpClient() {
        try {
            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, new TrustManager[] {new X509TrustManager() {
                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }

                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType) {
                    // trust all for test probes only
                }

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType) {
                    // trust all for test probes only
                }
            } }, new SecureRandom());
            return HttpClient.newBuilder().sslContext(sslContext).build();
        } catch (NoSuchAlgorithmException | KeyManagementException e) {
            throw new IllegalStateException("failed to build trust-all probe HttpClient", e);
        }
    }
}