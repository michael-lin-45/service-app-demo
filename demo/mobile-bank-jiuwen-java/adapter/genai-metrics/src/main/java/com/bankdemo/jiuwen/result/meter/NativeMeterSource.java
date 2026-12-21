/* Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved. */
package com.bankdemo.jiuwen.result.meter;

import io.opentelemetry.api.metrics.Meter;

/** Deployment-owned SDK source. Request metadata and trace-only beans never provide this capability. */
public interface NativeMeterSource extends AutoCloseable {
    @Override default void close() { }

    Meter meter();

    /** A real owned reader/provider is configured and has not been closed. */
    boolean recordingEnabled();

    /** Recent exporter completion, not proof that an individual platform fact exists. */
    boolean exporting();
}
