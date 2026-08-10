package com.mobileagent.app.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeUnit;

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
    @SuppressWarnings("unchecked")
    public ScriptResult execute(String scriptPath, String... args) {
        long startTime = System.currentTimeMillis();
        String action = extractAction(args);
        // 构建命令
        ProcessBuilder pb = new ProcessBuilder("cmd", "/c", "python", scriptPath);
        for (String arg : args) {
            pb.command().add(arg);
        }
        pb.directory(new java.io.File(projectRoot));
        pb.redirectErrorStream(true);
        pb.environment().put("PYTHONIOENCODING", "utf-8");
        pb.environment().put("PYTHONUTF8", "1");

        try {
            log.info("[ScriptExecutor] Running: python {} {} (action={})", scriptPath, String.join(" ", args), action);
            Process process = pb.start();

            StringBuilder output = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    output.append(line).append("\n");
                }
            }

            boolean finished = process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                log.error("[ScriptExecutor] Timeout after {}s: {}", TIMEOUT_SECONDS, scriptPath);
                return ScriptResult.error("TIMEOUT", "脚本执行超时");
            }

            int exitCode = process.exitValue();
            String rawOutput = output.toString().trim();
            if (exitCode != 0) {
                log.warn("[ScriptExecutor] Exit code {}: {}", exitCode, rawOutput);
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
            log.info("[ScriptExecutor] Success: data={}", data);
            return ScriptResult.success(data, stateUpdates);

        } catch (Exception e) {
            log.error("[ScriptExecutor] Execution failed (action={} took {}ms): {}", action, System.currentTimeMillis() - startTime, e.getMessage(), e);
            return ScriptResult.error("EXECUTION_ERROR", e.getMessage());
        }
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
