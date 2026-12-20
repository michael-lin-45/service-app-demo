package com.mobileagent.app.tools;

import com.mobileagent.app.i18n.AppLocale;
import com.mobileagent.app.i18n.TurnContext;
import com.mobileagent.app.workflow.ScriptExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** Turn-locale behaviour of {@link ExecuteScriptStatefulTool} error messages (5 branches). */
class ExecuteScriptStatefulToolTest {

    private static final String TURN_ID = "stateful-tool-locale-test";

    @TempDir
    Path projectRoot;

    @AfterEach
    void clearTurnLocale() {
        TurnContext.close(null, TURN_ID);
    }

    private void openTurn(String locale) {
        TurnContext.open(null, new TurnContext.Frozen(TURN_ID, locale, null));
    }

    private ExecuteScriptStatefulTool tool() {
        return new ExecuteScriptStatefulTool(new ScriptExecutor(projectRoot.toString()));
    }

    @Test
    void englishTurnReturnsEnglishMissingCommandMessage() {
        openTurn(AppLocale.EN);
        String result = tool().call("");
        assertThat(result).isEqualTo("Error: no script command was provided");
        assertThat(ExecuteScriptTool.containsCjk(result)).isFalse();
    }

    @Test
    void chineseTurnKeepsMissingCommandWordingVerbatim() {
        openTurn(AppLocale.ZH);
        String result = tool().call(null);
        assertThat(result).isEqualTo("错误：未提供要执行的命令");
    }

    @Test
    void englishTurnRejectsNonPythonCommandInEnglish() {
        openTurn(AppLocale.EN);
        String result = tool().call("bash scripts/a.sh");
        assertThat(result).isEqualTo("Error: only python commands are allowed, received: bash scripts/a.sh");
        assertThat(ExecuteScriptTool.containsCjk(result)).isFalse();
    }

    @Test
    void chineseTurnKeepsPythonOnlyWordingVerbatim() {
        openTurn(AppLocale.ZH);
        String result = tool().call("bash scripts/a.sh");
        assertThat(result).isEqualTo("错误：只允许执行 python 命令，收到: bash scripts/a.sh");
    }

    @Test
    void englishTurnRejectsPathOutsideScriptsInEnglish() {
        openTurn(AppLocale.EN);
        String result = tool().call("python other/a.py --action x");
        assertThat(result).isEqualTo(
                "Error: script path must be under the scripts/ directory, received: other/a.py");
        assertThat(ExecuteScriptTool.containsCjk(result)).isFalse();
    }

    @Test
    void chineseTurnKeepsScriptPathWordingVerbatim() {
        openTurn(AppLocale.ZH);
        String result = tool().call("python other/a.py --action x");
        assertThat(result).isEqualTo("错误：脚本路径必须在 scripts/ 目录下，收到: other/a.py");
    }

    @Test
    void englishMessagesNeverContainCjk() {
        assertThat(ExecuteScriptTool.containsCjk(ExecuteScriptStatefulTool.noCommandMessage(true))).isFalse();
        assertThat(ExecuteScriptTool.containsCjk(
                ExecuteScriptStatefulTool.pythonOnlyMessage(true, "bash run.sh"))).isFalse();
        assertThat(ExecuteScriptTool.containsCjk(ExecuteScriptStatefulTool.commandFormatMessage(true))).isFalse();
        assertThat(ExecuteScriptTool.containsCjk(
                ExecuteScriptStatefulTool.scriptPathMessage(true, "other/a.py"))).isFalse();
        assertThat(ExecuteScriptTool.containsCjk(
                ExecuteScriptStatefulTool.scriptFailedMessage(true, "script timed out"))).isFalse();
    }

    @Test
    void chineseWordingIsUnchangedForAllFiveBranches() {
        assertThat(ExecuteScriptStatefulTool.noCommandMessage(false))
                .isEqualTo("错误：未提供要执行的命令");
        assertThat(ExecuteScriptStatefulTool.pythonOnlyMessage(false, "bash run.sh"))
                .isEqualTo("错误：只允许执行 python 命令，收到: bash run.sh");
        assertThat(ExecuteScriptStatefulTool.commandFormatMessage(false))
                .isEqualTo("错误：命令格式不正确，应为 'python <script> [args]'");
        assertThat(ExecuteScriptStatefulTool.scriptPathMessage(false, "other/a.py"))
                .isEqualTo("错误：脚本路径必须在 scripts/ 目录下，收到: other/a.py");
        assertThat(ExecuteScriptStatefulTool.scriptFailedMessage(false, "脚本执行超时"))
                .isEqualTo("脚本执行失败：脚本执行超时");
    }
}
