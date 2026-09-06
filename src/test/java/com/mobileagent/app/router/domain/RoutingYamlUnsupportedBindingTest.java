package com.mobileagent.app.router.domain;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RoutingYamlUnsupportedBindingTest {

    @Test
    void unsupportedIsNestedUnderRoutingDomains() throws Exception {
        Path yml = Path.of("src/main/resources/application.yml");
        try (InputStream in = Files.newInputStream(yml)) {
            Map<String, Object> root = new Yaml().load(in);
            @SuppressWarnings("unchecked")
            Map<String, Object> routing = (Map<String, Object>) root.get("routing");
            assertThat(routing).doesNotContainKey("UNSUPPORTED");
            @SuppressWarnings("unchecked")
            Map<String, Object> domains = (Map<String, Object>) routing.get("domains");
            assertThat(domains).containsKey("UNSUPPORTED");
        }
    }
}
