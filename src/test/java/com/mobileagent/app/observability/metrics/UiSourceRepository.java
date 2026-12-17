package com.mobileagent.app.observability.metrics;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 证据 TSV / 目录固定以 ../mobile-ai-bank-ui/ 前缀引用 UI 源文件。
 * 夹具自行定位真实 UI 仓库（环境变量优先，其次本机 worktree 约定），
 * 不依赖调用方是否恰好设置了 BANK_UI_REPO。
 */
final class UiSourceRepository {

    static final String UI_PREFIX = "../mobile-ai-bank-ui/";

    private static final String[] FALLBACK_ROOTS = {"demo/mobile-bank-ui", "../mobile-ai-bank-ui", "../ui-i18n"};

    private UiSourceRepository() {
    }

    static Path root() {
        String configured = System.getenv("BANK_UI_REPO");
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured);
        }
        for (String candidate : FALLBACK_ROOTS) {
            Path path = Path.of(candidate);
            if (Files.isDirectory(path)) {
                return path.toAbsolutePath();
            }
        }
        return null;
    }

    /** 把 ../mobile-ai-bank-ui/ 前缀的引用解析为真实文件路径；其他引用按原样解析。 */
    static Path resolve(String reference) {
        Path root = root();
        return root != null && reference.startsWith(UI_PREFIX)
                ? root.resolve(reference.substring(UI_PREFIX.length())) : Path.of(reference);
    }
}
