/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent.acceptance.support;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 尾随某个服务日志文件，按固定前缀做结构化断言（计数 / 顺序）。
 *
 * <p>与 {@code smoke-bank-intent.sh} 的 {@code assert_log_count} / {@code assert_log_order}
 * 同口径：多 needle 为 AND 关系；以数字结尾的 needle 采用「其后不得紧跟数字或小数点」的
 * 边界匹配，避免 {@code amount=100} 误命中 {@code amount=1000}。
 *
 * @since 0.1.0
 */
public final class LogTailProbe {
    private final Path logFile;

    public LogTailProbe(Path logFile) {
        this.logFile = logFile;
    }

    public Path path() {
        return logFile;
    }

    /**
     * 读取当前日志全量行（文件不存在时返回空表）。
     *
     * @return 当前日志全量行
     */
    public List<String> lines() {
        try {
            if (!Files.exists(logFile)) {
                return List.of();
            }
            return Files.readAllLines(logFile, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("cannot read log " + logFile, e);
        }
    }

    /**
     * 统计同时包含全部 needle 的行数（AND）。
     *
     * @param needles
     *            需同时包含的匹配 needle
     * @return 同时包含全部 needle 的行数
     */
    public int count(String... needles) {
        int matched = 0;
        for (String line : lines()) {
            boolean all = true;
            for (String needle : needles) {
                if (!contains(line, needle)) {
                    all = false;
                    break;
                }
            }
            if (all) {
                matched++;
            }
        }
        return matched;
    }

    /**
     * 顺序判断：{@code first} 是否严格先于 {@code second}。
     *
     * @param first
     *            应先出现的 needle
     * @param second
     *            应后出现的 needle
     * @return {@code first} 是否严格先于 {@code second}
     */
    public boolean ordered(String first, String second) {
        List<String> lines = lines();
        int firstIndex = indexOf(lines, first);
        int secondIndex = indexOf(lines, second);
        return firstIndex >= 0 && secondIndex >= 0 && firstIndex < secondIndex;
    }

    /**
     * 从 {@code startLine} 之后（含）判断 {@code first} 是否严格先于 {@code second}。
     * 用于共享日志文件中「本场景开始之后」的相对顺序断言，避免被更早场景的同名工具调用干扰。
     *
     * @param startLine
     *            起始行（含，从 0 计数）
     * @param first
     *            应先出现的 needle
     * @param second
     *            应后出现的 needle
     * @return {@code first} 是否严格先于 {@code second}
     */
    public boolean orderedAfter(int startLine, String first, String second) {
        List<String> lines = lines();
        int firstIndex = indexOfFrom(lines, first, startLine);
        int secondIndex = indexOfFrom(lines, second, startLine);
        return firstIndex >= 0 && secondIndex >= 0 && firstIndex < secondIndex;
    }

    /**
     * 轮询等待某组合达到期望计数（日志落盘存在微小延迟，用于正向断言）。
     *
     * @param description
     *            失败描述
     * @param expected
     *            期望计数（达到即返回）
     * @param timeoutMillis
     *            最大等待
     * @param needles
     *            匹配 needle
     */
    public void awaitCount(String description, int expected, long timeoutMillis, String... needles) {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        int actual = count(needles);
        while (actual < expected && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(200);
            } catch (InterruptedException ignored) {
                break;
            }
            actual = count(needles);
        }
        if (actual < expected) {
            throw new AssertionError(description + " expected >= " + expected + " but got " + actual + " in "
                    + logFile);
        }
    }

    private static int indexOf(List<String> lines, String needle) {
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains(needle)) {
                return i;
            }
        }
        return -1;
    }

    private static int indexOfFrom(List<String> lines, String needle, int fromLine) {
        for (int i = Math.max(0, fromLine); i < lines.size(); i++) {
            if (lines.get(i).contains(needle)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean contains(String line, String needle) {
        if (needle.isEmpty()) {
            return true;
        }
        if (!Character.isDigit(needle.charAt(needle.length() - 1))) {
            return line.contains(needle);
        }
        int from = 0;
        while (true) {
            int index = line.indexOf(needle, from);
            if (index < 0) {
                return false;
            }
            int end = index + needle.length();
            if (end >= line.length() || (!Character.isDigit(line.charAt(end)) && line.charAt(end) != '.')) {
                return true;
            }
            from = index + 1;
        }
    }
}