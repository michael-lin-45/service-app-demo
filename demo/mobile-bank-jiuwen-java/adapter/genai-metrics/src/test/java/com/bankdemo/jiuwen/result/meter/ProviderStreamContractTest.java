package com.bankdemo.jiuwen.result.meter;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

/** Execute the original producer contracts as part of the reactor test suite. */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class ProviderStreamContractTest {
    @Test
    void streamAdmissionAndCancellation(@TempDir Path output) throws Exception {
        String previous = System.setProperty("gate.output", output.toString());
        try {
            StreamAdapterGate.main(new String[0]);
            WorkflowAdmissionGate.main(new String[0]);
            // The default suite already includes the real HTTP loopback.
            org.junit.jupiter.api.Assertions.assertEquals(1, StreamAdapterGate.realRequests.get());
        } finally {
            if (previous == null) System.clearProperty("gate.output");
            else System.setProperty("gate.output", previous);
        }
    }
}
