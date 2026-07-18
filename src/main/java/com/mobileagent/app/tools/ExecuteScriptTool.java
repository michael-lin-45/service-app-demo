package com.mobileagent.app.tools;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * 通用脚本执行工具 — 供 SKILL 步骤的 ReactAgent 调用，执行外部脚本获取数据。
 *
 * <p>SKILL.md 中声明调用脚本，ReactAgent 读取方法论后调用此工具执行脚本命令。
 * 例如：execute_script(command="python scripts/market_insight.py")
 *
 * <h3>安全限制（demo 级别）</h3>
 * <ul>
 *   <li>只允许执行 python 命令</li>
 *   <li>脚本路径必须在项目根目录的 scripts/ 下</li>
 *   <li>超时 30 秒自动终止</li>
 * </ul>
 */
@Slf4j
public class ExecuteScriptTool implements ToolCallback {

    private static final String TOOL_NAME = "execute_script";
    private static final String TOOL_DESCRIPTION =
        "执行外部脚本获取数据。参数：command(要执行的完整命令，如 'python scripts/market_insight.py')。返回脚本的stdout输出。";

    private static final String INPUT_SCHEMA = """
        {
          "type": "object",
          "properties": {
            "command": {
              "type": "string",
              "description": "要执行的完整命令，如 'python scripts/market_insight.py'。只允许 python 命令，脚本路径必须在 scripts/ 目录下。"
            }
          },
          "required": ["command"]
        }
        """;

    private static final long TIMEOUT_SECONDS = 30;

    private final String projectRoot;
    private final ToolDefinition toolDefinition;

    public ExecuteScriptTool(String projectRoot) {
        this.projectRoot = projectRoot;
        this.toolDefinition = DefaultToolDefinition.builder()
            .name(TOOL_NAME)
            .description(TOOL_DESCRIPTION)
            .inputSchema(INPUT_SCHEMA)
            .build();
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return toolDefinition;
    }

    @Override
    public String call(String toolInput) {
        log.info("[ExecuteScriptTool] call() input={}", toolInput);

        String command = parseCommand(toolInput);
        if (command == null || command.isEmpty()) {
            return "错误：未提供要执行的命令";
        }

        // 安全检查：只允许 python 命令
        String trimmed = command.trim();
        if (!trimmed.startsWith("python ") && !trimmed.startsWith("python3 ")) {
            return "错误：只允许执行 python 命令，收到: " + trimmed;
        }

        // 提取脚本路径，检查必须在 scripts/ 下
        String[] parts = trimmed.split("\\s+", 3);
        String scriptPath = parts.length > 1 ? parts[1] : "";
        if (!scriptPath.replace('\\', '/').contains("scripts/")) {
            return "错误：脚本路径必须在 scripts/ 目录下，收到: " + scriptPath;
        }

        try {
            ProcessBuilder pb = new ProcessBuilder("cmd", "/c", trimmed);
            pb.directory(new java.io.File(projectRoot));
            pb.redirectErrorStream(true);
            pb.environment().put("PYTHONIOENCODING", "utf-8");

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
                return "错误：脚本执行超时（" + TIMEOUT_SECONDS + "秒），已终止";
            }

            int exitCode = process.exitValue();
            if (exitCode != 0) {
                log.warn("[ExecuteScriptTool] Script exited with code {}: {}", exitCode, trimmed);
                return "脚本执行失败（退出码 " + exitCode + "）: " + output.toString().trim();
            }

            String result = output.toString().trim();
            log.info("[ExecuteScriptTool] Script output ({} chars): {}", result.length(),
                result.length() > 200 ? result.substring(0, 200) + "..." : result);
            return result;

        } catch (Exception e) {
            log.error("[ExecuteScriptTool] Execution failed", e);
            return "脚本执行异常: " + e.getMessage();
        }
    }

    private String parseCommand(String toolInput) {
        if (toolInput == null || toolInput.isEmpty()) return null;

        if (toolInput.trim().startsWith("{")) {
            try {
                var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
                var node = mapper.readTree(toolInput);
                if (node.has("command") && !node.get("command").isNull()) {
                    return node.get("command").asText();
                }
            } catch (Exception e) {
                log.debug("[ExecuteScriptTool] JSON parse failed, using raw text as command");
            }
        }
        return toolInput;
    }

    @Override
    public String toString() {
        return "ExecuteScriptTool{name='" + TOOL_NAME + "'}";
    }
}
