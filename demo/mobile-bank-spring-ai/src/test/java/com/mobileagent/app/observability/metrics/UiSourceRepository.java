package com.mobileagent.app.observability.metrics;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 证据 TSV / 目录固定以 ../mobile-ai-bank-ui/ 前缀引用 UI 源文件。
 * 夹具自行定位真实 UI 仓库（环境变量优先，其次同仓手机 UI），
 * 不依赖调用方是否恰好设置了 BANK_UI_REPO。
 */
final class UiSourceRepository {

    static final String UI_PREFIX = "../mobile-ai-bank-ui/";

    private UiSourceRepository() {
    }

    static Path root() {
        String configured = System.getenv("BANK_UI_REPO");
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured);
        }
        return Path.of("../mobile-bank-ui").toAbsolutePath().normalize();
    }

    /** Catalog references are stable protocol values, resolved against their owning module. */
    static Path resolve(String reference) {
        // Catalog 2026-12-12.1 pins the logical producer name before the shared-module move.
        // Never let a stale copy at the former Spring location satisfy RUN-008.
        if (reference.equals("src/main/java/com/mobileagent/app/rag/RagPipeline.java")) {
            reference = "demo/shared/bank-products/" + reference;
        }
        if (reference.startsWith(UI_PREFIX)) return root().resolve(reference.substring(UI_PREFIX.length()));
        return reference.startsWith("src/") ? Path.of(reference) : reference.startsWith("demo/") ? Path.of("../..").resolve(reference)
                : com.mobileagent.app.observability.PlatformInputs.root().resolve(reference);
    }
}
