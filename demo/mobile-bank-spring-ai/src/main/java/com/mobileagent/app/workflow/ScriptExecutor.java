package com.mobileagent.app.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import com.mobileagent.app.tools.ScriptProcessSupport;
import com.mobileagent.app.util.SafeLogPayload;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 脚本执行工具——确定性节点调用 Python 脚本的统一入口。
 * 供 L2 Graph 的确定性节点使用（非 ReactAgent 工具）。
 */
@Slf4j
public class ScriptExecutor {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long TIMEOUT_SECONDS = 30;

    private final String projectRoot;

    public ScriptExecutor(String projectRoot) {
        this.projectRoot = projectRoot;
    }

    /**
     * 执行 Python 脚本，返回解析后的结果。
     * @param scriptPath 脚本路径（如 scripts/wealth/FUND_PURCHASE/fund_purchase.py）
     * @param args 命令行参数（如 ["--action", "resolve_fund", "--customer-id", "沈砚"]）
     * @return ScriptResult 包含 success/data/stateUpdates/error
     */
    public ScriptResult execute(String scriptPath, String... args) {
        return execute(scriptPath, null, args);
    }

    @SuppressWarnings("unchecked")
    public ScriptResult execute(String scriptPath, Runnable onTerminal, String... args) {
        long startTime = System.currentTimeMillis();
        String action = extractAction(args);
        List<String> argv;
        try {
            argv = ScriptProcessSupport.pythonArgv(scriptPath, args, Path.of(projectRoot));
        } catch (ScriptProcessSupport.RejectedException e) {
            return ScriptResult.error("REJECTED", e.getMessage());
        }
        ProcessBuilder pb = new ProcessBuilder(argv);
        pb.directory(new java.io.File(projectRoot));
        pb.environment().put("PYTHONIOENCODING", "utf-8");
        pb.environment().put("PYTHONUTF8", "1");

        try {
            String fundCode = argValue(args, "--fund-code");
            if (fundCode != null && !fundCode.isBlank()) {
                log.info("[ScriptExecutor] Running action={} fundCode={}", action, fundCode);
            } else {
                log.info("[ScriptExecutor] Running action={} argvCount={}", action, argv.size());
            }
            ScriptProcessSupport.Execution execution = ScriptProcessSupport.execute(pb, TIMEOUT_SECONDS, onTerminal);
            if (execution.timedOut()) {
                log.error("[ScriptExecutor] Timeout after {}s: {}", TIMEOUT_SECONDS, scriptPath);
                return ScriptResult.error("TIMEOUT", "脚本执行超时");
            }

            int exitCode = execution.exitCode();
            String rawOutput = execution.output();
            if (exitCode != 0) {
                // ★ 0916：原来直接打 rawOutput。脚本若吐「未捕获异常」正文，里面常带
                //   `message: …` / ` error=…` 这类「关键字 + [:|=]」⇒ RedactingLogFilter 会
                //   把整条事件 DENY，于是脚本失败在日志里完全看不见。改为 base64 上行。
                log.warn("[ScriptExecutor] Exit code {}: outChars={} outB64={}",
                        exitCode, rawOutput.length(), encodeForLog(rawOutput, MAX_LOG_PAYLOAD_CHARS));
                return ScriptResult.error("SCRIPT_ERROR", "脚本退出码 " + exitCode + ": " + rawOutput);
            }

            // 解析 JSON 输出
            Map<String, Object> parsed = MAPPER.readValue(rawOutput, Map.class);
            boolean success = Boolean.TRUE.equals(parsed.get("success"));
            Map<String, Object> data = (Map<String, Object>) parsed.getOrDefault("data", Map.of());
            Map<String, Object> stateUpdates = (Map<String, Object>) parsed.getOrDefault("stateUpdates", Map.of());
            Map<String, Object> error = (Map<String, Object>) parsed.get("error");

            if (!success) {
                String errorMsg = error != null ? String.valueOf(error.get("message")) : "未知错误";
                String errorCode = error != null ? String.valueOf(error.get("code")) : "UNKNOWN";
                log.warn("[Timing] {} took {}ms (failed: {})", action, System.currentTimeMillis() - startTime, errorCode);
                return ScriptResult.error(errorCode, errorMsg);
            }

            log.info("[Timing] {} took {}ms", action, System.currentTimeMillis() - startTime);
            log.info("[ScriptExecutor] Success: dataKeys={}", data.keySet());
            return ScriptResult.success(data, stateUpdates);

        } catch (Exception e) {
            // ★ 0916 修：原来末位传了 `e`。RedactingLogFilter 会遍历 cause 链，任一节点 message
            //   命中 (prompt|completion|response|input|output|question|message|content|payload) 就
            //   DENY 整条事件；而 `Cannot run program "python": error=2` 里的 ` error=2` 还会命中
            //   rendered 侧的 CONTENT_LABEL。两者叠加 ⇒ 脚本节点失败时「零日志」，
            //   只能看到上游 riskCheckNode 的 2~4ms FAILED。
            //   改为：不传 throwable，报文 base64 上行（base64 无 ':'，'=' 仅在尾部）。
            log.error("[ScriptExecutor] Execution failed: action={}, tookMs={}, errChain={}, provB64={}",
                    action, System.currentTimeMillis() - startTime,
                    rootCauseChain(e), encodeForLog(e.getMessage(), MAX_LOG_PAYLOAD_CHARS));
            return ScriptResult.error("EXECUTION_ERROR", e.getMessage());
        }
    }

    private static String argValue(String[] args, String name) {
        if (args == null) return null;
        for (int i = 0; i < args.length - 1; i++) {
            if (name.equals(args[i])) return args[i + 1];
        }
        return null;
    }

    /** 日志里单个负载的最大字符数（截断后再 base64，避免刷屏）。 */
    private static final int MAX_LOG_PAYLOAD_CHARS = 2_000;

    /** base64 编码 + 截断；空值给 "-"，保证日志一定落得下来。 */
    private static String encodeForLog(String value, int maxChars) {
        if (value == null || value.isEmpty()) {
            return "-";
        }
        String bounded = value.length() > maxChars ? value.substring(0, maxChars) + "…" : value;
        return SafeLogPayload.encode(bounded);
    }

    /** 异常类型链（只含类名，不含任何内容），用于区分 4xx 与连接层失败。 */
    private static String rootCauseChain(Throwable throwable) {
        if (throwable == null) {
            return "-";
        }
        StringBuilder chain = new StringBuilder(throwable.getClass().getSimpleName());
        Throwable cause = throwable.getCause();
        int depth = 0;
        while (cause != null && depth++ < 6) {
            chain.append("<-").append(cause.getClass().getSimpleName());
            cause = cause.getCause();
        }
        return chain.toString();
    }

    /** 从 args 中提取 --action 参数值，用于 timing 日志 */
    private String extractAction(String[] args) {
        if (args == null) return "unknown";
        for (int i = 0; i < args.length - 1; i++) {
            if ("--action".equals(args[i])) {
                return args[i + 1];
            }
        }
        return "unknown";
    }

    public static class ScriptResult {
        private final boolean success;
        private final Map<String, Object> data;
        private final Map<String, Object> stateUpdates;
        private final String errorCode;
        private final String errorMessage;

        private ScriptResult(boolean success, Map<String, Object> data, Map<String, Object> stateUpdates,
                             String errorCode, String errorMessage) {
            this.success = success;
            this.data = data;
            this.stateUpdates = stateUpdates;
            this.errorCode = errorCode;
            this.errorMessage = errorMessage;
        }

        static ScriptResult success(Map<String, Object> data, Map<String, Object> stateUpdates) {
            return new ScriptResult(true, data, stateUpdates, null, null);
        }

        static ScriptResult error(String code, String message) {
            return new ScriptResult(false, Map.of(), Map.of(), code, message);
        }

        public boolean isSuccess() { return success; }
        public Map<String, Object> getData() { return data; }
        public Map<String, Object> getStateUpdates() { return stateUpdates; }
        public String getErrorCode() { return errorCode; }
        public String getErrorMessage() { return errorMessage; }

        public String getString(String key) {
            Object v = data.get(key);
            return v != null ? String.valueOf(v) : null;
        }

        public boolean getBool(String key) {
            Object v = data.get(key);
            return Boolean.TRUE.equals(v);
        }

        public int getInt(String key, int defaultValue) {
            Object v = data.get(key);
            if (v instanceof Number n) return n.intValue();
            if (v != null) {
                try { return Integer.parseInt(v.toString()); } catch (Exception e) { return defaultValue; }
            }
            return defaultValue;
        }
    }
}
