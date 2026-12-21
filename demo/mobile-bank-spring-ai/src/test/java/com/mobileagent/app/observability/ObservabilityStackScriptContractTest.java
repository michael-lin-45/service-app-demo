package com.mobileagent.app.observability;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

@org.junit.jupiter.api.Tag("platform-contract")
class ObservabilityStackScriptContractTest {

    @Test
    void startupScriptDisablesDuplicateJavaAgentRuntimeTelemetry() throws Exception {
        String script = Files.readString(PlatformInputs.root().resolve(Path.of("observability", "scripts", "start-observability-stack.ps1")));

        assertThat(script)
                .contains("-Dotel.instrumentation.runtime-telemetry.enabled=false")
                .contains("spring-boot.run.jvmArguments=\"")
                .doesNotContain("runtime-telemetry-java17.enabled=false");
    }
}
