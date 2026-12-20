package com.mobileagent.app.observability.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Set;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TelemetrySourceLeakGuardTest {

    /**
     * The target dev branch predates the observability hardening work and contains legacy
     * business logs that are still protected at runtime by the redacting Logback appender.
     * Keep this source guard focused on the migrated telemetry package and the boundaries
     * changed by this migration; the legacy package is covered by the runtime filter contract.
     */
    private static final Set<String> MIGRATED_BOUNDARIES = Set.of(
            "src/main/java/com/mobileagent/app/controller/BankController.java",
            "src/main/java/com/mobileagent/app/config/ModelConfig.java",
            "src/main/java/com/mobileagent/app/domain/ChatService.java",
            "src/main/java/com/mobileagent/app/execution/GraphExecutionEngine.java",
            "src/main/java/com/mobileagent/app/router/domain/DomainRouter.java",
            "src/main/java/com/mobileagent/app/router/subgraph/ContextRouter.java",
            "src/main/java/com/mobileagent/app/router/subgraph/SubGraphRouter.java");

    private static final Pattern RAW_LOG_ARGUMENT = Pattern.compile(
            "(?s)log\\.(trace|debug|info|warn|error)\\([^;]{0,600}"
                    + "(userInput=\\{\\}|input=\\{\\}|message=\\{\\}|query=\\{\\}|"
                    + "question=\\{\\}|response=\\{\\}|content=\\{\\}|raw=\\{\\}|"
                    + "sessionId=\\{\\}|threadId=\\{\\}|STATE DUMP)");

    @Test
    void productionSourcesDoNotUseKnownRawTelemetrySinks() throws IOException {
        Path sourceRoot = Path.of("src", "main", "java");
        List<String> violations = new ArrayList<>();

        try (Stream<Path> paths = Files.walk(sourceRoot)) {
            for (Path path : paths.filter(file -> file.toString().endsWith(".java")).toList()) {
                String normalizedPath = path.toString().replace('\\', '/');
                if (!normalizedPath.contains("src/main/java/com/mobileagent/app/observability/")
                        && !MIGRATED_BOUNDARIES.contains(normalizedPath)) {
                    continue;
                }
                String source = Files.readString(path, StandardCharsets.UTF_8);
                if (RAW_LOG_ARGUMENT.matcher(source).find()) {
                    violations.add(path + ": raw log argument");
                }
                if (source.contains(".recordException(")) {
                    violations.add(path + ": exception message exported to span");
                }
                if (source.contains("System.out.print") || source.contains("System.err.print")) {
                    violations.add(path + ": direct console output");
                }
                if (!path.endsWith("RedactingLogFilter.java") && source.contains(".getMessage()")) {
                    violations.add(path + ": exception message used directly");
                }
            }
        }

        assertThat(violations).isEmpty();
    }
}
