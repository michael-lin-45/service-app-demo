package com.mobileagent.app.tools;

import com.mobileagent.app.mock.AccountTruthProvider;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Shared sandbox for Python scripts: no shell, scripts/ prefix, bounded wait.
 */
public final class ScriptProcessSupport {

    static final int MAX_OUTPUT_CHARS = 256 * 1024;

    // ── 解释器解析（0916）────────────────────────────────────────────
    /**
     * 解释器候选顺序：Linux 镜像通常只有 {@code python3}，Windows / Git-Bash 通常只有 {@code python}。
     * 顺序即优先级，第一个在 PATH 上命中者胜出。
     */
    private static final List<String> INTERPRETER_CANDIDATES = List.of("python3", "python");

    private static volatile String interpreterCache;

    // ── 脚本根目录解析（0916）────────────────────────────────────────
    /** 显式覆盖用系统属性（{@code -Dapp.project-root=…}）。 */
    public static final String PROJECT_ROOT_PROPERTY = "app.project-root";
    /** 显式覆盖用环境变量（systemd {@code Environment=} 可设）。 */
    private static final String PROJECT_ROOT_ENV = "APP_PROJECT_ROOT";
    /** 从 jar / classes 位置向上回溯的最大层数。 */
    private static final int ROOT_SEARCH_DEPTH = 4;

    public static final class RejectedException extends RuntimeException {
        public RejectedException(String message) {
            super(message);
        }
    }

    public record Execution(int exitCode, String output, boolean timedOut) {
    }

    private ScriptProcessSupport() {
    }

    /**
     * 解析可用的 python 解释器名（作为 argv[0]）。
     *
     * <p>★ 0916 修：原先 {@link #pythonArgv} 硬编码 {@code "python"}，而云端镜像只有
     * {@code /usr/bin/python3}（{@code command -v python} 为空）⇒ {@code ProcessBuilder.start()}
     * 抛 {@code Cannot run program "python": error=2}；偏偏这条 ERROR 又会被
     * RedactingLogFilter 整条 DENY（rendered 里含 {@code  error=2}）
     * ⇒ 外部症状是「脚本节点 2~4ms 就 FAILED、日志里零原因」。
     *
     * <p>结果按候选顺序缓存（进程内解释器不会变），避免每次执行都扫 PATH。
     */
    public static String resolvePythonInterpreter() {
        String cached = interpreterCache;
        if (cached != null) {
            return cached;
        }
        synchronized (ScriptProcessSupport.class) {
            if (interpreterCache == null) {
                interpreterCache = pickInterpreter();
            }
            return interpreterCache;
        }
    }

    private static String pickInterpreter() {
        for (String candidate : INTERPRETER_CANDIDATES) {
            if (isOnPath(candidate)) {
                return candidate;
            }
        }
        // 两者都不在 PATH：返回首选，让 ProcessBuilder 抛出真实错误，
        // 不要在这里静默改写语义（否则失败原因会从「找不到解释器」变成更难查的别的东西）。
        return INTERPRETER_CANDIDATES.get(0);
    }

    private static boolean isOnPath(String executable) {
        String path = System.getenv("PATH");
        if (path == null || path.isBlank()) {
            return false;
        }
        String[] suffixes = isWindows()
                ? new String[]{"", ".exe", ".cmd", ".bat"}
                : new String[]{""};
        for (String dir : path.split(File.pathSeparator)) {
            if (dir.isBlank()) {
                continue;
            }
            for (String suffix : suffixes) {
                try {
                    Path candidate = Path.of(dir, executable + suffix);
                    // 0 字节的「命中」要排除：Windows 上 %LOCALAPPDATA%\Microsoft\WindowsApps
                    // 下的 python3.exe 就是这种应用商店别名存根，存在但不可用
                    // ⇒ 若只判存在性，会优先选中一个跑不起来的解释器，比原来的报错更难查。
                    if (Files.isRegularFile(candidate) && Files.size(candidate) > 0) {
                        return true;
                    }
                } catch (RuntimeException | IOException ignored) {
                    // 非法 PATH 片段（含通配符等）或读不到属性：跳过，不影响其它目录
                }
            }
        }
        return false;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /**
     * 解析「脚本根目录」——即包含 {@code scripts/} 的那一层。
     *
     * <p>★ 0916 修：原先三处调用点都直接用 {@code System.getProperty("user.dir")}。
     * 云端 systemd 是 {@code WorkingDirectory=/opt/bank/app}，而源码里的 {@code scripts/}
     * 在 {@code /opt/bank/src/mobile-ai-bank-demo/scripts} ⇒ 根目录压根不对；更糟的是
     * {@link #resolveUnderScripts} 对<b>不存在</b>的路径只做词法归一、不报错，
     * 于是把不存在的路径原样交给 python。
     *
     * <p>优先级：
     * <ol>
     *   <li>{@code -Dapp.project-root} / {@code APP_PROJECT_ROOT}（部署可显式指定）</li>
     *   <li>{@code user.dir}（本地开发：cwd 即仓库根）</li>
     *   <li>jar / classes 所在目录及其祖先，最多回溯 {@value #ROOT_SEARCH_DEPTH} 层
     *       （服务 {@code java -jar} 部署：jar 旁放 {@code scripts/} 软链即可命中）</li>
     * </ol>
     * 全部落空时返回 {@code user.dir}（保持旧行为，让失败暴露在调用方）。
     *
     * <p>不做缓存：仅在三处配置构造时调用，缓存反而会在测试间串味。
     */
    public static Path resolveProjectRoot() {
        Path fallback = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();

        String override = System.getProperty(PROJECT_ROOT_PROPERTY);
        if (override == null || override.isBlank()) {
            override = System.getenv(PROJECT_ROOT_ENV);
        }
        if (override != null && !override.isBlank()) {
            Path candidate = Path.of(override.trim());
            if (hasScriptsDir(candidate)) {
                return candidate.toAbsolutePath().normalize();
            }
        }

        if (hasScriptsDir(fallback)) {
            return fallback;
        }

        for (Path base : codeSourceBases()) {
            Path cursor = base;
            for (int depth = 0; depth <= ROOT_SEARCH_DEPTH && cursor != null; depth++) {
                if (hasScriptsDir(cursor)) {
                    return cursor.toAbsolutePath().normalize();
                }
                cursor = cursor.getParent();
            }
        }
        return fallback;
    }

    /** 取本类所在 jar（或 classes 目录）的位置，作为回溯起点。 */
    private static List<Path> codeSourceBases() {
        List<Path> bases = new ArrayList<>();
        try {
            URL location = ScriptProcessSupport.class.getProtectionDomain()
                    .getCodeSource().getLocation();
            if (location != null) {
                Path path = Path.of(location.toURI());
                Path base = Files.isDirectory(path) ? path : path.getParent();
                if (base != null) {
                    bases.add(base);
                }
            }
        } catch (Exception ignored) {
            // 自定义 ClassLoader / 非 file: 协议取不到位置：退化为只用 user.dir
        }
        return bases;
    }

    private static boolean hasScriptsDir(Path root) {
        return root != null && Files.isDirectory(root.resolve("scripts"));
    }

    public static List<String> parsePythonCommand(String command, Path projectRoot) {
        if (command == null || command.isBlank()) {
            throw new RejectedException("未提供要执行的命令");
        }
        String trimmed = command.trim();
        if (containsMetacharacters(trimmed)) {
            throw new RejectedException("命令包含非法字符");
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("cmd ") || lower.startsWith("powershell") || lower.contains("/c ")) {
            throw new RejectedException("禁止通过 shell 执行");
        }
        if (!lower.startsWith("python ") && !lower.startsWith("python3 ")) {
            throw new RejectedException("只允许执行 python 命令，收到: " + trimmed);
        }
        String[] parts = trimmed.split("\\s+");
        if (parts.length < 2) {
            throw new RejectedException("缺少脚本路径");
        }
        String interpreter = parts[0].toLowerCase(Locale.ROOT);
        if (!"python".equals(interpreter) && !"python3".equals(interpreter)) {
            throw new RejectedException("只允许 python/python3 解释器");
        }
        Path script = resolveUnderScripts(parts[1], projectRoot);
        List<String> argv = new ArrayList<>();
        // ① 校验仍按「命令必须以 python/python3 开头」；② 真正落地的解释器取本机可用者
        // （LLM 只表达「用 python 跑」，选哪个二进制是运行时的事）。
        argv.add(resolvePythonInterpreter());
        argv.add(script.toString());
        for (int i = 2; i < parts.length; i++) {
            rejectUnsafeArg(parts[i], projectRoot);
            argv.add(parts[i]);
        }
        return argv;
    }

    public static List<String> pythonArgv(String scriptPath, String[] args, Path projectRoot) {
        Path script = resolveUnderScripts(scriptPath, projectRoot);
        List<String> argv = new ArrayList<>();
        argv.add(resolvePythonInterpreter());
        argv.add(script.toString());
        if (args != null) {
            for (String arg : args) {
                rejectUnsafeArg(arg, projectRoot);
                argv.add(arg);
            }
        }
        return argv;
    }

    static void rejectUnsafeArg(String arg, Path projectRoot) {
        if (arg == null) {
            return;
        }
        if (containsMetacharacters(arg)) {
            throw new RejectedException("参数包含非法字符");
        }
        String normalized = arg.replace('\\', '/');
        if (normalized.contains("..")) {
            throw new RejectedException("参数不允许路径穿越");
        }
        if (looksLikeFilesystemPath(normalized) && !normalized.startsWith("scripts/")) {
            resolveUnderScripts(normalized, projectRoot);
        }
    }

    private static boolean looksLikeFilesystemPath(String arg) {
        return arg.startsWith("/")
                || arg.matches("^[A-Za-z]:.*")
                || arg.startsWith("scripts/")
                || arg.endsWith(".py")
                || arg.endsWith(".sh");
    }

    public static Path resolveUnderScripts(String scriptPath, Path projectRoot) {
        if (scriptPath == null || scriptPath.isBlank()) {
            throw new RejectedException("脚本路径为空");
        }
        String normalized = scriptPath.replace('\\', '/');
        if (normalized.contains("..") || normalized.startsWith("/") || normalized.matches("^[A-Za-z]:.*")) {
            throw new RejectedException("脚本路径必须是 scripts/ 下的相对路径");
        }
        Path root = projectRoot.toAbsolutePath().normalize();
        Path scriptsRoot = root.resolve("scripts").normalize();
        Path resolved = root.resolve(normalized).toAbsolutePath().normalize();
        if (!resolved.startsWith(scriptsRoot)) {
            throw new RejectedException("脚本路径必须在 scripts/ 目录下，收到: " + scriptPath);
        }
        try {
            if (Files.exists(resolved)) {
                Path real = resolved.toRealPath();
                Path scriptsReal = Files.exists(scriptsRoot) ? scriptsRoot.toRealPath() : scriptsRoot;
                if (!real.startsWith(scriptsReal)) {
                    throw new RejectedException("脚本路径不能通过符号链接逃出 scripts/");
                }
                return real;
            }
        } catch (RejectedException e) {
            throw e;
        } catch (IOException ignored) {
            // fall through to lexical path when the file is not yet materialized
        }
        return resolved;
    }

    private static boolean runsWealthScript(ProcessBuilder pb) {
        if (pb.directory() == null || pb.command().size() < 2) {
            return false;
        }
        final Path script;
        try {
            script = Path.of(pb.command().get(1));
        } catch (InvalidPathException invalid) {
            return false;
        }
        if (!script.isAbsolute()) {
            return false;
        }
        Path wealth = pb.directory().toPath().toAbsolutePath().normalize().resolve("scripts/wealth");
        if (script.startsWith(wealth)) {
            return true;
        }
        try {
            return script.startsWith(wealth.toRealPath());
        } catch (IOException unavailable) {
            return false;
        }
    }

    public static Execution execute(ProcessBuilder pb, long timeoutSeconds) {
        return execute(pb, timeoutSeconds, null);
    }

    public static Execution execute(ProcessBuilder pb, long timeoutSeconds, Runnable onTerminal) {
        if (runsWealthScript(pb)) {
            var location = AccountTruthProvider.resolveLocation();
            if (!location.available()) {
                throw new RejectedException("账户数据源不可用");
            }
            pb.environment().put(AccountTruthProvider.DB_ENV, location.path().toString());
        }
        pb.redirectErrorStream(true);
        Process process;
        try {
            process = pb.start();
        } catch (IOException e) {
            throw new IllegalStateException("启动进程失败: " + e.getMessage(), e);
        }
        try {
            return collectOutput(process, timeoutSeconds);
        } finally {
            if (onTerminal != null) {
                onTerminal.run();
            }
        }
    }

    private static Execution collectOutput(Process process, long timeoutSeconds) {
        StringBuilder output = new StringBuilder();
        Thread reader = new Thread(() -> {
            try (BufferedReader in = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    if (output.length() >= MAX_OUTPUT_CHARS) {
                        output.append("\n…[truncated]");
                        break;
                    }
                    output.append(line).append('\n');
                }
            } catch (IOException ignored) {
                // process destroyed
            }
        }, "script-stdout");
        reader.setDaemon(true);
        reader.start();
        boolean finished;
        try {
            finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new IllegalStateException("脚本执行被中断", e);
        }
        if (!finished) {
            process.destroyForcibly();
            joinQuietly(reader);
            return new Execution(-1, output.toString().trim(), true);
        }
        joinQuietly(reader);
        return new Execution(process.exitValue(), output.toString().trim(), false);
    }

    private static boolean containsMetacharacters(String text) {
        return text.indexOf(';') >= 0
                || text.indexOf('|') >= 0
                || text.indexOf('&') >= 0
                || text.indexOf('\n') >= 0
                || text.indexOf('\r') >= 0
                || text.indexOf('`') >= 0;
    }

    private static void joinQuietly(Thread reader) {
        try {
            reader.join(1_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
