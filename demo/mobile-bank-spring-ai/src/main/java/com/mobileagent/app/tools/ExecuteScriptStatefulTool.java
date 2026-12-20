package com.mobileagent.app.tools;

import com.alibaba.cloud.ai.graph.agent.tool.StateAwareToolCallback;
import com.alibaba.cloud.ai.graph.agent.tools.ToolContextHelper;
import com.mobileagent.app.observability.SpringToolExecutionMetrics;
import com.mobileagent.app.workflow.ScriptExecutor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.Arrays;
import java.util.Map;

/**
 * ExecuteScriptStatefulTool — ReactAgent 调用的有状态脚本执行工具 (StateAwareToolCallback)
 *
 * <p>与 {@link ExecuteScriptTool}（返回 raw stdout）不同，此工具：
 * <ol>
 *   <li>调用 {@link ScriptExecutor} 执行 Python 脚本</li>
 *   <li>解析 stdout JSON，提取 {@code stateUpdates} map</li>
 *   <li>将 {@code stateUpdates} 的每个 key 应用到 L2 OverAllState
 *       （通过 {@link ToolContextHelper#getStateForUpdate}）</li>
 *   <li>仅返回 {@code data} 的摘要给 LLM（不返回 raw JSON / stateUpdates）</li>
 * </ol>
 *
 * <h3>设计原则：Skill 对话，图决策</h3>
 * <p>工具的结构化输出（stateUpdates）写入 state，由图的条件边（gate）读取做合规路由。
 * LLM 只看到 data 摘要，用于决定下一步对话/工具调用，但不参与合规判定。
 *
 * <h3>输入格式</h3>
 * <pre>
 * execute_script_stateful(command="python scripts/wealth/FUND_PURCHASE/fund_purchase.py --action resolve_fund --customer-id 沈砚 --fund-name 招商白酒")
 * </pre>
 */
@Slf4j
public class ExecuteScriptStatefulTool implements StateAwareToolCallback {

    private static final String TOOL_NAME = "execute_script_stateful";
    private static final String TOOL_DESCRIPTION =
        "执行 Python 脚本获取数据，自动将结构化输出写入系统状态。"
        + "参数：command(要执行的完整命令，如 'python scripts/wealth/FUND_PURCHASE/fund_purchase.py --action resolve_fund --customer-id 沈砚 --fund-name 招商白酒')。"
        + "返回脚本的 data 摘要供你决策。stateUpdates 由系统自动处理，你无需关心。";

    private static final String INPUT_SCHEMA = """
        {
          "type": "object",
          "properties": {
            "command": {
              "type": "string",
              "description": "要执行的完整命令，如 'python scripts/wealth/FUND_PURCHASE/fund_purchase.py --action resolve_fund --customer-id 沈砚 --fund-name 招商白酒'。只允许 python 命令，脚本路径必须在 scripts/ 目录下。"
            }
          },
          "required": ["command"]
        }
        """;

    private static final com.fasterxml.jackson.databind.ObjectMapper OBJECT_MAPPER =
        new com.fasterxml.jackson.databind.ObjectMapper();

    private final ToolDefinition toolDefinition;
    private final ScriptExecutor scriptExecutor;
    private final Runnable onTerminal;

    public ExecuteScriptStatefulTool(ScriptExecutor scriptExecutor) {
        this(scriptExecutor, null);
    }

    public ExecuteScriptStatefulTool(ScriptExecutor scriptExecutor, SpringToolExecutionMetrics toolMetrics) {
        this.scriptExecutor = scriptExecutor;
        this.onTerminal = toolMetrics == null ? null
                : () -> toolMetrics.recordTerminal(SpringToolExecutionMetrics.Tool.STATEFUL_SCRIPT);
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
        return call(toolInput, null);
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        // Frozen request-level locale: English turns get English tool errors, Chinese wording stays verbatim.
        String turnLocale = com.mobileagent.app.i18n.TurnContext.locale();
        boolean english = com.mobileagent.app.i18n.AppLocale.isEnglish(turnLocale);
        long startTime = System.currentTimeMillis();
        String command = parseCommand(toolInput);
        if (command == null || command.isEmpty()) {
            return noCommandMessage(english);
        }

        // 安全检查：只允许 python 命令
        String trimmed = command.trim();
        if (!trimmed.startsWith("python ") && !trimmed.startsWith("python3 ")) {
            return pythonOnlyMessage(english, trimmed);
        }

        // 解析脚本路径 + 参数
        String[] parsed = splitCommand(trimmed);
        if (parsed.length < 2) {
            return commandFormatMessage(english);
        }
        String scriptPath = parsed[0];
        if (!scriptPath.replace('\\', '/').contains("scripts/")) {
            return scriptPathMessage(english, scriptPath);
        }
        String[] args = parsed.length > 2
            ? Arrays.copyOfRange(parsed, 1, parsed.length)
            : new String[0];

        // 执行脚本
        ScriptExecutor.ScriptResult result = onTerminal == null
                ? scriptExecutor.execute(scriptPath, args)
                : scriptExecutor.execute(scriptPath, onTerminal, args);

        // 应用 stateUpdates 到 L2 OverAllState（过滤 null key/value，ConcurrentHashMap 不允许 null）
        if (toolContext != null) {
            Map<String, Object> extraState = ToolContextHelper.getStateForUpdate(toolContext).orElse(null);
            if (extraState != null && result.getStateUpdates() != null) {
                int count = 0;
                for (Map.Entry<String, Object> entry : result.getStateUpdates().entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null) {
                        extraState.put(entry.getKey(), entry.getValue());
                        count++;
                    }
                }
                log.info("[ExecuteScriptStatefulTool] Applied {} stateUpdates ({} filtered): {}",
                    count, result.getStateUpdates().size() - count, result.getStateUpdates().keySet());
            }
        }

        String action = extractAction(args);
        long elapsed = System.currentTimeMillis() - startTime;
        log.info("[Timing] execute_script_stateful[{}] took {}ms (success={})", action, elapsed, result.isSuccess());

        // 返回 data 摘要给 LLM（不返回 stateUpdates / raw JSON wrapper）
        if (result.isSuccess()) {
            return summarizeData(result.getData());
        } else {
            return scriptFailedMessage(english, result.getErrorMessage());
        }
    }

    /** Chinese wording is kept byte-for-byte; English turns never see the Chinese prefix. */
    static String noCommandMessage(boolean english) {
        return english ? "Error: no script command was provided" : "错误：未提供要执行的命令";
    }

    static String pythonOnlyMessage(boolean english, String received) {
        return english
                ? "Error: only python commands are allowed, received: " + received
                : "错误：只允许执行 python 命令，收到: " + received;
    }

    static String commandFormatMessage(boolean english) {
        return english
                ? "Error: invalid command format, expected 'python <script> [args]'"
                : "错误：命令格式不正确，应为 'python <script> [args]'";
    }

    static String scriptPathMessage(boolean english, String scriptPath) {
        return english
                ? "Error: script path must be under the scripts/ directory, received: " + scriptPath
                : "错误：脚本路径必须在 scripts/ 目录下，收到: " + scriptPath;
    }

    static String scriptFailedMessage(boolean english, String reason) {
        return english
                ? "Script execution failed: " + reason
                : "脚本执行失败：" + reason;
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

    /** 将 data map 序列化为 JSON 字符串供 LLM 决策 */
    private String summarizeData(Map<String, Object> data) {
        if (data == null || data.isEmpty()) {
            return "脚本执行成功（无数据返回）";
        }
        try {
            String json = OBJECT_MAPPER.writeValueAsString(data);
            log.info("[ExecuteScriptStatefulTool] Returning data summary ({} chars)", 
                json.length() > 200 ? 200 : json.length());
            return json;
        } catch (Exception e) {
            log.warn("[ExecuteScriptStatefulTool] Failed to serialize data", e);
            return data.toString();
        }
    }

    /** 从 toolInput 解析 command 字段（支持 JSON 和 raw text） */
    private String parseCommand(String toolInput) {
        if (toolInput == null || toolInput.isEmpty()) return null;
        if (toolInput.trim().startsWith("{")) {
            try {
                var node = OBJECT_MAPPER.readTree(toolInput);
                if (node.has("command") && !node.get("command").isNull()) {
                    return node.get("command").asText();
                }
            } catch (Exception e) {
                log.debug("[ExecuteScriptStatefulTool] JSON parse failed, using raw text");
            }
        }
        return toolInput;
    }

    /**
     * 将命令字符串拆分为 [scriptPath, arg1, arg2, ...]
     * 输入: "python scripts/wealth/FUND_PURCHASE/fund_purchase.py --action resolve_fund --customer-id 沈砚"
     * 输出: ["scripts/wealth/FUND_PURCHASE/fund_purchase.py", "--action", "resolve_fund", "--customer-id", "沈砚"]
     */
    private String[] splitCommand(String command) {
        // 去掉前导 "python " 或 "python3 "
        String cmd = command;
        if (cmd.startsWith("python3 ")) cmd = cmd.substring("python3 ".length());
        else if (cmd.startsWith("python ")) cmd = cmd.substring("python ".length());
        return cmd.trim().split("\\s+");
    }

    @Override
    public String toString() {
        return "ExecuteScriptStatefulTool{name='" + TOOL_NAME + "'}";
    }
}
