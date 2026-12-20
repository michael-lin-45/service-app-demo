package com.mobileagent.app.router.subgraph;

import com.mobileagent.app.data.RoutingResolution;
import com.mobileagent.app.data.RoutingResult;
import com.mobileagent.app.i18n.TurnContext;
import com.mobileagent.app.rag.adapter.SharedProductCatalogReader;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.Message;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 意图决议器 - 封装Phase2(改写+识别) + 消歧 + 模糊匹配
 *
 * 核心设计:
 * - 一个方法(resolve)，一次调用，一个结果
 * - Controller不需要知道消歧细节，只看RoutingResolution.status
 * - 消歧1次追问，回答仍模糊则直接拒绝
 * - 不依赖AgentStateManager，消歧状态由WealthService自管，通过参数传入
 *
 * RESUME决策不在本层: 本层只输出SWITCH，由executeRoute根据suspendedAgents状态决定是否resume。
 */
@Slf4j
@Service
public class SubGraphResolver {

    private final SubGraphRouter subGraphRouter;
    private final SubGraphRegistry subGraphRegistry;
    private final SharedProductCatalogReader products;

    public SubGraphResolver(SubGraphRouter subGraphRouter,
                               SubGraphRegistry subGraphRegistry) {
        this(subGraphRouter, subGraphRegistry, new SharedProductCatalogReader());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public SubGraphResolver(SubGraphRouter subGraphRouter, SubGraphRegistry subGraphRegistry,
                            SharedProductCatalogReader products) {
        this.subGraphRouter = subGraphRouter;
        this.subGraphRegistry = subGraphRegistry;
        this.products = products;
    }

    private static final String DEFAULT_INTENTION_TEMPLATE = "prompts/l1-intention.st";

    /**
     * 路由决策 - 统一入口
     *
     * @param chatHistoryMessages 对话历史Message对象列表(由调用方从MemorySessionStateStoreAdapter获取)
     * @param domainIntentScopeList 本领域意图的范围描述(含intentType+scope)，供belongs_to_domain判断
     */
    public RoutingResolution resolve(String sessionId, String userInput, RoutingResult phase1Result,
                                      List<Message> chatHistoryMessages,
                                      boolean inDisambiguation, String disambiguationGroupId,
                                      String intentRoutingTemplatePath,
                                      String domainIntentScopeList) {
        if (inDisambiguation) {
            if (isCancelExpression(userInput)) {
                log.info("[SubGraphResolver] Cancel detected during disambiguation");
                return RoutingResolution.cancelled();
            }
            return handleDisambiguationAnswer(sessionId, userInput, phase1Result, chatHistoryMessages,
                    disambiguationGroupId, intentRoutingTemplatePath,
                    domainIntentScopeList);
        }
        return resolveNewIntention(sessionId, userInput, phase1Result, chatHistoryMessages,
                intentRoutingTemplatePath, domainIntentScopeList);
    }

    private RoutingResolution resolveNewIntention(String sessionId, String userInput, RoutingResult phase1Result,
                                                    List<Message> chatHistoryMessages,
                                                    String intentRoutingTemplatePath,
                                                    String domainIntentScopeList) {
        String currentAgent = phase1Result.getRouteType() != null ? phase1Result.getRouteType() : "无";

        RoutingResult phase2 = subGraphRouter.rewriteAndIdentify(sessionId, userInput, phase1Result,
                currentAgent, null, null,
                intentRoutingTemplatePath, chatHistoryMessages, domainIntentScopeList);
        log.info("[SubGraphResolver] Phase2: intent={}, ambiguous={}, candidates={}",
                phase2.getIntentName(), phase2.isAmbiguous(), phase2.getCandidateIntents());

        if (phase2.isAmbiguous() && phase2.getCandidateIntents() != null && !phase2.getCandidateIntents().isEmpty()) {
            // 模型标了is_ambiguous=true，但如果intent_name已经是有效意图，信任intent_name，不消歧
            // 原因：LLM经常同时给出明确的intent_name和is_ambiguous=true（过度谨慎），
            // 只要intent_name有效且属于已知意图，就应该直接执行，不需要追问用户
            String topIntent = phase2.getIntentName();
            if (topIntent != null && !"UNKNOWN".equalsIgnoreCase(topIntent)
                    && subGraphRegistry.hasIntent(topIntent) && !subGraphRegistry.isGroupName(topIntent)) {
                log.info("[SubGraphResolver] Ambiguous but intent_name='{}' is valid, skipping disambiguation", topIntent);
            } else {
                // intent_name无效或为组名 → 触发消歧
                String groupId = resolveGroupId(phase2.getCandidateIntents());
                if (groupId != null && subGraphRegistry.getGroup(groupId) != null) {
                    log.info("[SubGraphResolver] Disambiguation: model flagged ambiguous, candidates={}",
                            phase2.getCandidateIntents());
                    return triggerDisambiguation(groupId, phase2);
                }
                // 候选意图不属于任何已知消歧组 → 信任首选意图
                log.info("[SubGraphResolver] Ambiguous but candidates not in any known group, trusting top intent: {}",
                        phase2.getIntentName());
            }
        }

        String effectiveIntent = phase2.getIntentName();
        String rewrittenInput = IntentRewriteSanitizer.usableRewritten(phase2.getRewrittenInput(), userInput);
        boolean recoveredFromUnknown = false;
        if (effectiveIntent == null || "UNKNOWN".equalsIgnoreCase(effectiveIntent)) {
            if (subGraphRegistry.hasIntent("WEALTH_INTERPRET") && isProductCardExplanation(userInput)) {
                log.info("[SubGraphResolver] Recovered UNKNOWN from matching product card identity");
                return RoutingResolution.resolved("WEALTH_INTERPRET", userInput, "SWITCH");
            }
            String guessed = subGraphRegistry.guessIntentFromInput(userInput);
            // 注册合法性校验：确定性补偿只允许落到已注册意图/已知组/Skill-only 意图，
            // 不把关键词猜测直接当成可执行意图。
            if (guessed != null && (subGraphRegistry.hasIntent(guessed)
                    || subGraphRegistry.isGroupName(guessed)
                    || subGraphRegistry.isSkillOnlyIntent(guessed))) {
                log.info("[SubGraphResolver] Recovered UNKNOWN via keywords: intent={}", guessed);
                effectiveIntent = guessed;
                recoveredFromUnknown = true;
            } else if (guessed != null) {
                log.warn("[SubGraphResolver] Ignored unregistered guessed intent: {}", guessed);
            }
        }
        if (!recoveredFromUnknown && !phase2.isBelongsToDomain()) {
            log.info("[SubGraphResolver] Out-of-domain detected by SubGraphRouter: intent={}, belongsToDomain=false → REROUTE",
                    effectiveIntent);
            return RoutingResolution.outOfDomain(effectiveIntent, rewrittenInput);
        }

        if (effectiveIntent == null || "UNKNOWN".equalsIgnoreCase(effectiveIntent)) {
            log.info("[SubGraphResolver] Intent completely unidentifiable");
            return RoutingResolution.rejected();
        }

        if (subGraphRegistry.isGroupName(effectiveIntent)) {
            SubGraphRegistry.IntentGroup group = subGraphRegistry.getGroup(effectiveIntent);
            if (group != null) {
                return triggerDisambiguation(effectiveIntent, phase2);
            }
        }

        if (!subGraphRegistry.hasIntent(effectiveIntent)) {
            // Skill-only intent (defined in yml but no graph-bean) → REROUTE to ORCHESTRATION
            if (subGraphRegistry.isSkillOnlyIntent(effectiveIntent)) {
                log.info("[SubGraphResolver] Skill-only intent detected: {} → REROUTE to ORCHESTRATION", effectiveIntent);
                return RoutingResolution.outOfDomain(effectiveIntent, rewrittenInput);
            }
            log.warn("[SubGraphResolver] Unknown intent: {}, attempting fuzzy match", effectiveIntent);
            effectiveIntent = subGraphRegistry.fuzzyMatchIntent(effectiveIntent, userInput);
            if (effectiveIntent == null) {
                return RoutingResolution.rejected();
            }
            // Fuzzy matched to skill-only intent → also REROUTE
            if (subGraphRegistry.isSkillOnlyIntent(effectiveIntent)) {
                log.info("[SubGraphResolver] Fuzzy matched to Skill-only intent: {} → REROUTE to ORCHESTRATION", effectiveIntent);
                return RoutingResolution.outOfDomain(effectiveIntent, rewrittenInput);
            }
            if (subGraphRegistry.isGroupName(effectiveIntent)) {
                SubGraphRegistry.IntentGroup group = subGraphRegistry.getGroup(effectiveIntent);
                if (group != null) {
                    return triggerDisambiguation(effectiveIntent, phase2);
                }
            }
            log.info("[SubGraphResolver] Fuzzy matched to: {}", effectiveIntent);
        }

        // RESUME由executeRoute根据suspendedAgents状态决定，本层统一输出SWITCH
        return RoutingResolution.resolved(effectiveIntent, rewrittenInput, "SWITCH");
    }

    // Only recover the read-only action emitted by ProductCardList. A code alone is
    // insufficient: purchases also carry a code, and free text can contain several intents.
    private boolean isProductCardExplanation(String input) {
        String code = TurnContext.productCode();
        if (code == null || TurnContext.productCodes().size() > 1 || input == null
                || !(input.startsWith("解读一下") || input.startsWith("Explain "))) {
            return false;
        }
        return products.findByCodeOrName(code)
                .filter(product -> product.code().equals(code))
                .filter(product -> input.equals("解读一下" + product.name())
                        || input.equals("Explain " + product.name() + "."))
                .isPresent();
    }

    private RoutingResolution triggerDisambiguation(String groupId, RoutingResult phase2) {
        SubGraphRegistry.IntentGroup group = subGraphRegistry.getGroup(groupId);
        if (group == null) {
            log.warn("[SubGraphResolver] Disambiguation failed: no group found for groupId={}", groupId);
            return RoutingResolution.rejected();
        }

        log.info("[SubGraphResolver] Entering disambiguation: groupId={}", groupId);

        return RoutingResolution.disambiguation(group.getDisambiguationQuestion(), group.getIntentNames());
    }

    private RoutingResolution handleDisambiguationAnswer(String sessionId, String userInput,
                                                               RoutingResult phase1Result,
                                                               List<Message> chatHistoryMessages,
                                                               String disambiguationGroupId,
                                                               String intentRoutingTemplatePath,
                                                               String domainIntentScopeList) {
        if (disambiguationGroupId == null) {
            return RoutingResolution.rejected();
        }

        SubGraphRegistry.IntentGroup group = subGraphRegistry.getGroup(disambiguationGroupId);
        if (group == null) {
            return RoutingResolution.rejected();
        }

        String currentAgent = "消歧模式";

        StringBuilder sb = new StringBuilder();
        sb.append("系统追问: \"").append(group.getDisambiguationQuestion()).append("\"\n");
        sb.append("候选意图:\n");
        for (String candidateName : group.getIntentNames()) {
            SubGraphRegistry.IntentConfig config = subGraphRegistry.getConfig(candidateName);
            sb.append("  · ").append(candidateName);
            if (config != null) {
                sb.append(" (").append(config.getDescription()).append(")");
            }
            sb.append("\n");
        }
        sb.append("用户回答应映射到上述候选意图之一");
        String disambigContext = sb.toString();

        RoutingResult rePhase1 = RoutingResult.builder()
                .routeType("SWITCH").reasoning("消歧回答重新识别").build();
        RoutingResult phase2 = subGraphRouter.rewriteAndIdentify(sessionId, userInput, rePhase1,
                currentAgent, null, disambigContext,
                intentRoutingTemplatePath, chatHistoryMessages, domainIntentScopeList);
        log.info("[SubGraphResolver] Disambiguation re-identify: intent={}, ambiguous={}",
                phase2.getIntentName(), phase2.isAmbiguous());

        String identifiedIntent = phase2.getIntentName();
        boolean isInGroupIntent = identifiedIntent != null
                && !"UNKNOWN".equalsIgnoreCase(identifiedIntent)
                && subGraphRegistry.hasIntent(identifiedIntent)
                && !subGraphRegistry.isGroupName(identifiedIntent)
                && group.getIntentNames().contains(identifiedIntent);

        if (isInGroupIntent) {
            log.info("[SubGraphResolver] Disambiguation resolved (in-group intent): intent={}",
                    identifiedIntent);

            String rewrittenInput = phase2.getRewrittenInput() != null ? phase2.getRewrittenInput() : userInput;
            return RoutingResolution.resolved(identifiedIntent, rewrittenInput, "SWITCH");
        }

        if (identifiedIntent != null
                && !"UNKNOWN".equalsIgnoreCase(identifiedIntent)
                && subGraphRegistry.hasIntent(identifiedIntent)
                && !subGraphRegistry.isGroupName(identifiedIntent)) {
            log.info("[SubGraphResolver] Disambiguation resolved (out-group intent): intent={}",
                    identifiedIntent);

            String rewrittenInput = phase2.getRewrittenInput() != null ? phase2.getRewrittenInput() : userInput;
            return RoutingResolution.resolved(identifiedIntent, rewrittenInput, "SWITCH");
        }

        if (identifiedIntent != null
                && subGraphRegistry.isGroupName(identifiedIntent)
                && identifiedIntent.equals(disambiguationGroupId)) {
            String defaultIntent = group.getIntentNames().get(0);
            log.info("[SubGraphResolver] Disambiguation resolved (group name, using first candidate): group={}, default={}",
                    identifiedIntent, defaultIntent);

            String rewrittenInput = phase2.getRewrittenInput() != null ? phase2.getRewrittenInput() : userInput;
            return RoutingResolution.resolved(defaultIntent, rewrittenInput, "SWITCH");
        }

        log.info("[SubGraphResolver] Disambiguation answer still ambiguous → rejected");
        return RoutingResolution.rejected();
    }

    private String resolveGroupId(List<String> candidateIntents) {
        if (candidateIntents != null && !candidateIntents.isEmpty()) {
            for (String candidate : candidateIntents) {
                SubGraphRegistry.IntentGroup group = subGraphRegistry.findGroupByIntent(candidate);
                if (group != null) {
                    return group.getGroupId();
                }
            }
        }
        return null;
    }

    private boolean isCancelExpression(String input) {
        if (input == null) return false;
        String trimmed = input.trim();
        return trimmed.matches("^(取消|算了|不要了|不了|放弃|不看了|不想了|不弄了).*$");
    }
}
