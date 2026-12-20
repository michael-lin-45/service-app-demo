package com.mobileagent.app.bank;

import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** Identity of the Spring AI bank artifact for the phone status bar. */
@RestController
@RequestMapping("/api/bank")
public class SpringBankRuntimeInfoController {

    @GetMapping(value = "/runtime-info", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, String>> runtimeInfo() {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(Map.of(
                        "system_key", "mbank-demo",
                        "producer", "mobile-ai-bank-agent",
                        "framework", "spring-ai"));
    }
}
