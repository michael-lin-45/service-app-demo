/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent.acceptance.support;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyManagementException;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.UnrecoverableKeyException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * 拉起/停止五个 Spring Boot Jar 的生命周期管理，等价复用示例自带
 * {@code smoke-bank-intent.sh} 的编排逻辑：先启动四个业务 Agent 待其 {@code /health} 就绪，
 * 再启动入口 IntentBankRouter。工作目录设为 demo 根目录，使各服务的
 * {@code optional:file:./application-intent_local.yml} 正确解析。
 *
 * @since 0.1.0
 */
public final class SutStack implements AutoCloseable {
    /**
     * 意图入口服务 IntentBankRouter 端口。
     */
    public static final String INTENT_PORT = "18200";

    /**
     * 余额查询 Agent 端口。
     */
    public static final String BALANCE_PORT = "18201";

    /**
     * 转账 Agent 端口。
     */
    public static final String TRANSFER_PORT = "18202";

    /**
     * 理财顾问 Agent 端口。
     */
    public static final String WEALTH_ADVISOR_PORT = "18203";

    /**
     * 理财申购 Agent 端口。
     */
    public static final String WEALTH_PURCHASE_PORT = "18204";

    /**
     * 通用兜底 Agent 端口（fallback 远端委托目标）。
     */
    public static final String GENERAL_ASSISTANT_PORT = "18205";

    /**
     * 借记卡换卡 Agent 端口。
     */
    public static final String DEBIT_PORT = "18206";

    /**
     * 信用卡换卡 Agent 端口。
     */
    public static final String CREDIT_PORT = "18207";

    private static final String INTENT_LABEL = "intent";

    private static final Duration HEALTH_TIMEOUT = Duration.ofMinutes(3);

    private final Path root;
    private final Path logDir;
    private final Map<String, Process> processes = new LinkedHashMap<>();
    private final Map<String, Path> logFiles = new LinkedHashMap<>();
    private final Map<String, ServiceSpec> specs = new LinkedHashMap<>();
    private final boolean tlsMode;
    private TlsMaterialGenerator.ClientMaterial mtlsClient;

    public SutStack(Path root) {
        this(root, false);
    }

    /**
     * 构造 SUT 生命周期管理器。
     *
     * @param root demo 根目录
     * @param tlsMode enables the {@code feat043} profile on every service and HTTPS health checks on
     *            downstream agents (FEAT-043 secure-channel acceptance).
     */
    public SutStack(Path root, boolean tlsMode) {
        this.root = root;
        this.logDir = root.resolve("target").resolve("sut-logs");
        this.tlsMode = tlsMode;
    }

    /**
     * 某服务的日志文件路径（供 LogTailProbe 使用）。
     *
     * @param service
     *            服务标签（如 {@code intent}、{@code balance}）
     * @return 该服务日志文件路径
     */
    public Path logFile(String service) {
        Path log = logFiles.get(service);
        if (log == null) {
            throw new IllegalArgumentException("unknown service label: " + service);
        }
        return log;
    }

    /**
     * 依次启动四个业务 Agent 与入口 IntentBankRouter，并等待各自就绪。
     */
    public void startAll() {
        start("balance", "balance-agent-runtime", "bank-balance-agent-runtime", BALANCE_PORT);
        start("transfer", "transfer-agent-runtime", "bank-transfer-agent-runtime", TRANSFER_PORT);
        start("wealth-advisor", "wealth-advisor-agent-runtime", "bank-wealth-advisor-agent-runtime",
                WEALTH_ADVISOR_PORT);
        start("wealth-purchase", "wealth-purchase-agent-runtime", "bank-wealth-purchase-agent-runtime",
                WEALTH_PURCHASE_PORT);
        start("general-assistant", "general-assistant-agent-runtime", "bank-general-assistant-agent-runtime",
                GENERAL_ASSISTANT_PORT);
        start("debit", "debit-agent-runtime", "bank-debit-agent-runtime", DEBIT_PORT);
        start("credit", "credit-agent-runtime", "bank-credit-agent-runtime", CREDIT_PORT);
        start("intent", "intent-agent-runtime", "bank-intent-agent-runtime", INTENT_PORT);
    }

    private void start(String label, String module, String artifactId, String port) {
        start(label, module, artifactId, port, Map.of());
    }

    private void start(String label, String module, String artifactId, String port, Map<String, String> env) {
        Map<String, String> effectiveEnv = new LinkedHashMap<>(env == null ? Map.of() : env);
        if (tlsMode && !effectiveEnv.containsKey("SPRING_PROFILES_ACTIVE")) {
            effectiveEnv.put("SPRING_PROFILES_ACTIVE", "feat043");
        }
        specs.put(label, new ServiceSpec(module, artifactId, port, effectiveEnv));
        Path jar = root.resolve(module).resolve("target").resolve(artifactId + "-0.1.2.jar");
        if (!Files.exists(jar)) {
            throw new IllegalStateException("missing SUT jar (run `mvn package` first): " + jar);
        }
        Path log = logDir.resolve(label + ".log");
        logFiles.put(label, log);
        try {
            Files.createDirectories(logDir);
            List<String> command = new ArrayList<>();
            command.add(javaExecutable());
            if (tlsMode) {
                // Card discovery uses RestClient.create() (JVM default truststore); make the
                // JVM trust the generated server cert so intent can fetch downstream Agent Cards
                // over HTTPS, independent of the outbound ExternalTlsConfig trust-store.
                command.add("-Djavax.net.ssl.trustStore="
                        + root.resolve("target").resolve("feat043-tls").resolve("client-trust.p12").normalize());
                command.add("-Djavax.net.ssl.trustStorePassword=" + TlsMaterialGenerator.STORE_PASSWORD);
            }
            command.add("-jar");
            command.add(jar.toString());
            ProcessBuilder builder = new ProcessBuilder(command);
            if (!effectiveEnv.isEmpty()) {
                builder.environment().putAll(effectiveEnv);
            }
            builder.directory(root.toFile());
            builder.redirectOutput(log.toFile());
            builder.redirectErrorStream(true);
            processes.put(label, builder.start());
        } catch (IOException e) {
            throw new IllegalStateException("failed to start " + label, e);
        }
        waitForHealth(label, port);
    }

    private void waitForHealth(String label, String port) {
        boolean https = tlsMode && !INTENT_LABEL.equals(label);
        String url = (https ? "https" : "http") + "://127.0.0.1:" + port + "/health";
        HttpClient client = https
                ? (mtlsClient != null ? mtlsTrustAllHttpClient(mtlsClient) : trustAllHttpClient())
                : HttpClient.newHttpClient();
        long deadline = System.currentTimeMillis() + HEALTH_TIMEOUT.toMillis();
        while (System.currentTimeMillis() < deadline) {
            Process process = processes.get(label);
            if (process != null && !process.isAlive()) {
                throw new IllegalStateException(label + " exited before health check; see " + logFile(label));
            }
            try {
                HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(3)).GET()
                        .build();
                HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200 && response.body().contains("\"status\":\"healthy\"")) {
                    return;
                }
            } catch (IOException | InterruptedException ignored) {
                // 尚未就绪，继续轮询
            }
            try {
                Thread.sleep(2000);
            } catch (InterruptedException ignored) {
                break;
            }
        }
        throw new IllegalStateException(label + " did not become healthy at " + url);
    }

    /**
     * 停止单个服务（C5 下游故障注入用）。
     *
     * @param label
     *            服务标签
     */
    public void stop(String label) {
        Process process = processes.get(label);
        if (process == null) {
            return;
        }
        process.destroy();
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        } catch (InterruptedException ignored) {
            process.destroyForcibly();
        }
    }

    /**
     * 重启单个服务（C5 下游故障注入后恢复用）。
     *
     * @param label
     *            服务标签
     */
    public void restart(String label) {
        ServiceSpec spec = specs.get(label);
        if (spec == null) {
            throw new IllegalArgumentException("unknown service label: " + label);
        }
        start(label, spec.module(), spec.artifactId(), spec.port(), spec.env());
    }

    /**
     * 以给定额外环境变量重启任一服务（D 族 mTLS/协议下游变体用）。额外 env 覆盖基础 env，但
     * {@code SPRING_PROFILES_ACTIVE} 仍由 {@code tlsMode} 决定。
     *
     * @param label 服务标签
     * @param env 追加到该服务进程的环境变量
     */
    public void restartWithEnv(String label, Map<String, String> env) {
        ServiceSpec spec = specs.get(label);
        if (spec == null) {
            throw new IllegalArgumentException("unknown service label: " + label);
        }
        Map<String, String> merged = new LinkedHashMap<>(spec.env());
        merged.putAll(env);
        stop(label);
        start(label, spec.module(), spec.artifactId(), spec.port(), merged);
    }

    /**
     * 设置 mTLS 健康检查客户端材料（D2/D3：下游切 {@code client-auth=need} 后健康检查需携带
     * 客户端证书）。传 {@code null} 恢复普通 trust-all 健康检查。
     *
     * @param material 意图客户端材料，或 {@code null}
     */
    public void setMtlsClient(TlsMaterialGenerator.ClientMaterial material) {
        this.mtlsClient = material;
    }

    /**
     * 以给定环境变量重启入口服务（B6/B7 远端 fallback 变体、C6 目标 URL 不可达变体）。
     *
     * @param env 注入到入口进程的环境变量
     */
    public void restartIntentWithEnv(Map<String, String> env) {
        stop("intent");
        start("intent", "intent-agent-runtime", "bank-intent-agent-runtime", INTENT_PORT, env);
    }

    /**
     * 以给定远端 fallback 目标重启入口服务（B6/B7 远端 fallback 配置变体）。
     *
     * <p>空/空白目标表示恢复本地 {@code FinishAction} fallback（B4 默认）；非空目标通过
     * {@code BANK_DEMO_FALLBACK_TARGET} 环境变量注入，使入口的 fallback 结果函数返回
     * {@code a2a_delegate} 委托到该 {@code remote-agents} 目标。
     *
     * @param fallbackTarget 远端 fallback 目标 Agent 名（空表示本地 fallback）
     */
    public void restartIntentWithFallbackTarget(String fallbackTarget) {
        String target = fallbackTarget == null ? "" : fallbackTarget.trim();
        restartIntentWithEnv(target.isEmpty() ? Map.of() : Map.of("BANK_DEMO_FALLBACK_TARGET", target));
    }

    @Override
    public void close() {
        for (Process process : processes.values()) {
            process.destroy();
        }
        for (Process process : processes.values()) {
            try {
                if (!process.waitFor(5, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                }
            } catch (InterruptedException ignored) {
                process.destroyForcibly();
            }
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
                    // trust all for test health checks only
                }

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType) {
                    // trust all for test health checks only
                }
            } }, new SecureRandom());
            return HttpClient.newBuilder().sslContext(sslContext).build();
        } catch (NoSuchAlgorithmException | KeyManagementException e) {
            throw new IllegalStateException("failed to build trust-all test HttpClient", e);
        }
    }

    private static HttpClient mtlsTrustAllHttpClient(TlsMaterialGenerator.ClientMaterial material) {
        try {
            KeyStore keyStore = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(material.clientKeyStore())) {
                keyStore.load(in, TlsMaterialGenerator.STORE_PASSWORD.toCharArray());
            }
            KeyManagerFactory keyManagerFactory = KeyManagerFactory.getInstance(
                    KeyManagerFactory.getDefaultAlgorithm());
            keyManagerFactory.init(keyStore, TlsMaterialGenerator.STORE_PASSWORD.toCharArray());
            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(keyManagerFactory.getKeyManagers(), new TrustManager[] {new X509TrustManager() {
                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }

                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType) {
                    // trust all for test health checks only
                }

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType) {
                    // trust all for test health checks only
                }
            } }, new SecureRandom());
            return HttpClient.newBuilder().sslContext(sslContext).build();
        } catch (IOException | KeyStoreException | NoSuchAlgorithmException | CertificateException
            | UnrecoverableKeyException | KeyManagementException e) {
            throw new IllegalStateException("failed to build mTLS health client", e);
        }
    }

    private static String javaExecutable() {
        String binary = System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java";
        return Path.of(System.getProperty("java.home"), "bin", binary).toString();
    }

    /** 服务启动参数记录（供 {@link #restart(String)} 故障注入后恢复用）。 */
    private record ServiceSpec(String module, String artifactId, String port, Map<String, String> env) {}
}