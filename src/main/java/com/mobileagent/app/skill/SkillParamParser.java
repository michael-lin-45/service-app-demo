package com.mobileagent.app.skill;

import lombok.extern.slf4j.Slf4j;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Skill参数解析器 — 从 SKILL.md 的 YAML frontmatter 提取 parameters 定义
 *
 * <p>SKILL.md 格式:
 * <pre>
 * ---
 * name: wealth-recommend
 * description: ...
 * parameters:
 *   - name: riskLevel
 *     required: true
 *     type: enum
 *     enum: [激进, 稳健, 保守]
 *     question: 请问您的风险偏好？
 *     extraction_hints:
 *       高风险/进取: 激进
 *       低风险/安全: 保守
 * ---
 * (后续为 Skill 方法论正文，本解析器不处理)
 * </pre>
 */
@Slf4j
public class SkillParamParser {

    /**
     * 从 SKILL.md 文件解析参数定义列表
     *
     * @param skillFilePath SKILL.md 文件路径
     * @return 参数定义列表，解析失败返回空列表
     */
    public static List<SkillParamDef> parse(Path skillFilePath) {
        try {
            String content = Files.readString(skillFilePath);
            String yaml = extractFrontmatter(content);
            if (yaml == null || yaml.isEmpty()) {
                log.warn("[SkillParamParser] No frontmatter found in: {}", skillFilePath);
                return List.of();
            }

            Yaml yamlParser = new Yaml();
            Map<String, Object> root = yamlParser.load(yaml);
            if (root == null || !root.containsKey("parameters")) {
                log.debug("[SkillParamParser] No 'parameters' key in frontmatter: {}", skillFilePath);
                return List.of();
            }

            Object paramsObj = root.get("parameters");
            if (!(paramsObj instanceof List<?> paramsList)) {
                log.warn("[SkillParamParser] 'parameters' is not a list in: {}", skillFilePath);
                return List.of();
            }

            List<SkillParamDef> result = new ArrayList<>();
            for (Object item : paramsList) {
                if (item instanceof Map<?, ?> paramMap) {
                    SkillParamDef def = parseParamDef(paramMap);
                    if (def != null) {
                        result.add(def);
                    }
                }
            }

            log.info("[SkillParamParser] Parsed {} parameters from {}", result.size(), skillFilePath);
            return result;

        } catch (IOException e) {
            log.warn("[SkillParamParser] Failed to read: {}", skillFilePath, e);
            return List.of();
        }
    }

    /**
     * 提取 YAML frontmatter（两个 --- 之间的内容）
     */
    private static String extractFrontmatter(String content) {
        String trimmed = content.trim();
        if (!trimmed.startsWith("---")) {
            return null;
        }
        int start = trimmed.indexOf('\n') + 1;
        int end = trimmed.indexOf("\n---", start);
        if (end < 0) {
            return null;
        }
        return trimmed.substring(start, end);
    }

    /**
     * 解析单个参数定义
     */
    private static SkillParamDef parseParamDef(Map<?, ?> paramMap) {
        String name = getString(paramMap, "name");
        if (name == null || name.isEmpty()) {
            log.warn("[SkillParamParser] Parameter missing 'name', skipping");
            return null;
        }

        boolean required = getBool(paramMap, "required", false);
        String type = getString(paramMap, "type", "string");
        String question = getString(paramMap, "question");
        String defaultValue = getString(paramMap, "default_value");

        // enum values
        List<String> enumValues = null;
        Object enumObj = paramMap.get("enum");
        if (enumObj instanceof List<?> enumList) {
            enumValues = new ArrayList<>();
            for (Object e : enumList) {
                if (e != null) enumValues.add(e.toString());
            }
        }

        // extraction_hints (YAML key may be extraction_hints or extractionHints)
        Map<String, String> extractionHints = null;
        Object hintsObj = paramMap.get("extraction_hints");
        if (hintsObj == null) hintsObj = paramMap.get("extractionHints");
        if (hintsObj instanceof Map<?, ?> hintsMap) {
            extractionHints = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : hintsMap.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    extractionHints.put(entry.getKey().toString(), entry.getValue().toString());
                }
            }
        }

        return SkillParamDef.builder().name(name).required(required).type(type).enumValues(enumValues)
                .question(question).questionEn(getString(paramMap, "question_en"))
                .extractionHints(extractionHints).defaultValue(defaultValue).build();
    }

    private static String getString(Map<?, ?> map, String key) {
        Object val = map.get(key);
        return val != null ? val.toString() : null;
    }

    private static String getString(Map<?, ?> map, String key, String defaultVal) {
        Object val = map.get(key);
        return val != null ? val.toString() : defaultVal;
    }

    private static boolean getBool(Map<?, ?> map, String key, boolean defaultVal) {
        Object val = map.get(key);
        return val instanceof Boolean ? (Boolean) val : defaultVal;
    }
}
