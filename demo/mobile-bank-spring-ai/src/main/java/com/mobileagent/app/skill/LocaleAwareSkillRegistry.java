package com.mobileagent.app.skill;

import com.alibaba.cloud.ai.graph.skills.SkillMetadata;
import com.alibaba.cloud.ai.graph.skills.registry.SkillRegistry;
import com.mobileagent.app.i18n.AppLocale;
import com.mobileagent.app.i18n.TurnContext;
import org.springframework.ai.chat.prompt.SystemPromptTemplate;

import java.io.IOException;
import java.util.List;
import java.util.MissingResourceException;
import java.util.Optional;
import java.util.ResourceBundle;

/**
 * Request-locale view over a skill registry (F16).
 *
 * <p>{@code read_skill} resolves its content through {@link SkillRegistry#readSkillContent(String)},
 * which has no request state. This wrapper reads the frozen turn locale instead: English turns
 * prefer the sibling {@code SKILL.en.md} and fall back to the source {@code SKILL.md}; Chinese
 * turns delegate unchanged, so the existing Chinese text stays byte-identical.
 *
 * <p>English turns also receive English skill descriptions in the progressive-disclosure prompt;
 * unknown skills keep the source description rather than inventing one.
 */
public final class LocaleAwareSkillRegistry implements SkillRegistry {

    static final String ENGLISH_DESCRIPTIONS_BUNDLE = "i18n.skills_en";

    private final SkillRegistry delegate;

    public LocaleAwareSkillRegistry(SkillRegistry delegate) {
        this.delegate = delegate;
    }

    @Override
    public String readSkillContent(String skillName) throws IOException {
        if (!englishTurn()) {
            return delegate.readSkillContent(skillName);
        }
        Optional<SkillMetadata> metadata = delegate.get(skillName);
        if (metadata.isEmpty()) {
            // Preserve the delegate's own error contract for unknown skills.
            return delegate.readSkillContent(skillName);
        }
        return SkillContentLoader.load(metadata.get(), true);
    }

    @Override
    public List<SkillMetadata> listAll() {
        List<SkillMetadata> skills = delegate.listAll();
        if (!englishTurn()) {
            return skills;
        }
        return skills.stream().map(LocaleAwareSkillRegistry::withEnglishDescription).toList();
    }

    @Override
    public Optional<SkillMetadata> get(String skillName) {
        return delegate.get(skillName);
    }

    @Override
    public boolean contains(String skillName) {
        return delegate.contains(skillName);
    }

    @Override
    public int size() {
        return delegate.size();
    }

    @Override
    public void reload() {
        delegate.reload();
    }

    @Override
    public String getSkillLoadInstructions() {
        return delegate.getSkillLoadInstructions();
    }

    @Override
    public String getRegistryType() {
        return delegate.getRegistryType();
    }

    @Override
    public SystemPromptTemplate getSystemPromptTemplate() {
        return delegate.getSystemPromptTemplate();
    }

    private static boolean englishTurn() {
        return AppLocale.isEnglish(TurnContext.locale());
    }

    private static SkillMetadata withEnglishDescription(SkillMetadata source) {
        String key = "skill." + source.getName() + ".description";
        String description;
        try {
            description = ResourceBundle.getBundle(ENGLISH_DESCRIPTIONS_BUNDLE).getString(key);
        } catch (MissingResourceException e) {
            return source;
        }
        return SkillMetadata.builder()
            .name(source.getName())
            .description(description)
            .skillPath(source.getSkillPath())
            .source(source.getSource())
            .fullContent(source.getFullContent())
            .build();
    }
}
