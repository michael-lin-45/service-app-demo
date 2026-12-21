package com.mobileagent.app.mock;

import java.util.List;

/** Shared, deterministic selection rules. Rendering and telemetry stay with each bank. */
public final class ProductSelection {
    private ProductSelection() {}

    public record Selection(String risk, String type, String area, String message, List<String> codes) {}

    public static Selection select(String riskLevel, String productType, String focusArea, boolean localizedRequest) {
        String normalizedRisk = normalizeRiskLevel(riskLevel);
        String normalizedType = localizedRequest
                ? com.mobileagent.app.i18n.EnumNormalizer.productType(productType)
                : productType == null || productType.isEmpty() ? "全部" : productType;
        String normalizedArea = localizedRequest
                ? com.mobileagent.app.i18n.EnumNormalizer.focus(focusArea)
                : focusArea == null || focusArea.isEmpty() ? "全部" : focusArea;
        StringBuilder sb = new StringBuilder();
        sb.append("根据您的风险偏好（").append(normalizedRisk).append("）");
        if (!"全部".equals(normalizedType)) {
            sb.append("、产品类型（").append(normalizedType).append("）");
        }
        if (!"全部".equals(normalizedArea)) {
            sb.append("、投资方向（").append(normalizedArea).append("）");
        }
        sb.append("，为您推荐以下产品：\n");

        var selectedNames = new java.util.ArrayList<String>();
        // 按产品类型×投资方向双层筛选
        switch (normalizedRisk) {
            case "激进" -> {
                if (typeBranch(normalizedType, "理财", normalizedArea, localizedRequest)) {
                    if (matchesArea(normalizedArea, "科技")) appendRecommendation(sb, selectedNames, "- 科技主题理财进取版: 年化收益5.5%, 高风险, 科技赛道, 锁定6个月\n");
                    if (matchesArea(normalizedArea, "新能源")) appendRecommendation(sb, selectedNames, "- 新能源主题理财: 年化收益5.8%, 高风险, 新能源赛道, 锁定1年\n");
                    if (matchesArea(normalizedArea, "全部")) appendRecommendation(sb, selectedNames, "- 优选理财进取版: 年化收益5.5%, 高风险, 锁定6个月\n");
                }
                if (typeBranch(normalizedType, "基金", normalizedArea, localizedRequest)) {
                    if (matchesArea(normalizedArea, "科技")) appendRecommendation(sb, selectedNames, "- 科技成长基金: 年化收益6.8%, 高风险, 科技赛道, 锁定1年\n");
                    if (matchesArea(normalizedArea, "新能源")) appendRecommendation(sb, selectedNames, "- 新能源进取基金: 年化收益6.2%, 高风险, 新能源赛道, 锁定1年\n");
                    if (matchesArea(normalizedArea, "石油")) appendRecommendation(sb, selectedNames, "- 能源精选基金: 年化收益5.9%, 高风险, 石油石化, 锁定1年\n");
                    if (matchesArea(normalizedArea, "全部")) appendRecommendation(sb, selectedNames, "- 成长优选基金: 年化收益6.5%, 高风险, 锁定1年\n");
                }
                if (typeBranch(normalizedType, "股票", normalizedArea, localizedRequest)) {
                    if (matchesArea(normalizedArea, "科技")) appendRecommendation(sb, selectedNames, "- 科技龙头组合: 年化收益8.5%, 高风险, 科技赛道, 灵活交易\n");
                    if (matchesArea(normalizedArea, "新能源")) appendRecommendation(sb, selectedNames, "- 新能源龙头股: 年化收益7.8%, 高风险, 新能源赛道, 灵活交易\n");
                    if (matchesArea(normalizedArea, "全部")) appendRecommendation(sb, selectedNames, "- 激进成长股组合: 年化收益8.0%, 高风险, 灵活交易\n");
                }
                if (matchesArea(normalizedType, "保险")) appendRecommendation(sb, selectedNames, "- 投连险进取版: 年化收益5.0%, 高风险, 锁定3年\n");
                if (matchesArea(normalizedType, "黄金")) appendRecommendation(sb, selectedNames, "- 黄金ETF联接: 年化收益8.2%(浮动), 高风险, 灵活申赎\n");
            }
            case "保守" -> {
                if (typeBranch(normalizedType, "理财", normalizedArea, localizedRequest)) {
                    if (matchesArea(normalizedArea, "科技")) appendRecommendation(sb, selectedNames, "- 科技蓝筹稳健债: 年化收益3.0%, 低风险, 科技板块, 灵活申赎\n");
                    if (matchesArea(normalizedArea, "新能源")) appendRecommendation(sb, selectedNames, "- 新能源稳健理财: 年化收益2.9%, 低风险, 新能源板块, 锁定3个月\n");
                    if (matchesArea(normalizedArea, "全部")) appendRecommendation(sb, selectedNames, "- 安心宝定期: 年化收益2.8%, 低风险, 锁定3个月\n");
                }
                if (typeBranch(normalizedType, "基金", normalizedArea, localizedRequest)) {
                    if (matchesArea(normalizedArea, "科技")) appendRecommendation(sb, selectedNames, "- 科技稳健债基: 年化收益3.2%, 低风险, 科技板块, 灵活申赎\n");
                    if (matchesArea(normalizedArea, "全部")) appendRecommendation(sb, selectedNames, "- 稳利宝货币基金: 年化收益2.3%, 极低风险, 灵活申赎\n");
                }
                if (typeBranch(normalizedType, "股票", normalizedArea, localizedRequest)) {
                    if (matchesArea(normalizedArea, "全部")) appendRecommendation(sb, selectedNames, "- 高股息蓝筹股: 年化股息4.5%, 低风险, 长期持有\n");
                }
                if (matchesArea(normalizedType, "保险")) appendRecommendation(sb, selectedNames, "- 年金险稳健版: 年化收益3.0%, 低风险, 锁定5年\n");
                if (matchesArea(normalizedType, "黄金")) appendRecommendation(sb, selectedNames, "- 积存金: 年化收益3.5%(浮动), 低风险, 灵活申赎\n");
            }
            default -> { // 稳健
                if (typeBranch(normalizedType, "理财", normalizedArea, localizedRequest)) {
                    if (matchesArea(normalizedArea, "科技")) appendRecommendation(sb, selectedNames, "- 科技稳健混合理财: 年化收益4.2%, 中低风险, 科技板块, 锁定6个月\n");
                    if (matchesArea(normalizedArea, "新能源")) appendRecommendation(sb, selectedNames, "- 新能源稳健理财: 年化收益3.9%, 中低风险, 新能源板块, 锁定3个月\n");
                    if (matchesArea(normalizedArea, "全部")) appendRecommendation(sb, selectedNames, "- 稳利宝稳健版: 年化收益3.5%, 中低风险, 灵活申赎\n");
                }
                if (typeBranch(normalizedType, "基金", normalizedArea, localizedRequest)) {
                    if (matchesArea(normalizedArea, "科技")) appendRecommendation(sb, selectedNames, "- 科技稳健混合基金: 年化收益4.5%, 中低风险, 科技板块, 锁定6个月\n");
                    if (matchesArea(normalizedArea, "新能源")) appendRecommendation(sb, selectedNames, "- 新能源稳健债基: 年化收益3.9%, 中低风险, 新能源板块, 锁定3个月\n");
                    if (matchesArea(normalizedArea, "全部")) {
                        appendRecommendation(sb, selectedNames, localizedRequest
                                ? "- 汇添富稳健债券: 年化收益3.8%, 中低风险, 锁定3个月\n"
                                : "- 沪深300指数基金: 年化收益4.5%, 中风险, 灵活申赎\n");
                    }
                }
                if (typeBranch(normalizedType, "股票", normalizedArea, localizedRequest)) {
                    if (matchesArea(normalizedArea, "全部")) {
                        appendRecommendation(sb, selectedNames, localizedRequest
                                ? "- 高股息蓝筹股: 年化股息4.5%, 低风险, 长期持有\n"
                                : "- 红利低波组合: 年化收益5.0%, 中风险, 灵活交易\n");
                    }
                }
                if (matchesArea(normalizedType, "保险")) appendRecommendation(sb, selectedNames, "- 增额终身寿险: 年化收益3.2%, 低风险, 长期持有\n");
                if (matchesArea(normalizedType, "黄金")) appendRecommendation(sb, selectedNames, "- 黄金积存计划: 年化收益4.0%(浮动), 中低风险, 定投\n");
            }
        }
        if ("全部".equals(normalizedType)
                && (!localizedRequest || "全部".equals(normalizedArea) || sb.indexOf("\n- ") < 0)) {
            appendGeneralAlternatives(sb, selectedNames, normalizedRisk);
        }
        // Localized customer workflows share the catalog risk ceiling in either language.
        // Direct tooling retains the original fixture result and product count.
        if (localizedRequest) {
            sb = new StringBuilder(enforceRiskCeiling(sb.toString(), normalizedRisk));
        }

        sb.append("\n温馨提示: 理财有风险,投资需谨慎。过往收益不代表未来表现。");

        var selectedCodes = selectedNames.stream().allMatch(name -> exactCatalogSelection(name).isPresent()) ? selectedNames.stream()
                .map(ProductSelection::exactCatalogSelection).map(java.util.Optional::get)
                .filter(product -> !localizedRequest || riskRank(product.riskLevel()) <= riskCeiling(normalizedRisk))
                .map(ProductCatalog.Product::code).toList() : null;
        return new Selection(normalizedRisk, normalizedType, normalizedArea, sb.toString(), selectedCodes);
    }

    /** 指定主题时，未选产品类型也要进入理财、基金、股票里的主题分支。 */
    private static boolean typeBranch(String userType, String branch, String focus, boolean localizedRequest) {
        if (!localizedRequest) {
            return matchesArea(userType, branch);
        }
        if (branch.equals(userType)) {
            return true;
        }
        return "全部".equals(userType)
                && focus != null
                && !"全部".equals(focus)
                && ("理财".equals(branch) || "基金".equals(branch) || "股票".equals(branch));
    }

    /** 风险偏好 → 推荐侧允许的最高风险等级（R1–R5）。 */
    private static int riskCeiling(String risk) {
        if ("保守".equals(risk)) return 1;
        if ("激进".equals(risk)) return 5;
        return 2; // 稳健
    }

    /** 目录里的风险等级（R1–R5）→ 可比较的序号；目录未登记的产品返回 0，不臆断风险。 */
    private static int riskRank(String riskLevel) {
        if (riskLevel == null || riskLevel.length() < 2) return 0;
        char c = riskLevel.charAt(1);
        return c >= '1' && c <= '5' ? c - '0' : 0;
    }

    /**
     * 按风险上限过滤推荐行。风险等级取自 {@link ProductCatalog}（单一事实源），
     * 而不是本类的展示文案，避免文案标签与目录数据不一致时把高风险产品放进低风险档。
     */
    private static String enforceRiskCeiling(String text, String risk) {
        int ceiling = riskCeiling(risk);
        if (ceiling >= 5) return text;
        StringBuilder out = new StringBuilder();
        for (String line : text.split("\n")) {
            if (line.startsWith("- ")) {
                String name = line.substring(2).split(":")[0].trim();
                int rank = ProductCatalog.find(name).map(p -> riskRank(p.riskLevel())).orElse(0);
                if (rank > ceiling) continue;
            }
            out.append(line).append('\n');
        }
        return out.toString();
    }

    /** 没有指定主题，或该主题在目录里没有对应产品时，保留原来的通用款。 */
    private static void appendGeneralAlternatives(StringBuilder sb, java.util.List<String> selectedNames, String risk) {
        switch (risk) {
            case "激进" -> {
                appendRecommendation(sb, selectedNames, "- 天天利进取版: 年化收益4.2%, 中高风险, 灵活申赎\n");
                appendRecommendation(sb, selectedNames, "- 汇添富精选混合: 年化收益5.8%, 高风险, 锁定6个月\n");
                appendRecommendation(sb, selectedNames, "- 成长优选基金: 年化收益6.5%, 高风险, 锁定1年\n");
            }
            case "保守" -> {
                appendRecommendation(sb, selectedNames, "- 安心宝定期: 年化收益2.8%, 低风险, 锁定3个月\n");
                appendRecommendation(sb, selectedNames, "- 稳利宝保本版: 年化收益3.0%, 低风险, 灵活申赎\n");
                appendRecommendation(sb, selectedNames, "- 国债逆回购: 年化收益2.5%, 极低风险, 隔夜\n");
            }
            default -> {
                appendRecommendation(sb, selectedNames, "- 稳利宝稳健版: 年化收益3.5%, 中低风险, 灵活申赎\n");
                appendRecommendation(sb, selectedNames, "- 汇添富稳健债券: 年化收益3.8%, 中低风险, 锁定3个月\n");
                appendRecommendation(sb, selectedNames, "- 优选理财组合A: 年化收益4.0%, 中风险, 锁定6个月\n");
            }
        }
    }

    // The only callers pass branch-owned literals, never model or caller text.
    private static void appendRecommendation(StringBuilder out, java.util.List<String> names, String line) {
        out.append(line);
        int colon = line.indexOf(':');
        if (line.startsWith("- ") && colon > 2) names.add(line.substring(2, colon).trim());
    }

    private static java.util.Optional<ProductCatalog.Product> exactCatalogSelection(String name) {
        var matches = ProductCatalog.all().stream().filter(product -> product.name().equals(name)).toList();
        return matches.size() == 1 ? java.util.Optional.of(matches.get(0)) : java.util.Optional.empty();
    }

    private static boolean matchesArea(String normalizedArea, String target) {
        // 用户选了"全部"→ 只匹配"全部"分支
        // 用户选了具体领域→ 匹配该领域 + "全部"分支中的通用推荐
        if ("全部".equals(normalizedArea)) {
            return "全部".equals(target);
        }
        return normalizedArea.equals(target);
    }

    private static String normalizeRiskLevel(String riskLevel) {
        if (riskLevel == null) return "稳健";
        String lower = riskLevel.toLowerCase();
        if (lower.contains("激进") || lower.contains("高风险") || lower.contains("进取")
                || lower.contains("aggressive") || lower.contains("high risk") || lower.contains("high-risk")) {
            return "激进";
        }
        if (lower.contains("保守") || lower.contains("低风险")
                || lower.contains("conservative") || lower.contains("low risk") || lower.contains("low-risk")) {
            return "保守";
        }
        if (lower.contains("稳健") || lower.contains("balanced") || lower.contains("moderate") || lower.contains("steady")) {
            return "稳健";
        }
        return "稳健";
    }

}
