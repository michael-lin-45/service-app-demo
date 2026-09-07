package com.mobileagent.app.tools;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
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

    public static final class RejectedException extends RuntimeException {
        public RejectedException(String message) {
            super(message);
        }
    }

    public record Execution(int exitCode, String output, boolean timedOut) {
    }

    private ScriptProcessSupport() {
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
        argv.add(interpreter);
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
        argv.add("python");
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

    public static Execution execute(ProcessBuilder pb, long timeoutSeconds) {
        pb.redirectErrorStream(true);
        Process process;
        try {
            process = pb.start();
        } catch (IOException e) {
            throw new IllegalStateException("启动进程失败: " + e.getMessage(), e);
        }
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
