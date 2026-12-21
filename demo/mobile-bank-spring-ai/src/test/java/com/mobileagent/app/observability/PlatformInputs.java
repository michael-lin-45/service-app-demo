package com.mobileagent.app.observability;

import java.nio.file.Files;
import java.nio.file.Path;

/** Explicit input to the joint contract suite. Never discover a sibling checkout. */
public final class PlatformInputs {
    private PlatformInputs() {}

    public static Path root() {
        String supplied = System.getenv("OBS_CONTRACT_ROOT");
        if (supplied == null || supplied.isBlank() || !Path.of(supplied).isAbsolute()) {
            throw new IllegalStateException("Set OBS_CONTRACT_ROOT to the absolute platform source directory");
        }
        Path root = Path.of(supplied).normalize();
        if (!Files.isDirectory(root.resolve("tools/observability"))
                || !Files.isRegularFile(root.resolve("observability/docs/contracts/contract-v1.lock.json"))) {
            throw new IllegalStateException("Incomplete platform contract input");
        }
        return root;
    }
}
