/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent.acceptance.support;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Generates ephemeral PKCS12 material for FEAT-043 acceptance tests via {@code keytool}.
 *
 * <p>Files are written under a temporary working directory and are never committed. A fixed
 * test-only password is used so the generated stores can be referenced from the {@code feat043}
 * Spring profile of every runtime without extra environment plumbing.
 *
 * @since 0.1.2
 */
public final class TlsMaterialGenerator {
    /** Test-only password; the material is throwaway and never reused across runs. */
    public static final String STORE_PASSWORD = "feat043-demo-pass";

    private static final String CERT_ALIAS = "bank-intent-local";

    private TlsMaterialGenerator() {
    }

    /**
     * Generated TLS material for FEAT-043 acceptance tests.
     *
     * @param directory directory receiving the generated stores
     * @param serverKeyStore downstream server identity keystore
     * @param clientTrustStore intent client truststore (contains the server certificate)
     */
    public record Material(Path directory, Path serverKeyStore, Path clientTrustStore) {
        /**
         * Returns a Spring {@code file:} location for the server keystore.
         *
         * @return location string
         */
        public String serverKeyStoreLocation() {
            return serverKeyStore.toUri().toString();
        }

        /**
         * Returns a Spring {@code file:} location for the client truststore.
         *
         * @return location string
         */
        public String clientTrustStoreLocation() {
            return clientTrustStore.toUri().toString();
        }
    }

    /**
     * Generates server identity and client trust material for localhost HTTPS.
     *
     * @param directory directory receiving the generated stores
     * @return generated material
     * @throws IOException if keytool execution fails
     * @throws InterruptedException if keytool is interrupted
     */
    public static Material generate(Path directory) throws IOException, InterruptedException {
        cleanDirectory(directory);
        Files.createDirectories(directory);
        Path serverKeyStore = directory.resolve("server.p12");
        runKeytool("-genkeypair", "-alias", CERT_ALIAS, "-keyalg", "RSA", "-keysize", "2048",
                "-storetype", "PKCS12", "-keystore", serverKeyStore.toString(), "-storepass", STORE_PASSWORD,
                "-keypass", STORE_PASSWORD, "-validity", "1", "-dname", "CN=localhost",
                "-ext", "SAN=DNS:localhost,IP:127.0.0.1");

        Path serverCert = directory.resolve("server.crt");
        runKeytool("-exportcert", "-alias", CERT_ALIAS, "-keystore", serverKeyStore.toString(),
                "-storepass", STORE_PASSWORD, "-file", serverCert.toString());

        Path clientTrustStore = directory.resolve("client-trust.p12");
        runKeytool("-importcert", "-alias", CERT_ALIAS, "-file", serverCert.toString(),
                "-keystore", clientTrustStore.toString(), "-storepass", STORE_PASSWORD,
                "-storetype", "PKCS12", "-noprompt");

        return new Material(directory, serverKeyStore, clientTrustStore);
    }

    /**
     * Generates a truststore containing only an unrelated self-signed certificate, used by the
     * negative TLS case (D7): the downstream server certificate is not trusted, so the outbound
     * handshake must fail instead of silently downgrading.
     *
     * @param directory directory receiving the generated store
     * @return the mismatched truststore path
     * @throws IOException if keytool execution fails
     * @throws InterruptedException if keytool is interrupted
     */
    public static Path generateMismatchedTrustStore(Path directory) throws IOException, InterruptedException {
        Files.createDirectories(directory);
        Files.deleteIfExists(directory.resolve("unrelated.p12"));
        Files.deleteIfExists(directory.resolve("unrelated.crt"));
        Files.deleteIfExists(directory.resolve("mismatched-trust.p12"));
        Path unrelatedKeyStore = directory.resolve("unrelated.p12");
        runKeytool("-genkeypair", "-alias", "unrelated", "-keyalg", "RSA", "-keysize", "2048",
                "-storetype", "PKCS12", "-keystore", unrelatedKeyStore.toString(), "-storepass", STORE_PASSWORD,
                "-keypass", STORE_PASSWORD, "-validity", "1", "-dname", "CN=unrelated");
        Path unrelatedCert = directory.resolve("unrelated.crt");
        runKeytool("-exportcert", "-alias", "unrelated", "-keystore", unrelatedKeyStore.toString(),
                "-storepass", STORE_PASSWORD, "-file", unrelatedCert.toString());
        Path mismatchedTrust = directory.resolve("mismatched-trust.p12");
        runKeytool("-importcert", "-alias", "unrelated", "-file", unrelatedCert.toString(),
                "-keystore", mismatchedTrust.toString(), "-storepass", STORE_PASSWORD,
                "-storetype", "PKCS12", "-noprompt");
        return mismatchedTrust;
    }

    /**
     * mTLS 客户端材料（D2/D3）：意图出站客户端 key-store（含私钥 + 证书），以及下游信任该
     * 客户端证书的 truststore。
     *
     * @param directory directory receiving the generated stores
     * @return client key-store + downstream truststore
     */
    public record ClientMaterial(Path clientKeyStore, Path clientTrustStore) {
    }

    /**
     * Generates the intent client identity key-store and a downstream truststore trusting that
     * client certificate, enabling mutual TLS between the intent router and a downstream agent.
     *
     * @param directory directory receiving the generated stores
     * @return generated client material
     * @throws IOException if keytool execution fails
     * @throws InterruptedException if keytool is interrupted
     */
    public static ClientMaterial generateClientMaterial(Path directory) throws IOException, InterruptedException {
        Files.createDirectories(directory);
        Path clientKeyStore = directory.resolve("client-key.p12");
        Path clientCert = directory.resolve("client.crt");
        Path clientTrustStore = directory.resolve("intent-client-trust.p12");
        Files.deleteIfExists(clientKeyStore);
        Files.deleteIfExists(clientCert);
        Files.deleteIfExists(clientTrustStore);
        runKeytool("-genkeypair", "-alias", "bank-intent-client", "-keyalg", "RSA", "-keysize", "2048",
                "-storetype", "PKCS12", "-keystore", clientKeyStore.toString(), "-storepass", STORE_PASSWORD,
                "-keypass", STORE_PASSWORD, "-validity", "1", "-dname", "CN=bank-intent-client");
        runKeytool("-exportcert", "-alias", "bank-intent-client", "-keystore", clientKeyStore.toString(),
                "-storepass", STORE_PASSWORD, "-file", clientCert.toString());
        runKeytool("-importcert", "-alias", "bank-intent-client", "-file", clientCert.toString(),
                "-keystore", clientTrustStore.toString(), "-storepass", STORE_PASSWORD,
                "-storetype", "PKCS12", "-noprompt");
        return new ClientMaterial(clientKeyStore, clientTrustStore);
    }

    private static void cleanDirectory(Path directory) throws IOException {
        if (!Files.exists(directory)) {
            return;
        }
        try (java.util.stream.Stream<Path> paths = Files.walk(directory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 清理失败交给 keytool 报更明确的错误
                }
            });
        }
    }

    private static void runKeytool(String... args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name", "").toLowerCase().contains("win") ? "keytool.exe" : "keytool")
                .toString());
        for (String arg : args) {
            command.add(arg);
        }
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        int exitCode = process.waitFor();
        if (exitCode != 0) {
            throw new IllegalStateException("keytool failed with exit code " + exitCode + ": " + output.trim());
        }
    }
}