package com.mobileagent.app.tools;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.nio.file.Path;
import java.util.List;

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
        String command = parseCommand(toolInput);
        if (command == null || command.isEmpty()) {
            return "错误：未提供要执行的命令";
        }

        try {
            List<String> argv = ScriptProcessSupport.parsePythonCommand(command, Path.of(projectRoot));
            log.info("[ExecuteScriptTool] running interpreter={} scriptChars={}",
                    argv.isEmpty() ? "-" : argv.get(0),
                    argv.size() > 1 ? argv.get(1).length() : 0);
            ProcessBuilder pb = new ProcessBuilder(argv);
            pb.directory(new java.io.File(projectRoot));
            pb.environment().put("PYTHONIOENCODING", "utf-8");
            ScriptProcessSupport.Execution execution = ScriptProcessSupport.execute(pb, TIMEOUT_SECONDS);
            if (execution.timedOut()) {
                return "错误：脚本执行超时（" + TIMEOUT_SECONDS + "秒），已终止";
            }
            if (execution.exitCode() != 0) {
                log.warn("[ExecuteScriptTool] Script exited with code {}: {}", execution.exitCode(), argv);
                return "脚本执行失败（退出码 " + execution.exitCode() + "）: " + execution.output();
            }
            String result = execution.output();
            log.info("[ExecuteScriptTool] Script output chars={}", result.length());
            return result;
        } catch (ScriptProcessSupport.RejectedException e) {
            return "错误：" + e.getMessage();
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
