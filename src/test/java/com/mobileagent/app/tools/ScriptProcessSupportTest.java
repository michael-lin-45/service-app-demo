package com.mobileagent.app.tools;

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
    void executeTimesOutAndDoesNotHang() {
        ProcessBuilder ping = new ProcessBuilder("ping", "-n", "30", "127.0.0.1");
        long started = System.nanoTime();
        ScriptProcessSupport.Execution result = ScriptProcessSupport.execute(ping, 1);
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
        assertThat(result.timedOut()).isTrue();
        assertThat(elapsedMs).isLessThan(15_000);
    }
}
