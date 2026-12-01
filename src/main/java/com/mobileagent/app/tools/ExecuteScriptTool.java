package com.mobileagent.app.tools;

import com.mobileagent.app.observability.SpringToolExecutionMetrics;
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

    /** Request-level locale for scripts that provide locale-specific demo records. */
    static final String TURN_LOCALE_ENV = "APP_TURN_LOCALE";

    private final String projectRoot;
    private final ToolDefinition toolDefinition;
    private final Runnable onTerminal;

    public ExecuteScriptTool(String projectRoot) {
        this(projectRoot, null);
    }

    public ExecuteScriptTool(String projectRoot, SpringToolExecutionMetrics toolMetrics) {
        this.projectRoot = projectRoot;
        this.onTerminal = toolMetrics == null ? null
                : () -> toolMetrics.recordTerminal(SpringToolExecutionMetrics.Tool.SCRIPT);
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
        // Frozen request-level locale: English turns get English tool errors, Chinese wording stays verbatim.
        String turnLocale = com.mobileagent.app.i18n.TurnContext.locale();
        boolean english = com.mobileagent.app.i18n.AppLocale.isEnglish(turnLocale);
        String command = parseCommand(toolInput);
        if (command == null || command.isEmpty()) {
            return noCommandMessage(english);
        }

        try {
            List<String> argv = ScriptProcessSupport.parsePythonCommand(command, Path.of(projectRoot));
            log.info("[ExecuteScriptTool] running interpreter={} scriptChars={}",
                    argv.isEmpty() ? "-" : argv.get(0),
                    argv.size() > 1 ? argv.get(1).length() : 0);
            ProcessBuilder pb = new ProcessBuilder(argv);
            pb.directory(new java.io.File(projectRoot));
            pb.environment().put("PYTHONIOENCODING", "utf-8");
            // Request-level locale for scripts that keep locale-specific demo records.
            pb.environment().put(TURN_LOCALE_ENV, turnLocale);
            ScriptProcessSupport.Execution execution = ScriptProcessSupport.execute(pb, TIMEOUT_SECONDS, onTerminal);
            if (execution.timedOut()) {
                return timeoutMessage(english);
            }
            if (execution.exitCode() != 0) {
                log.warn("[ExecuteScriptTool] Script exited with code {}: {}", execution.exitCode(), argv);
                return exitCodeMessage(english, execution.exitCode(), execution.output());
            }
            String result = execution.output();
            if (english && containsCjk(result)) {
                // Register a missing English demo record instead of hiding the Chinese fallback.
                log.warn("[ExecuteScriptTool] english turn script output fell back to Chinese, scriptChars={}",
                        result.length());
            }
            log.info("[ExecuteScriptTool] Script output chars={}", result.length());
            return result;
        } catch (ScriptProcessSupport.RejectedException e) {
            return rejectedMessage(english, e.getMessage());
        } catch (Exception e) {
            log.error("[ExecuteScriptTool] Execution failed", e);
            return exceptionMessage(english, e.getMessage());
        }
    }

    /** Chinese wording is kept byte-for-byte; the English branch never echoes Chinese rejection reasons. */
    static String noCommandMessage(boolean english) {
        return english ? "Error: no script command was provided" : "错误：未提供要执行的命令";
    }

    static String timeoutMessage(boolean english) {
        return english
                ? "Error: script execution timed out (" + TIMEOUT_SECONDS + "s) and was terminated"
                : "错误：脚本执行超时（" + TIMEOUT_SECONDS + "秒），已终止";
    }

    static String exitCodeMessage(boolean english, int exitCode, String output) {
        return english
                ? "Script execution failed (exit code " + exitCode + "): " + output
                : "脚本执行失败（退出码 " + exitCode + "）: " + output;
    }

    static String rejectedMessage(boolean english, String reason) {
        return english
                ? "Error: the script command was rejected by the security policy"
                : "错误：" + reason;
    }

    static String exceptionMessage(boolean english, String reason) {
        return english
                ? "Script execution error. Please try again."
                : "脚本执行异常: " + reason;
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

    /** True when the script output still carries CJK characters (Chinese demo fallback). */
    static boolean containsCjk(String text) {
        if (text == null) {
            return false;
        }
        return text.codePoints().anyMatch(cp -> (cp >= 0x3400 && cp <= 0x9FFF) || (cp >= 0xF900 && cp <= 0xFAFF));
    }

    @Override
    public String toString() {
        return "ExecuteScriptTool{name='" + TOOL_NAME + "'}";
    }
}
