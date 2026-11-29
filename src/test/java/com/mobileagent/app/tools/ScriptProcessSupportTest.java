package com.mobileagent.app.tools;

import com.mobileagent.app.mock.AccountTruthProvider;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ScriptProcessSupportTest {

    @TempDir
    Path projectRoot;

    @Test
    void rejectsShellAndMetacharacters() {
        Path scripts = projectRoot.resolve("scripts");
        scripts.toFile().mkdirs();

        assertThatThrownBy(() -> ScriptProcessSupport.parsePythonCommand(
                "cmd /c python scripts/a.py", projectRoot))
                .isInstanceOf(ScriptProcessSupport.RejectedException.class);
        assertThatThrownBy(() -> ScriptProcessSupport.parsePythonCommand(
                "python scripts/a.py; notepad", projectRoot))
                .isInstanceOf(ScriptProcessSupport.RejectedException.class);
        assertThatThrownBy(() -> ScriptProcessSupport.parsePythonCommand(
                "python scripts/a.py | more", projectRoot))
                .isInstanceOf(ScriptProcessSupport.RejectedException.class);
    }

    @Test
    void rejectsPathEscapeAndRequiresScriptsDir() throws Exception {
        Path scripts = projectRoot.resolve("scripts");
        scripts.toFile().mkdirs();
        Path nested = scripts.resolve("ok.py");
        nested.toFile().createNewFile();

        assertThatThrownBy(() -> ScriptProcessSupport.parsePythonCommand(
                "python scripts/../pom.xml", projectRoot))
                .isInstanceOf(ScriptProcessSupport.RejectedException.class);
        assertThatThrownBy(() -> ScriptProcessSupport.parsePythonCommand(
                "python C:/Windows/System32/calc.py", projectRoot))
                .isInstanceOf(ScriptProcessSupport.RejectedException.class);

        List<String> argv = ScriptProcessSupport.parsePythonCommand(
                "python scripts/ok.py --action x", projectRoot);
        assertThat(argv.get(0)).isIn("python", "python3");
        assertThat(argv).doesNotContain("cmd", "/c");
        assertThat(Path.of(argv.get(1)).normalize().startsWith(scripts.toAbsolutePath().normalize())).isTrue();
        assertThat(argv).contains("--action", "x");
    }

    @Test
    void rejectsDotDotInPythonArgv() throws Exception {
        Path scripts = projectRoot.resolve("scripts");
        scripts.toFile().mkdirs();
        scripts.resolve("ok.py").toFile().createNewFile();

        assertThatThrownBy(() -> ScriptProcessSupport.pythonArgv(
                "scripts/ok.py", new String[]{"--file", "../secret.txt"}, projectRoot))
                .isInstanceOf(ScriptProcessSupport.RejectedException.class);
    }

    @Test
    void wealthChildInheritsExplicitSpringDatabaseAndRejectsInvalidLocation() throws Exception {
        Path script = projectRoot.resolve("scripts/wealth/read_db_env.py");
        Files.createDirectories(script.getParent());
        Files.writeString(script, "import os\nprint(os.environ['WORKFLOW_BANK_ACCOUNT_DB'])\n");
        Path selected = projectRoot.resolve("demo accounts.db");
        List<String> argv = ScriptProcessSupport.pythonArgv(
                "scripts/wealth/read_db_env.py", new String[0], projectRoot);
        try {
            AccountTruthProvider.configure(selected.toString(), AccountTruthProvider.ORIGIN_COMMAND_LINE);
            ProcessBuilder wealth = new ProcessBuilder(argv).directory(projectRoot.toFile());
            wealth.environment().put(AccountTruthProvider.DB_ENV, projectRoot.resolve("other.db").toString());
            ScriptProcessSupport.Execution result = ScriptProcessSupport.execute(wealth, 10);
            assertThat(result.exitCode()).as(result.output()).isZero();
            assertThat(Path.of(result.output().strip())).isEqualTo(selected);
            assertThat(selected).doesNotExist();

            AccountTruthProvider.configure("relative.db", AccountTruthProvider.ORIGIN_COMMAND_LINE);
            ProcessBuilder rejected = new ProcessBuilder(argv).directory(projectRoot.toFile());
            assertThatThrownBy(() -> ScriptProcessSupport.execute(rejected, 10))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Invalid explicit account database path");
        } finally {
            AccountTruthProvider.configure(null, null);
        }
    }

    @Test
    void executeTimesOutAndDoesNotHang() {
        ProcessBuilder ping = new ProcessBuilder("ping", "-n", "30", "127.0.0.1");
        long started = System.nanoTime();
        ScriptProcessSupport.Execution result = ScriptProcessSupport.execute(ping, 1);
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
        assertThat(result.timedOut()).isTrue();
        assertThat(elapsedMs).isLessThan(15_000);
    }
}
