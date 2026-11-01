/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;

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

    /** Business system identity; the badge field the original UI reads verbatim. */
    public static final String SYSTEM_KEY = "mobile-bank-jiuwen-java";

    private static ConfigurableApplicationContext context;

    public static void main(String[] args) {
        context = SpringApplication.run(WorkflowBankApplication.class, args);
    }

    /** Clean shutdown used by tests and the runbook; never touches other processes. */
    static void stop() {
        if (context != null) {
            context.close();
            context = null;
        }
    }

}
