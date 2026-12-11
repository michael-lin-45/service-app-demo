/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import com.mobilebank.cohort.NativeTurnRoster;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.SimpleCommandLinePropertySource;

/**
 * Isolated read-only Workflow bank service (79 native-graph design, Task 1).
 *
 * <p>The mode, system, producer and closure fingerprint are server-owned facts from
 * configuration; a client can neither choose nor override them. The service shares
 * nothing with the original DeepAgent process: different application, different port
 * (default 18411), no shared in-process state.</p>
 */
@SpringBootApplication
public class WorkflowBankApplication {

    /** Server-fixed mode name; never accepted from a client. */
    public static final String MODE = "WORKFLOW_BANK_READ_ONLY";

    /** Trusted producer of this mode (Task 4+ uses it for graph/event ownership). */
    public static final String PRODUCER = "mobile-bank-jiuwen-java-workflow";

    /** Business system identity; the badge field the original UI reads verbatim. Not a deploy alias such as jiuwen-workflow. */
    public static final String SYSTEM_KEY = "mobile-bank-jiuwen-java";

    private static ConfigurableApplicationContext context;

    @Bean
    NativeTurnRoster nativeTurnRoster(@Value("${BANK_NATIVE_TURN_READ_TOKEN:}") String token,
            @Value("${workflow.bank.input-execution.observation-enabled:false}") boolean observesInput,
            @Value("${workflow.bank.server-turn-metrics.enabled:false}") boolean observesTerminal) {
        return new NativeTurnRoster(SYSTEM_KEY, PRODUCER, observesInput && observesTerminal ? token : "");
    }

    public static void main(String[] args) {
        var commandLine = new SimpleCommandLinePropertySource(args);
        AccountTruthProvider.configureCommandLineDb(commandLine.getProperty(AccountTruthProvider.DB_PROPERTY));
        try {
            context = SpringApplication.run(WorkflowBankApplication.class, args);
        } catch (RuntimeException | Error failure) {
            AccountTruthProvider.configureCommandLineDb(null);
            throw failure;
        }
    }

    /** Clean shutdown used by tests and the runbook; never touches other processes. */
    static void stop() {
        if (context != null) {
            try {
                context.close();
            } finally {
                context = null;
                AccountTruthProvider.configureCommandLineDb(null);
            }
        }
    }

}
