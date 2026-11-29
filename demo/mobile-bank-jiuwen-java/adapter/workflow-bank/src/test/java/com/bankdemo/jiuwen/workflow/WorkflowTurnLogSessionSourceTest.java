package com.bankdemo.jiuwen.workflow;

import org.junit.jupiter.api.Test;

/** Standard discovery entry for the existing governed-session source regression fixture. */
class WorkflowTurnLogSessionSourceTest {
    @Test
    void governedSessionSourcePreservesTraceAndBusinessIsolation() throws Exception {
        WorkflowTurnLogSessionProbe.main(new String[0]);
    }
}
