package com.mobileagent.app.tools;

import com.mobileagent.app.i18n.AppLocale;
import com.mobileagent.app.i18n.TurnContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** Turn-locale behaviour of {@link ExecuteScriptTool} error messages (5 branches). */
class ExecuteScriptToolTest {

    private static final String TURN_ID = "tool-locale-test";

    @TempDir
    Path projectRoot;

    @AfterEach
    void clearTurnLocale() {
        TurnContext.close(null, TURN_ID);
    }

    private void openTurn(String locale) {
        TurnContext.open(null, new TurnContext.Frozen(TURN_ID, locale, null));
    }

    @Test
    void englishTurnReturnsEnglishMissingCommandMessage() {
        openTurn(AppLocale.EN);
        String result = new ExecuteScriptTool(projectRoot.toString()).call("");
        assertThat(result).isEqualTo("Error: no script command was provided");
        assertThat(ExecuteScriptTool.containsCjk(result)).isFalse();
    }

    @Test
    void chineseTurnKeepsMissingCommandWordingVerbatim() {
        openTurn(AppLocale.ZH);
        String result = new ExecuteScriptTool(projectRoot.toString()).call(null);
        assertThat(result).isEqualTo("错误：未提供要执行的命令");
    }

    @Test
    void englishTurnDoesNotLeakChineseRejectionReason() {
        openTurn(AppLocale.EN);
        String result = new ExecuteScriptTool(projectRoot.toString())
                .call("python scripts/a.py | more");
        assertThat(result).isEqualTo("Error: the script command was rejected by the security policy");
        assertThat(ExecuteScriptTool.containsCjk(result)).isFalse();
    }

    @Test
    void chineseTurnKeepsRejectionReasonVerbatim() {
        openTurn(AppLocale.ZH);
        String result = new ExecuteScriptTool(projectRoot.toString())
                .call("python scripts/a.py | more");
        assertThat(result).isEqualTo("错误：命令包含非法字符");
    }

    @Test
    void englishMessagesNeverContainCjk() {
        assertThat(ExecuteScriptTool.containsCjk(ExecuteScriptTool.noCommandMessage(true))).isFalse();
        assertThat(ExecuteScriptTool.containsCjk(ExecuteScriptTool.timeoutMessage(true))).isFalse();
        assertThat(ExecuteScriptTool.containsCjk(ExecuteScriptTool.exitCodeMessage(true, 2, "boom"))).isFalse();
        assertThat(ExecuteScriptTool.containsCjk(
                ExecuteScriptTool.rejectedMessage(true, "未提供要执行的命令"))).isFalse();
        assertThat(ExecuteScriptTool.containsCjk(
                ExecuteScriptTool.exceptionMessage(true, "启动进程失败"))).isFalse();
    }

    @Test
    void chineseWordingIsUnchangedForAllFiveBranches() {
        assertThat(ExecuteScriptTool.noCommandMessage(false)).isEqualTo("错误：未提供要执行的命令");
        assertThat(ExecuteScriptTool.timeoutMessage(false)).isEqualTo("错误：脚本执行超时（30秒），已终止");
        assertThat(ExecuteScriptTool.exitCodeMessage(false, 2, "boom"))
                .isEqualTo("脚本执行失败（退出码 2）: boom");
        assertThat(ExecuteScriptTool.rejectedMessage(false, "命令包含非法字符"))
                .isEqualTo("错误：命令包含非法字符");
        assertThat(ExecuteScriptTool.exceptionMessage(false, "启动进程失败"))
                .isEqualTo("脚本执行异常: 启动进程失败");
    }
}
