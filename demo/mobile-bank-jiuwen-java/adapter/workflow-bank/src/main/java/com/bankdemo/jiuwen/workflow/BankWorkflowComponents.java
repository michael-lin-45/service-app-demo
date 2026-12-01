package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.workflow.WorkflowComponent;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.context.ModelContext;
import java.math.BigDecimal;
import java.util.*;

/** Adapter-only transformations. No fabricated products, receipts or amounts; transfer uses the upstream demo tool. */
final class BankWorkflowComponents extends WorkflowComponent {
    /** 默认推荐档位；不显式指定风险时按此档展示。 */
    private static final String DEFAULT_RISK = "R2";
    private final String action;
    private final P10FixtureSeam fixture;
    private final SharedProductKnowledgeClient sharedKnowledge;
    private final ProductInterpretationModel productInterpretation;

    BankWorkflowComponents(String action) {
        this(action, null);
    }

    BankWorkflowComponents(String action, P10FixtureSeam fixture) {
        this(action, fixture, null);
    }

    BankWorkflowComponents(String action, P10FixtureSeam fixture, SharedProductKnowledgeClient sharedKnowledge) {
        this(action, fixture, sharedKnowledge, null);
    }

    BankWorkflowComponents(String action, P10FixtureSeam fixture, SharedProductKnowledgeClient sharedKnowledge,
                           ProductInterpretationModel productInterpretation) {
        this.fixture = fixture;
        this.sharedKnowledge = sharedKnowledge;
        this.productInterpretation = productInterpretation;
        if (!Set.of("validate_account", "identity", "unsupported_account", "validate_risk", "unsupported_risk",
                "normalize_products", "filter_risk", "format_products",
                "validate_product", "unsupported_product", "select_product", "interpret_product", "format_product", "extract_product_params", "ask_product_name",
                "format_balance", AccountQueryL2Workflow.FORMAT_ACTION, "validate_transfer", "unsupported_transfer", "format_transfer",
                "classify_purchase", "ask_account_question", "purchase_confirm_question",
                "validate_purchase", "unsupported_purchase", "format_purchase", "format_compare").contains(action)) {
            throw new IllegalArgumentException("WORKFLOW_ACTION_UNKNOWN");
        }
        this.action = action;
    }

    public Object invoke(Object inputs, NodeSessionApi session, ModelContext context) {
        Map<?,?> values = inputs instanceof Map<?,?> map ? map : Map.of();
        return switch (action) {
            case "validate_account" -> {
                String account = text(values.get("account"), "工资卡");
                boolean known = Set.of("工资卡", "储蓄卡", "当前账户", "默认").contains(account);
                yield Map.of("account", known ? account : "UNSUPPORTED", "classification", known ? "KNOWN" : "UNSUPPORTED");
            }
            case "validate_risk" -> {
                String risk = text(values.get("risk"), "R2").toUpperCase(Locale.ROOT);
                boolean supported = fixture == null
                        ? Set.of("R2", "R3", "稳健", "保守", "激进").contains(risk)
                        : fixture.risk().equals(risk);
                yield Map.of("risk", risk, "classification", supported ? "SUPPORTED" : "UNSUPPORTED");
            }
            case "unsupported_account" -> Map.of("code", "UNSUPPORTED_ACCOUNT", "message", "演示模式仅支持已登记的账户别名");
            case "unsupported_risk" -> Map.of("code", "UNSUPPORTED_RISK", "message", "该风险等级不在只读演示范围内");
            case "normalize_products" -> actualProducts(values.get("raw"));
            case "filter_risk" -> {
                String risk = text(values.get("risk"), "R2").toUpperCase(Locale.ROOT);
                if (fixture != null) {
                    var products = findProducts(values.get("catalog"));
                    yield Map.of("products", products.stream()
                            .filter(row -> fixture.risk().equals(risk) && ((String) row.get("risk")).compareTo(risk) <= 0).toList());
                }
                Map<?, ?> shared = findProductSource(values.get("catalog"));
                if (shared != null && "SPRING_PRODUCT_CATALOG".equals(shared.get("sourceKind"))) {
                    yield sharedProductRows(shared);
                }
                // 推荐侧按风险等级过滤，不设豁免：R3 产品（如目录里的「汇添富」）不进低风险档。
                // 产品解读走 PRODUCT_PLAN 的 select_product（按名称命中，不做风险过滤），持仓中的 R3 不受影响。
                // P10 接缝（默认关闭）：开关打开时按夹具产品清单输出（与 Spring 侧 wealthFilter 的夹具分支同口径，
                // 夹具本身就是对照预期，不再叠加风险过滤）；关闭时完全走目录过滤，输出逐字不变。
                var businessFixture = P10BusinessFixture.current();
                var rows = (businessFixture == null
                        ? BankProductCatalog.byRisk(risk).stream().map(BankWorkflowComponents::productRow)
                        : businessFixture.products().stream().map(BankWorkflowComponents::fixtureRow)).toList();
                yield Map.of("products", rows);
            }
            case "format_products" -> {
                yield formatProducts(values.get("filtered"));
            }
            case "extract_product_params" -> {
                if (productInterpretation == null) throw new IllegalStateException("PRODUCT_MODEL_NOT_CONFIGURED");
                yield productInterpretation.parameters(text(values.get("query"), ""), text(values.get("product"), ""));
            }
            case "ask_product_name" -> Map.of("errCode", 0, "data", Map.of("status", "AWAITING_USER",
                    "message", "请提供需要解读的产品名称或产品代码。", "question", "请提供需要解读的产品名称或产品代码。"));
            case "validate_product" -> {
                String product = text(values.get("product"), "");
                yield Map.of("product", product, "classification", product.isBlank() ? "UNSUPPORTED" : "SUPPORTED");
            }
            case "unsupported_product" -> Map.of("code", "PRODUCT_NOT_FOUND",
                    "message", "未找到匹配的演示产品。请提供目录中真实存在的产品名，例如「稳利宝稳健版」。");
            case "select_product" -> {
                String requested = text(values.get("product"), "");
                // B4 修复点：不再对推荐列表做精确相等匹配，改为目录归一（代码/别名/包含）。
                var found = BankProductCatalog.find(requested);
                if (found.isEmpty()) {
                    if (requested.isBlank()) {
                        yield Map.of("classification", "NOT_FOUND");
                    }
                    // 未登记产品仍须实际查询共享RAG；只有真实EMPTY才能作为无命中负控。
                    var knowledge = sharedKnowledge == null ? null
                            : sharedKnowledge.lookup(requested, text(values.get("query"), ""));
                    yield Map.of("classification", "READY", "sharedResult",
                            sharedProductResult(knowledge, requested, null));
                }
                var product = found.get();
                if (sharedKnowledge == null) {
                    yield Map.of("classification", "READY", "sharedResult", productSourceWaiting(product.name()));
                }
                var knowledge = sharedKnowledge.lookup(product.name(), text(values.get("query"), ""));
                yield Map.of("classification", "READY", "sharedResult",
                        sharedProductResult(knowledge, product.name(), product.code()));
            }
            case "interpret_product" -> {
                Object selected = values.get("selected");
                if (!(selected instanceof Map<?, ?> row) || !(row.get("sharedResult") instanceof Map<?, ?> source)) {
                    throw new IllegalStateException("PRODUCT_PROJECTION_MISSING");
                }
                if (productInterpretation == null) throw new IllegalStateException("PRODUCT_MODEL_NOT_CONFIGURED");
                var verified = new java.util.LinkedHashMap<String,Object>();
                source.forEach((key,value) -> { if(key instanceof String name) verified.put(name,value); });
                yield java.util.Map.of("classification", "READY", "sharedResult",
                        productInterpretation.explain(verified, text(values.get("query"), "")));
            }
            case "format_product" -> {
                Object selected = values.get("selected");
                if (selected instanceof Map<?, ?> result && result.get("sharedResult") instanceof Map<?, ?> shared) {
                    yield shared;
                }
                if (!(selected instanceof Map<?, ?> row) || !(row.get("product") instanceof String product)) {
                    throw new IllegalStateException("PRODUCT_PROJECTION_MISSING");
                }
                yield productSourceWaiting(product);
            }
            case "format_balance" -> formatBalance(values.get("result"));
            case AccountQueryL2Workflow.FORMAT_ACTION -> AccountQueryL2Workflow.format(values.get("result"), values.get("locale"));
            case "validate_transfer" -> {
                String recipient = text(values.get("recipient"), "");
                String rawAmount = text(values.get("amount"), "");
                BigDecimal amount = null;
                try { amount = rawAmount.isBlank() ? null : new BigDecimal(rawAmount); }
                catch (NumberFormatException invalid) { amount = null; }
                boolean supported = !recipient.isBlank() && amount != null && amount.signum() > 0;
                // execute_transfer 的 amount 在工具 schema 里声明为 number；传字符串会被 Schema 校验拦下
                // （r4 实测：上游 lambda 未执行，节点直接 WORKFLOW_TOOL_EXECUTION_FAILED）。合法金额保持 Number。
                Object amountValue = amount == null ? rawAmount : amount;
                yield Map.of("recipient", recipient, "amount", amountValue,
                        "classification", supported ? "SUPPORTED" : "UNSUPPORTED");
            }
            case "unsupported_transfer" -> Map.of("code", "UNSUPPORTED_TRANSFER", "message", "转账要素不完整或金额无效");
            case "format_transfer" -> {
                // execute_transfer 节点输出是 Core 的 {errCode, data} 信封；兼容直接返回转账体的实现。
                Object raw = values.get("result");
                Object payload = raw instanceof Map<?,?> envelope && envelope.get("data") instanceof Map<?,?> data ? data : raw;
                if (!(payload instanceof Map<?,?> transfer) || !"COMPLETED".equals(transfer.get("status")) || !(transfer.get("transferId") instanceof String id)) {
                    throw new IllegalStateException("TRANSFER_SOURCE_NOT_COMPLETED");
                }
                yield Map.of("errCode", 0, "data", Map.of("status", "COMPLETED",
                        "recipient", String.valueOf(transfer.get("recipient")),
                        "amount", String.valueOf(transfer.get("amount")),
                        "currency", String.valueOf(transfer.get("currency")),
                        "transferId", id));
            }
            case "classify_purchase" -> {
                String stage = text(values.get("stage"), "").toUpperCase(Locale.ROOT);
                yield Map.of("classification", Set.of("ASK_ACCOUNT", "CONFIRM", "SUBMIT").contains(stage)
                        ? stage : "UNSUPPORTED");
            }
            case "ask_account_question" -> Map.of("question", text(values.get("accountQuestion"), accountQuestion()));
            case "purchase_confirm_question" -> Map.of("question",
                    purchaseConfirmPrompt(values.get("product"), values.get("amount"), values.get("accountLabel")));
            case "validate_purchase" -> {
                // purchase_wealth 的 amount 在工具 schema 里是 number；这里把卡片传来的字符串转成数值再交给工具。
                String product = text(values.get("product"), "");
                String rawAmount = text(values.get("amount"), "").replace("元", "").trim();
                if (product.isBlank() || rawAmount.isBlank()) {
                    throw new IllegalStateException("PURCHASE_INPUT_INCOMPLETE");
                }
                // 账户与幂等键随 product/amount 一起进入工具调用，不再只用于回执文案。
                yield Map.of("product", product, "amount", new BigDecimal(rawAmount),
                        "account", text(values.get("account"), ""),
                        "idempotencyKey", text(values.get("idempotencyKey"), ""));
            }
            case "unsupported_purchase" -> Map.of("code", "UNSUPPORTED_PURCHASE",
                    "message", "购买要素不完整或金额无效，请重新选择产品与金额。");
            case "format_purchase" -> {
                // purchase_wealth 节点输出是 Core 的 {errCode, data} 信封；兼容直接返回购买体的实现。
                Object raw = values.get("result");
                Object payload = raw instanceof Map<?,?> envelope && envelope.get("data") instanceof Map<?,?> data ? data : raw;
                if (!(payload instanceof Map<?,?> purchase) || !"COMPLETED".equals(purchase.get("status"))
                        || !(purchase.get("purchaseId") instanceof String purchaseId)) {
                    throw new IllegalStateException("PURCHASE_SOURCE_NOT_COMPLETED");
                }
                String product = text(values.get("product"), String.valueOf(purchase.get("product")));
                String amount = text(values.get("amount"), String.valueOf(purchase.get("amount")));
                // 扣款账户以工具实际收到的执行参数为准；工具未回传时才回落到会话标签。
                String account = text(purchase.get("account"), text(values.get("accountLabel"), "当前账户"));
                String receipt = "您的理财购买申请已受理。\n\n"
                        + "产品名称：" + product + "\n"
                        + "购买金额：" + amount + " 元\n"
                        + "扣款账户：" + account + "\n"
                        + "订单编号：" + purchaseId + "\n"
                        + "订单状态：ACCEPTED";
                yield Map.of("errCode", 0, "data", Map.of("status", "COMPLETED", "product", product,
                        "amount", amount, "currency", String.valueOf(purchase.get("currency")),
                        "purchaseId", purchaseId, "simulated", true, "message", receipt));
            }
            case "format_compare" -> compareResult(text(values.get("product1"), ""), text(values.get("product2"), ""));
            default -> inputs;
        };
    }

    private static Map<String, Object> sharedProductResult(SharedProductKnowledgeClient.Knowledge knowledge,
                                                            String expectedProductName, String expectedProductCode) {
        if (knowledge == null) {
            return productSourceWaiting(expectedProductName);
        }
        Map<String, Object> safeKnowledge = knowledge.receipt(expectedProductCode);
        if (safeKnowledge != null && "ERROR".equals(safeKnowledge.get("businessOutcome"))) {
            return productSourceWaiting(expectedProductName, safeKnowledge);
        }
        boolean catalogFallback = "FALLBACK_HIT".equals(knowledge.businessOutcome())
                && "PRODUCT_CATALOG".equals(knowledge.evidenceSource());
        if (safeKnowledge == null || "UNAVAILABLE".equals(safeKnowledge.get("evidenceSource"))
                || "ERROR".equals(safeKnowledge.get("retrievalOutcome")) && !catalogFallback
                || "FALLBACK_HIT".equals(safeKnowledge.get("businessOutcome")) && !catalogFallback) {
            return productSourceWaiting(expectedProductName);
        }
        String message = "暂无有依据的产品解读。请确认产品名称或产品代码。";
        if (knowledge.hasEvidence()) {
            String citation = com.mobilebank.contract.KnowledgeEvidence.footnote(safeKnowledge, false, expectedProductCode);
            if (citation.isBlank()) {
                return productSourceWaiting(expectedProductName);
            }
            message = knowledge.evidenceText() + "\n\n" + citation;
        }
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("status", knowledge.hasEvidence() ? "COMPLETED" : "NO_DATA");
        data.put("product", expectedProductName); data.put("sourceTool", "shared_product_knowledge");
        data.put("ragEvidence", safeKnowledge);
        if (knowledge.hasEvidence() && knowledge.references().size() == 1) {
            data.put("catalogFields", ProductInterpretationPresentation.fields(knowledge.evidenceText(),
                    knowledge.references().get(0).productCode()));
            if (knowledge.purchaseCapability() != null) {
                data.put("purchaseCapability", knowledge.purchaseCapability().name());
            }
        }
        data.put("message", message);
        return Map.of("errCode", 0, "data", data);
    }

    private static Map<String, Object> productSourceWaiting(String productName) {
        return productSourceWaiting(productName, null);
    }

    private static Map<String, Object> productSourceWaiting(String productName, Map<String, Object> evidence) {
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("status", "WAITING_SOURCE");
        if (productName != null && !productName.isBlank()) data.put("product", productName);
        data.put("sourceTool", "shared_product_knowledge");
        if (evidence != null) data.put("ragEvidence", evidence);
        data.put("message", "暂无可核验的产品资料来源，暂不提供产品解读。");
        return Map.of("errCode", 0, "data", data);
    }

    /**
     * 购买前产品解析结果：状态用 {@link BankProductCatalog.PurchaseStatus} 词表，
     * 附规范名、稳定代码、起购金额、可选候选与可读终态文案。
     */
    record PurchaseResolution(BankProductCatalog.PurchaseStatus status, String product, String code,
            BigDecimal minAmount, List<String> choices, String message) {
        boolean purchasable() {
            return status == BankProductCatalog.PurchaseStatus.PURCHASABLE;
        }
    }

    /**
     * 购买受理前解析产品，和推荐同源：P10 接缝开启时以夹具为真源，关闭时走目录。
     *
     * <p>命名归一顺序：稳定产品代码优先（前端按钮携带的结构化身份），代码缺失或未命中时
     * 才回退名称解析；名称命中多只候选时返回 {@code NEED_CHOICE}，不静默挑一只。</p>
     */
    static PurchaseResolution resolvePurchase(String rawProduct) {
        return resolvePurchase(rawProduct, null);
    }

    static PurchaseResolution resolvePurchase(String rawProduct, String rawCode) {
        String raw = rawProduct == null ? "" : rawProduct.trim();
        String code = rawCode == null ? "" : rawCode.trim();
        var fixture = P10BusinessFixture.current();
        if (fixture != null) {
            return resolveFixturePurchase(fixture, raw, code);
        }
        if (!code.isEmpty()) {
            var byCode = BankProductCatalog.byCode(code);
            if (byCode.isEmpty()) {
                return new PurchaseResolution(BankProductCatalog.PurchaseStatus.NOT_FOUND, code, "",
                        BigDecimal.ZERO, List.of(), purchaseUnknownCodeMessage(code));
            }
            return capabilityResolution(byCode.get());
        }
        var candidates = BankProductCatalog.findCandidates(raw);
        if (candidates.isEmpty()) {
            return new PurchaseResolution(BankProductCatalog.PurchaseStatus.NOT_FOUND, raw, "",
                    BigDecimal.ZERO, List.of(), purchaseNotFoundMessage(raw));
        }
        if (candidates.size() > 1) {
            var names = candidates.stream().map(BankProductCatalog.Product::name).toList();
            return new PurchaseResolution(BankProductCatalog.PurchaseStatus.NEED_CHOICE, raw, "",
                    BigDecimal.ZERO, names, purchaseAmbiguousNameMessage(raw, names));
        }
        return capabilityResolution(candidates.get(0));
    }

    /** 夹具轮次：代码命中即用代码；代码缺失才回退名称。夹具未声明能力，演示购买按可在线购买处理。 */
    private static PurchaseResolution resolveFixturePurchase(P10BusinessFixture fixture, String raw, String code) {
        P10BusinessFixture.Product product = null;
        if (!code.isEmpty()) {
            // 代码已给出但夹具里不存在：按未找到返回，不静默回退名称，避免身份歧义。
            product = matchFixtureProduct(fixture, code);
        } else {
            product = matchFixtureProduct(fixture, raw);
        }
        if (product != null) {
            return new PurchaseResolution(BankProductCatalog.PurchaseStatus.PURCHASABLE, product.name(),
                    product.id(), product.minAmount(), List.of(), "");
        }
        String missing = code.isEmpty() ? raw : code;
        return new PurchaseResolution(BankProductCatalog.PurchaseStatus.NOT_FOUND, missing, "",
                BigDecimal.ZERO, List.of(), purchaseNotFoundMessage(missing));
    }

    /** 目录命中后按能力给出状态与文案；能力判定见 {@link BankProductCatalog#capabilityOf}。 */
    private static PurchaseResolution capabilityResolution(BankProductCatalog.Product product) {
        var capability = BankProductCatalog.capabilityOf(product);
        BigDecimal minAmount = BankProductCatalog.minAmountOf(product);
        String message = switch (capability) {
            case PURCHASABLE -> "";
            case DISPLAY_ONLY -> purchaseDisplayOnlyMessage(product);
            case OFF_SALE -> purchaseOffSaleMessage(product);
            case NOT_SUPPORTED_ONLINE -> purchaseNotSupportedOnlineMessage(product);
            case NEED_CHOICE -> purchaseNeedChoiceMessage(product,
                    BankProductCatalog.choicesFor(product).stream().map(BankProductCatalog.Product::name).toList());
            default -> purchaseNotFoundMessage(product.name());
        };
        var choices = capability == BankProductCatalog.PurchaseStatus.NEED_CHOICE
                ? BankProductCatalog.choicesFor(product).stream().map(BankProductCatalog.Product::name).toList()
                : List.<String>of();
        return new PurchaseResolution(capability, product.name(), product.code(), minAmount, choices, message);
    }

    /** 金额复核：可购买产品再按起购价收敛为 {@code BELOW_MIN}；其他状态原样返回。 */
    static PurchaseResolution applyAmount(PurchaseResolution resolution, String rawAmount) {
        if (resolution == null || !resolution.purchasable()) {
            return resolution;
        }
        BigDecimal amount;
        try {
            amount = rawAmount == null ? null : new BigDecimal(rawAmount.trim());
        } catch (NumberFormatException invalid) {
            amount = null;
        }
        if (amount != null && resolution.minAmount().signum() > 0
                && amount.compareTo(resolution.minAmount()) < 0) {
            return new PurchaseResolution(BankProductCatalog.PurchaseStatus.BELOW_MIN, resolution.product(),
                    resolution.code(), resolution.minAmount(), List.of(),
                    purchaseBelowMinMessage(resolution.product(), rawAmount, resolution.minAmount()));
        }
        return resolution;
    }

    static String purchaseBelowMinMessage(String product, String amount, BigDecimal minAmount) {
        return "金额验证失败：购买金额 " + amount + " 元低于「" + product + "」的起购金额（"
                + minAmount.stripTrailingZeros().toPlainString() + " 元），请重新输入购买金额。";
    }

    private static String purchaseNotFoundMessage(String raw) {
        return "未找到匹配的基金「" + raw + "」，请确认基金名称或代码后重试。";
    }

    private static String purchaseUnknownCodeMessage(String code) {
        return "未找到匹配的产品代码「" + code + "」，请确认后重试，或改用产品名称。";
    }

    private static String purchaseDisplayOnlyMessage(BankProductCatalog.Product product) {
        return "「" + product.name() + "」（" + product.code() + "）属于仅展示类产品（"
                + product.type() + "），可用于推荐与对比，不支持在线购买。";
    }

    private static String purchaseOffSaleMessage(BankProductCatalog.Product product) {
        return product.name() + "（" + product.code() + "）当前状态为「暂停申购」，暂不支持购买。"
                + "您可以选择其他基金产品，或稍后再试。";
    }

    private static String purchaseNotSupportedOnlineMessage(BankProductCatalog.Product product) {
        return "「" + product.name() + "」（" + product.code() + "）为私募类产品，需完成合格投资者线下核验，"
                + "暂不支持在线购买。";
    }

    private static String purchaseNeedChoiceMessage(BankProductCatalog.Product product, List<String> choices) {
        return "「" + product.name() + "」为展示款，对应多只可申购产品：" + String.join("、", choices)
                + "。请选择具体产品（名称或代码）后再购买。";
    }

    private static String purchaseAmbiguousNameMessage(String raw, List<String> names) {
        return "「" + raw + "」匹配到多只产品：" + String.join("、", names)
                + "。请补充更具体的产品名称或代码后再购买。";
    }

    /** 夹具产品按规范名/id/唯一包含匹配；多候选时不猜。 */
    private static P10BusinessFixture.Product matchFixtureProduct(P10BusinessFixture fixture, String raw) {
        String key = BankProductCatalog.norm(raw);
        if (key.isEmpty()) {
            return null;
        }
        for (var product : fixture.products()) {
            if (key.equals(BankProductCatalog.norm(product.name())) || key.equals(BankProductCatalog.norm(product.id()))) {
                return product;
            }
        }
        P10BusinessFixture.Product contains = null;
        for (var product : fixture.products()) {
            String name = BankProductCatalog.norm(product.name());
            if (!name.isEmpty() && (name.contains(key) || key.contains(name))) {
                if (contains != null) {
                    return null;
                }
                contains = product;
            }
        }
        return contains;
    }

    /** 产品对比：输出形态与 Spring AI 侧 {@code portfolioCompare} 的六维表一致。 */
    private static Map<String, Object> compareResult(String raw1, String raw2) {
        var facts1 = compareFacts(raw1);
        var facts2 = compareFacts(raw2);
        if (facts1 == null || facts2 == null) {
            String missing = facts1 == null ? raw1 : raw2;
            return Map.of("errCode", 0, "data", Map.of("status", "NOT_FOUND", "message",
                    "未找到匹配的产品「" + missing + "」，请确认产品名称后重试。可选产品例如「稳利宝」「汇添富」。"));
        }
        String name1 = facts1.name();
        String name2 = facts2.name();
        StringBuilder table = new StringBuilder();
        table.append("产品对比：").append(name1).append(" vs ").append(name2).append("\n\n");
        table.append("| 维度 | ").append(name1).append(" | ").append(name2).append(" |\n");
        table.append("|------|------|------|\n");
        table.append("| 风险等级 | ").append(facts1.risk()).append(" | ").append(facts2.risk()).append(" |\n");
        table.append("| 年化收益 | ").append(facts1.yield()).append(" | ").append(facts2.yield()).append(" |\n");
        table.append("| 投资期限 | ").append(facts1.term()).append(" | ").append(facts2.term()).append(" |\n");
        table.append("| 手续费 | ").append(facts1.fee()).append(" | ").append(facts2.fee()).append(" |\n");
        table.append("| 起投金额 | ").append(facts1.minInvest()).append(" | ").append(facts2.minInvest()).append(" |\n");
        table.append("| 底层资产 | ").append(facts1.assets()).append(" | ").append(facts2.assets()).append(" |\n");
        table.append("\n对比结论：");
        if (!facts1.risk().equals(facts2.risk())) {
            table.append(name1).append("风险").append(facts1.risk()).append("，")
                    .append(name2).append("风险").append(facts2.risk()).append("；");
        }
        table.append("请根据您的风险偏好选择。");
        return Map.of("errCode", 0, "data", Map.of("status", "COMPLETED", "product1", name1,
                "product2", name2, "message", table.toString()));
    }

    private record CompareFacts(String name, String risk, String yield, String term, String fee,
            String minInvest, String assets) {
    }

    /**
     * 对比取值与推荐同源：接缝开启时取夹具，关闭时取目录；夹具未提供的维度如实标注。
     *
     * <p>与购买同一归一口径：稳定代码优先命中，代码缺失或未命中才回退名称解析。</p>
     */
    private static CompareFacts compareFacts(String raw) {
        var fixture = P10BusinessFixture.current();
        if (fixture != null) {
            var product = matchFixtureProduct(fixture, raw);
            if (product == null) {
                return null;
            }
            return new CompareFacts(product.name(), product.risk(),
                    // 收益口径与渲染同一规则：有年化 → 年化X%；db-truth 真目录 → 净值X
                    product.annualRatePct() != null
                            ? product.annualRatePct().setScale(2, java.math.RoundingMode.HALF_UP).toPlainString() + "%"
                            : "净值" + product.nav().toPlainString(),
                    "—", "—", product.minAmount().stripTrailingZeros().toPlainString() + " 元", "—（夹具未提供）");
        }
        var product = BankProductCatalog.byCode(raw)
                .or(() -> BankProductCatalog.find(raw));
        return product
                .map(found -> new CompareFacts(found.name(), found.riskLevel(), found.yieldText(), found.term(),
                        found.fee(), found.minInvest(), found.assets()))
                .orElse(null);
    }

    /** 演示扣款账户目录：与 Spring 演示夹具同形的 label（尾号 + 卡类型），供账户追问卡渲染。 */
    private static final List<Map<String, String>> DEMO_ACCOUNTS = List.of(
            Map.of("accountId", "ACC_SHEN_01", "last4", "1234", "type", "储蓄卡", "label", "尾号****1234 储蓄卡"),
            Map.of("accountId", "ACC_SHEN_02", "last4", "5678", "type", "理财户", "label", "尾号****5678 理财户"));

    /** 账户归属兜底：提交前确认所选账户确实来自本次会话的演示账户目录。 */
    static boolean knownAccountLabel(String label) {
        if (label == null || label.isBlank()) {
            return false;
        }
        for (var account : DEMO_ACCOUNTS) {
            if (account.get("label").equals(label)) {
                return true;
            }
        }
        return false;
    }

    /** 账户尾号（复述一致性比对用）；label 里没有四位尾号时返回 null。 */
    static String accountLast4(String label) {
        if (label == null) {
            return null;
        }
        var matcher = java.util.regex.Pattern.compile("(\\d{4})").matcher(label);
        return matcher.find() ? matcher.group(1) : null;
    }

    /** 与 Spring matchAccountFromList 同序：last4 → 序号 → label 前缀 → 卡类型；显式给出未登记尾号/账号时拒绝兜底。 */
    static Map<String, String> matchAccount(String input) {
        if (input == null || input.isBlank()) {
            return null;
        }
        String text = input.trim();
        for (var account : DEMO_ACCOUNTS) {
            if (java.util.regex.Pattern.compile("(?<!\\d)" + java.util.regex.Pattern.quote(account.get("last4")) + "(?!\\d)")
                    .matcher(text).find()) {
                return account;
            }
        }
        try {
            int index = Integer.parseInt(text) - 1;
            if (index >= 0 && index < DEMO_ACCOUNTS.size()) {
                return DEMO_ACCOUNTS.get(index);
            }
        } catch (NumberFormatException ignored) { }
        // 若用户显式指定了未登记的 4 位尾号、账户 ID 或信用卡，禁止静默回落到演示账户。
        if (java.util.regex.Pattern.compile("(?<!\\d)\\d{4}(?!\\d)|ACC_[A-Z0-9_-]+", java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(text).find() || text.contains("信用卡")) {
            return null;
        }
        for (var account : DEMO_ACCOUNTS) {
            String label = account.get("label");
            if (text.contains(label.substring(0, Math.min(4, label.length())))) {
                return account;
            }
        }
        for (var account : DEMO_ACCOUNTS) {
            if (text.contains(account.get("type"))) {
                return account;
            }
        }
        return null;
    }

    /** 账户追问文案：前端 buildQuestionCards 依赖「编号 + label」形状与「账户」信号词。 */
    private static String accountQuestion() {
        StringBuilder text = new StringBuilder("请选择扣款账户：\n");
        for (int i = 0; i < DEMO_ACCOUNTS.size(); i++) {
            text.append(i + 1).append(". ").append(DEMO_ACCOUNTS.get(i).get("label")).append("\n");
        }
        return text.toString().stripTrailing();
    }

    /** 复述确认文案：提示文本由后端拼，前端 parseConfirmation 依赖三个键值行。 */
    private static String purchaseConfirmPrompt(Object product, Object amount, Object accountLabel) {
        return "请确认以下交易信息：\n\n"
                + "**产品名称**: " + String.valueOf(product) + "\n"
                + "**购买金额**: " + String.valueOf(amount) + " 元\n"
                + "**扣款账户**: " + String.valueOf(accountLabel) + "\n\n"
                + "请完整复述产品名称、购买金额和扣款账户尾号以完成确认。";
    }

    private static Object formatBalance(Object raw) {
        if (!(raw instanceof Map<?, ?> envelope)) {
            return raw;
        }
        Map<?, ?> data = "0".equals(String.valueOf(envelope.get("errCode")))
                && envelope.get("data") instanceof Map<?, ?> wrapped ? wrapped : envelope;
        String status = text(data.get("status"), "FAILED");
        if ("FAILED".equals(status) || "NOT_EVALUABLE".equals(status)) {
            return balanceFailure(data, null);
        }
        String label = text(data.get("account"), null);
        String balance = text(data.get("balance"), null);
        String currency = text(data.get("currency"), null);
        if (!"COMPLETED".equals(status) || label == null || balance == null || currency == null) {
            return balanceFailure(data, BankWorkflowBalanceTool.CODE_INVALID_RESULT);
        }
        var formatted = new LinkedHashMap<String, Object>(Map.of("status", status,
                "sourceTool", BankWorkflowBalanceTool.SOURCE_TOOL, "account", label, "balance", balance, "currency", currency));
        try {
            var facts = new AccountTruthProvider.AccountFacts(
                    text(data.get("customerId"), AccountTruthProvider.customerId()),
                    text(data.get("accountId"), "UNKNOWN"), label, new BigDecimal(balance), currency, null, List.of(), null);
            formatted.put("message", accountOverview(facts));
        } catch (NumberFormatException invalid) {
            return balanceFailure(data, BankWorkflowBalanceTool.CODE_INVALID_RESULT);
        }
        String total = text(data.get("totalBalance"), null);
        if (total != null) {
            formatted.put("totalBalance", total);
        }
        return Map.of("errCode", 0, "data", Map.copyOf(formatted));
    }

    private static String text(Object value, String fallback) {
        return value instanceof String string && !string.isBlank() ? string : fallback;
    }

    /**
     * 推荐行：前端产品卡按 `名称: 年化收益X%, 风险标签, 期限` 解析；
     * 另带稳定产品代码与购买能力标注，「买入」入口按 {@code buyEnabled} 显示。
     */
    private static Map<String,Object> productRow(BankProductCatalog.Product product) {
        var capability = BankProductCatalog.capabilityOf(product);
        return Map.of("product", product.name(), "code", product.code(), "risk", product.riskLevel(),
                "annualRate", product.yieldText(), "riskLabel", product.riskLabel(),
                "term", product.term(), "type", product.type(),
                "purchaseCapability", capability.name(),
                "purchaseCapabilityLabel", capability.label(),
                "buyEnabled", capability == BankProductCatalog.PurchaseStatus.PURCHASABLE);
    }

    /** 产品解读富文本：≥3 个规格字段（风险等级/年化收益率/期限/起购金额/费率/底层资产）。 */
    private static String productInterpretation(Map<?, ?> row) {
        String product = String.valueOf(row.get("product"));
        StringBuilder text = new StringBuilder("【").append(product).append(" 产品解读】\n");
        text.append("- 产品代码: ").append(row.get("code")).append("\n");
        text.append("- 产品类型: ").append(row.get("type")).append("（").append(row.get("focus")).append("方向）\n");
        text.append("- 风险等级: ").append(row.get("risk")).append("(").append(row.get("riskLabel")).append(")\n");
        text.append("- 年化收益率: ").append(row.get("annualRate")).append("\n");
        text.append("- 投资期限: ").append(row.get("term")).append("\n");
        text.append("- 起购金额: ").append(row.get("minInvest")).append("\n");
        text.append("- 申购费率: ").append(row.get("fee")).append("\n");
        text.append("- 底层资产: ").append(row.get("assets")).append("\n");
        text.append("- 适合人群: ").append(suitableInvestor(row.get("risk"), row.get("term")));
        text.append("\n温馨提示: 以上信息仅供参考,具体以产品说明书为准。");
        return text.toString();
    }

    private static String suitableInvestor(Object risk, Object term) {
        String appetite = switch (String.valueOf(risk)) {
            case "R1" -> "追求本金安全、流动性好的保守型投资者";
            case "R2" -> "追求稳健收益、能承受极小波动的投资者";
            case "R3" -> "能承受一定净值波动、追求中等收益的投资者";
            case "R4" -> "风险承受能力较强、追求较高收益的投资者";
            default -> "风险承受能力强、追求高收益的进取型投资者";
        };
        String termText = String.valueOf(term);
        if (termText.contains("灵活")) {
            return appetite + "，且对资金灵活性要求较高";
        }
        if (termText.contains("锁定")) {
            return appetite + "，可接受" + termText.replace("锁定", "") + "的资金占用";
        }
        return appetite;
    }

    /**
     * 推荐行（P10 接缝）：夹具只给 id/name/currency/minAmount/annualRatePct/risk，缺失的规格留空不下猜。
     *
     * <p>夹具未声明购买能力：Jiuwen 演示购买工具确实受理夹具产品，故按可在线购买标注；
     * 夹具 schema 增补能力字段前，这条口径记在跟踪文档“待对方契约落地”。</p>
     */
    static Map<String,Object> fixtureRow(P10BusinessFixture.Product product) {
        // 收益口径与 legacy 同一规则：有年化输出 annualRate，db-truth 真目录无年化列输出 nav
        String yieldKey = product.annualRatePct() != null ? "annualRate" : "nav";
        String yieldValue = product.annualRatePct() != null
                ? product.annualRatePct().toPlainString() + "%"
                : product.nav().toPlainString();
        return Map.ofEntries(
                Map.entry("product", product.name()), Map.entry("code", product.id()),
                Map.entry("risk", product.risk()),
                Map.entry(yieldKey, yieldValue),
                Map.entry("riskLabel", riskLabel(product.risk())), Map.entry("term", ""),
                Map.entry("type", ""),
                // 双栈展示一致性（2026-11-10）：夹具行同样透出 id/起购/币种，与 legacy 行格式对齐
                Map.entry("id", product.id()),
                Map.entry("minAmount", product.minAmount().toPlainString()),
                Map.entry("currency", product.currency()),
                Map.entry("purchaseCapability", BankProductCatalog.PurchaseStatus.PURCHASABLE.name()),
                Map.entry("purchaseCapabilityLabel", BankProductCatalog.PurchaseStatus.PURCHASABLE.label()),
                Map.entry("buyEnabled", true));
    }

    private static String riskLabel(String risk) {
        return switch (risk) {
            case "R1" -> "低风险";
            case "R2" -> "中低风险";
            case "R3" -> "中风险";
            case "R4", "R5" -> "高风险";
            default -> risk;
        };
    }

    /**
     * 余额业务失败投影：把工具侧错误码与可读引导原样带到业务结果，状态显式 FAILED，
     * 不因为工具技术执行成功就记成 COMPLETED。
     */
    private static Map<String,Object> balanceFailure(Map<?,?> balance, String forcedCode) {
        String code = forcedCode != null
                ? forcedCode
                : text(balance.get("errorCode"), AccountTruthProvider.CODE_SOURCE_UNAVAILABLE);
        String message = forcedCode == null
                ? text(balance.get("message"), "账户数据源不可用，暂时无法查询余额，请稍后重试")
                : "账户查询结果不完整，暂时无法展示余额，请稍后重试";
        var data = new LinkedHashMap<String, Object>();
        String sourceStatus = text(balance.get("status"), "UNKNOWN");
        data.put("status", forcedCode == null && "NOT_EVALUABLE".equals(sourceStatus)
                ? "NOT_EVALUABLE" : "FAILED");
        data.put("errorCode", code);
        data.put("message", message);
        data.put("sourceTool", BankWorkflowBalanceTool.SOURCE_TOOL);
        data.put("sourceStatus", sourceStatus);
        if (balance.get("detail") instanceof String detail && !detail.isBlank()) {
            data.put("detail", detail);
        }
        return Map.of("errCode", 0, "data", data);
    }

    /**
     * 账户综合信息富文本。金额只来自 query_balance 这一次工具返回（其取数为 DB 真源 {@code customer_account}），
     * 代码里不保留任何金额常量。
     *
     * <p>按现行口径：总资产暂不展示（待持仓表建好后再接）；冻结金额与持仓是两个独立语义字段，
     * 该库目前只有可用余额一列，两者为空就不渲染、也不补占位常量。</p>
     */
    private static String accountOverview(AccountTruthProvider.AccountFacts facts) {
        StringBuilder text = new StringBuilder("您的账户综合信息：\n\n【账户余额】\n");
        text.append("- 账户：").append(facts.label()).append("\n");
        text.append("- 可用余额：").append(money(facts.availableBalance())).append("元\n");
        text.append("- 币种：").append(facts.currency());
        if (facts.frozenAmount() != null) {
            text.append("\n- 冻结金额：").append(money(facts.frozenAmount())).append("元");
        }
        if (!facts.holdings().isEmpty()) {
            text.append("\n\n【持仓明细】");
            for (AccountTruthProvider.Holding holding : facts.holdings()) {
                text.append("\n- ").append(holding.name()).append("：").append(money(holding.amount())).append("元");
            }
        }
        return text.toString();
    }

    private static String money(BigDecimal amount) {
        return amount.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
    }

    private Map<String,Object> actualProducts(Object raw) {
        Map<?,?> result = unwrapRecommendationToolResult(raw);
        if (result == null || !"0".equals(String.valueOf(result.get("errCode")))
                || !(result.get("data") instanceof Map<?,?> data)
                || !(data.get("recommendations") instanceof List<?> products)) {
            return sharedProductUnavailable("INVALID_RESPONSE");
        }
        if (fixture != null) {
            if (!"COMPLETED".equals(data.get("status"))) {
                throw new IllegalStateException("P10_SEAM_TOOL_RESULT_MISMATCH");
            }
            return Map.of("products", verifyFixtureProducts(products));
        }
        String sourceStatus = text(data.get("status"), "UNAVAILABLE");
        if ("UNAVAILABLE".equals(sourceStatus)) {
            return sharedProductUnavailable(text(data.get("errorCode"), "SHARED_PRODUCT_SOURCE_UNAVAILABLE"));
        }
        if ("EMPTY".equals(sourceStatus)) {
            if (!products.isEmpty()) return sharedProductUnavailable("INVALID_RESPONSE");
            return sharedProductState(List.of(), "EMPTY", data, null);
        }
        if (!"COMPLETED".equals(sourceStatus) || products.isEmpty()) {
            return sharedProductUnavailable("INVALID_RESPONSE");
        }
        var normalized = new ArrayList<Map<String,Object>>();
        for (Object product : products) {
            if (!(product instanceof Map<?,?> row) || !(row.get("code") instanceof String code) || code.isBlank()
                    || !(row.get("name") instanceof String name) || name.isBlank()) {
                return sharedProductUnavailable("INVALID_RESPONSE");
            }
            var copy = new LinkedHashMap<String,Object>();
            for (String key : List.of("code", "name", "riskLevel", "riskLabel", "yieldText", "term",
                    "minInvest", "fee", "assets", "purchaseCapability")) {
                Object value = row.get(key);
                if (value == null) continue;
                if (!(value instanceof String text) || text.isBlank()) return sharedProductUnavailable("INVALID_RESPONSE");
                copy.put(key, text);
            }
            if (row.get("buyEnabled") instanceof Boolean enabled) copy.put("buyEnabled", enabled);
            copy.put("product", name);
            if (row.get("riskLevel") instanceof String risk) copy.put("risk", risk);
            if (row.get("yieldText") instanceof String yieldText) copy.put("annualRate", yieldText);
            normalized.add(Map.copyOf(copy));
        }
        return sharedProductState(normalized, "COMPLETED", data, null);
    }

    private static Map<?,?> unwrapRecommendationToolResult(Object raw) {
        if (!(raw instanceof Map<?,?> envelope)) return null;
        if ("0".equals(String.valueOf(envelope.get("errCode")))
                && envelope.get("data") instanceof Map<?,?> functionResult
                && functionResult.containsKey("errCode") && functionResult.containsKey("data")) {
            return functionResult;
        }
        return envelope;
    }

    private static Map<String,Object> sharedProductUnavailable(String errorCode) {
        return sharedProductState(List.of(), "UNAVAILABLE", Map.of(), errorCode);
    }

    private static Map<String,Object> sharedProductState(List<Map<String,Object>> products, String status,
                                                          Map<?,?> source, String errorCode) {
        Map<String,Object> result = new LinkedHashMap<>();
        result.put("products", List.copyOf(products));
        result.put("sourceKind", "SPRING_PRODUCT_CATALOG");
        result.put("sourceStatus", status);
        copyString(source, result, "source");
        copyString(source, result, "catalogVersion");
        if (errorCode != null && !errorCode.isBlank()) result.put("errorCode", errorCode);
        return Map.copyOf(result);
    }

    private static Map<String,Object> sharedProductRows(Map<?,?> source) {
        Map<String,Object> result = new LinkedHashMap<>();
        result.put("products", findProducts(source));
        for (String key : List.of("sourceKind", "sourceStatus", "source", "catalogVersion", "errorCode")) {
            Object value = source.get(key);
            if (value instanceof String text && !text.isBlank()) result.put(key, text);
        }
        return Map.copyOf(result);
    }

    private static Map<String,Object> formatProducts(Object value) {
        List<Map<String,Object>> products = findProducts(value);
        Map<?,?> source = findProductSource(value);
        String sourceStatus = source == null ? (products.isEmpty() ? "EMPTY" : "COMPLETED")
                : text(source.get("sourceStatus"), "UNAVAILABLE");
        String status = switch (sourceStatus) {
            case "COMPLETED" -> products.isEmpty() ? "EMPTY" : "COMPLETED";
            case "EMPTY" -> "EMPTY";
            default -> "WAITING_SOURCE";
        };
        String message = switch (status) {
            case "COMPLETED" -> "理财产品推荐已生成。";
            case "EMPTY" -> "没有符合条件的理财产品。";
            default -> "共享理财产品来源当前不可用，暂不提供推荐。";
        };
        Map<String,Object> data = new LinkedHashMap<>();
        data.put("status", status);
        data.put("recommendations", products);
        data.put("message", message);
        if (source != null) {
            for (String key : List.of("sourceStatus", "source", "catalogVersion", "errorCode")) {
                Object sourceValue = source.get(key);
                if (sourceValue instanceof String text && !text.isBlank()) data.put(key, text);
            }
        }
        return Map.of("errCode", 0, "data", Map.copyOf(data));
    }

    private static Map<?,?> findProductSource(Object value) {
        if (value instanceof Map<?,?> map) {
            if (map.get("products") instanceof List<?> && map.containsKey("sourceStatus")) return map;
            if (map.get("result") != null) return findProductSource(map.get("result"));
            if (map.get("filtered") != null) return findProductSource(map.get("filtered"));
            if (map.get("catalog") != null) return findProductSource(map.get("catalog"));
        }
        return null;
    }

    private static void copyString(Map<?,?> source, Map<String,Object> target, String key) {
        Object value = source.get(key);
        if (value instanceof String text && !text.isBlank()) target.put(key, text);
    }

    private List<Map<String, Object>> verifyFixtureProducts(List<?> products) {
        var verified = new ArrayList<Map<String, Object>>();
        for (Object product : products) {
            if (!(product instanceof Map<?, ?> row)) {
                throw new IllegalStateException("P10_SEAM_TOOL_RESULT_MISMATCH");
            }
            var fields = new LinkedHashMap<String, Object>();
            for (String key : List.of("product", "risk", "minAmount", "currency", "nav", "annualRate")) {
                if (row.get(key) instanceof String value) fields.put(key, value);
            }
            if (row.get("id") instanceof String id) fields.put("code", id);
            verified.add(Map.copyOf(fields));
        }
        if (!fixture.products().equals(verified)) {
            throw new IllegalStateException("P10_SEAM_TOOL_RESULT_MISMATCH");
        }
        return List.copyOf(verified);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String,Object>> findProducts(Object value) {
        if (value instanceof Map<?,?> map) {
            if (map.get("products") instanceof List<?> products) return (List<Map<String,Object>>) products;
            if (map.get("result") != null) return findProducts(map.get("result"));
            if (map.get("filtered") != null) return findProducts(map.get("filtered"));
        }
        throw new IllegalStateException("PRODUCT_PROJECTION_MISSING");
    }
}
