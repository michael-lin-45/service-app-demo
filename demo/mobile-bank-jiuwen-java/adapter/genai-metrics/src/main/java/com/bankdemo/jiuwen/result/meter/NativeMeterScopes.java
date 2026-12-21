package com.bankdemo.jiuwen.result.meter;

/** Canonical instrumentation scope strings shared by the independent meter and its original owners. */
final class NativeMeterScopes {
    static final String USER_HANDOFF = "openjiuwen.user.handoff.v1";
    static final String USER_REQUEST = "openjiuwen.user.request.v1";
    static final String ROOT_TASK_START = "openjiuwen.root.task.start.v1";
    static final String QUERY_TURN = "openjiuwen.query.turn.server.v1";

    private NativeMeterScopes() {
    }
}
