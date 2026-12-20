package com.mobileagent.app.skill;

import com.alibaba.cloud.ai.graph.skills.SkillMetadata;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Resolves one skill's instruction text for a request locale.
 *
 * <p>English requests prefer the sibling {@code SKILL.en.md} of the skill directory and fall
 * back to the source {@code SKILL.md}. Chinese requests always keep the source file, so the
 * existing Chinese prompt text stays byte-identical.
 */
public final class SkillContentLoader {

    public static final String ENGLISH_VARIANT = "SKILL.en.md";

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(SkillContentLoader.class);

    private SkillContentLoader() {
    }

    public static String load(SkillMetadata metadata, boolean english) throws IOException {
        if (metadata == null) {
            return null;
        }
        if (english) {
            String directory = metadata.getSkillPath();
            if (directory != null && !directory.isBlank()) {
                Path variant = Path.of(directory, ENGLISH_VARIANT);
                if (Files.isRegularFile(variant)) {
                    return Files.readString(variant, StandardCharsets.UTF_8);
                }
                reportMissingVariant(directory);
            }
        }
        String content = metadata.getFullContent();
        return content != null && !content.isEmpty() ? content : metadata.loadFullContent();
    }

    /** Same variant preference for call sites that hold the source SKILL.md path directly. */
    public static String loadFromPath(Path skillFile, boolean english) throws IOException {
        if (english) {
            Path variant = skillFile.resolveSibling(ENGLISH_VARIANT);
            if (Files.isRegularFile(variant)) {
                return Files.readString(variant, StandardCharsets.UTF_8);
            }
            reportMissingVariant(skillFile.toAbsolutePath().getParent().toString());
        }
        return Files.readString(skillFile, StandardCharsets.UTF_8);
    }

    /**
     * 英文轮缺少 {@code SKILL.en.md} 时不再静默回落中文：默认强告警，严格模式下直接失败。
     * 中文轮不受影响，仍读源 {@code SKILL.md}。
     */
    private static void reportMissingVariant(String directory) {
        String message = "Missing English skill variant: " + directory + "/" + ENGLISH_VARIANT;
        if (Boolean.getBoolean("bank.i18n.skill.strict")) {
            throw new IllegalStateException(message);
        }
        log.error("[i18n] {} -> falling back to Chinese SKILL.md (explicit warning, not silent)", message);
    }
}
