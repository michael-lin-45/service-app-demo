package com.bankdemo.jiuwen.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * P10 接缝的 adapter 侧只读实现（默认关闭）。
 *
 * <p>为什么 adapter 需要自己读：P10 契约里的 {@code P10FixtureDataset} 只装在上游
 * {@code bank-demo-common} 源码里，本工作树依赖的 {@code 0.1.2} jar 早于该接缝，jar 内没有这个类。
 * workflow-bank 的 agent 模式真正执行的是 {@link BankWorkflowPlans} 编译出的 Core 图，
 * 显示值来自 {@link BankWorkflowComponents}（余额 {@code 328650.00 / 78650.00}、推荐目录），
 * 而不是上游 {@code BankTools} 的硬编码，所以开关必须接在 adapter 这条真实执行路径上。
 *
 * <p>语义与上游/Spring 侧读取器保持同一套：开关 {@code p10.fixture.enabled}
 * （环境变量 {@code P10_FIXTURE_ENABLED}）默认关闭，关闭时 {@link #current()} 返回 {@code null}，
 * 两个使用点（{@link BankWorkflowComponents} 的 {@code format_balance} / {@code filter_risk}）
 * 输出与改动前逐字一致；打开时只读 {@code dataset.json}，不写回、不刷状态、不跨请求缓存。
 * 数据集必须位于 {@code <工作目录>/tmp/test} 内（或用 {@code p10.fixture.root} 显式指定且仍以
 * {@code tmp/test} 结尾），越界直接抛 {@code P10_SEAM_OUTSIDE_TMP_TEST}；配置缺失或文件损坏同样抛异常，
 * 不静默回退，避免把「未装载」误读成「已装载」。
 */
final class P10BusinessFixture {

    /** 开关属性名/环境变量名。 */
    static final String ENABLED_PROPERTY = "p10.fixture.enabled";
    static final String ENABLED_ENV = "P10_FIXTURE_ENABLED";
    /** 数据集路径属性名/环境变量名（Spring 宽松绑定名一并接受）。 */
    static final String DATASET_PROPERTY = "p10.fixture.dataset-path";
    static final String DATASET_ENV = "P10_FIXTURE_DATASET";
    static final String DATASET_PATH_ENV = "P10_FIXTURE_DATASET_PATH";
    /** 真源数据集环境变量名（OFF 态 SSOT 装载，2026-11-10 裁决2）。 */
    static final String TRUTH_DATASET_ENV = "P10_TRUTH_DATASET";
    /** 允许根目录显式覆盖（仍必须指向 tmp/test）。 */
    static final String ROOT_PROPERTY = "p10.fixture.root";
    static final String ROOT_ENV = "P10_FIXTURE_ROOT";
    /** 数据目录白名单（相对工作目录）。 */
    static final String ALLOWED_ROOT = "tmp/test";

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * 产品项；字段与 dataset.json 的 {@code records.products[]} 一一对应。
     * {@code annualRatePct} 与 {@code nav} 二者至多一个非空：夹具数据集提供年化，
     * db-truth 数据集（真目录无年化列）提供单位净值。
     */
    record Product(String id, String name, String currency, BigDecimal minAmount,
                   BigDecimal annualRatePct, BigDecimal nav, String risk) { }

    private final String sourcePath;
    private final BigDecimal balance;
    private final BigDecimal availableBalance;
    private final List<Product> products;
    /** 夹具 risk.level（records.risk.level）；夹具未提供时为 null。 */
    private final String riskLevel;

    private P10BusinessFixture(String sourcePath, BigDecimal balance, BigDecimal availableBalance,
            List<Product> products, String riskLevel) {
        this.sourcePath = sourcePath;
        this.balance = balance;
        this.availableBalance = availableBalance;
        this.products = products;
        this.riskLevel = riskLevel;
    }

    /**
     * 从系统属性或环境变量读取开关与路径；每次调用读一次文件，不做进程内缓存。
     *
     * @return 关闭时 {@code null}；打开时已加载的数据集
     */
    static P10BusinessFixture current() {
        if (!"true".equalsIgnoreCase(
                firstNonBlank(System.getProperty(ENABLED_PROPERTY), System.getenv(ENABLED_ENV)))) {
            // OFF 态真源装载（裁决2）：夹具关闭时接受 P10_TRUTH_DATASET 装载同一 db-truth 数据集
            String truthPath = System.getenv(TRUTH_DATASET_ENV);
            if (truthPath == null || truthPath.isBlank()) {
                return null;
            }
            return read(truthPath);
        }
        return read(firstNonBlank(System.getProperty(DATASET_PROPERTY),
                firstNonBlank(System.getenv(DATASET_ENV), System.getenv(DATASET_PATH_ENV))));
    }

    /** @return 本次读取的数据集文件绝对路径 */
    String sourcePath() {
        return sourcePath;
    }

    /** @return 夹具 account.balance */
    BigDecimal balance() {
        return balance;
    }

    /** @return 夹具 account.availableBalance */
    BigDecimal availableBalance() {
        return availableBalance;
    }

    /** @return 夹具 products，顺序与夹具一致 */
    List<Product> products() {
        return products;
    }

    /** @return 夹具 risk.level（records.risk.level）；夹具未提供时为 null */
    String riskLevel() {
        return riskLevel;
    }

    private static P10BusinessFixture read(String datasetPath) {
        Path path = resolveAllowed(datasetPath);
        JsonNode root;
        try {
            root = JSON.readTree(Files.readAllBytes(path));
        } catch (IOException unreadable) {
            throw new IllegalStateException("P10_SEAM_DATASET_UNREADABLE: " + path, unreadable);
        }
        Object source = root.path("expectationSource").asText(null);
        if (!"fixture".equals(source) && !"db-truth".equals(source)) {
            throw invalid("expectationSource must be fixture or db-truth");
        }
        JsonNode records = root.path("records");
        JsonNode account = requireObject(records, "account");
        JsonNode rawProducts = records.path("products");
        if (!rawProducts.isArray() || rawProducts.isEmpty()) {
            throw invalid("products is empty");
        }
        List<Product> products = new ArrayList<>();
        for (int i = 0; i < rawProducts.size(); i++) {
            JsonNode item = rawProducts.get(i);
            String prefix = "products[" + i + "].";
            products.add(new Product(
                    requireText(item, "id", prefix + "id"),
                    requireText(item, "name", prefix + "name"),
                    requireText(item, "currency", prefix + "currency"),
                    requireDecimal(item, "minAmount", prefix + "minAmount"),
                    optionalDecimal(item, "annualRatePct"),
                    optionalDecimal(item, "nav"),
                    requireText(item, "risk", prefix + "risk")));
        }
        return new P10BusinessFixture(path.toString(),
                requireDecimal(account, "balance", "account.balance"),
                requireDecimal(account, "availableBalance", "account.availableBalance"),
                List.copyOf(products),
                records.path("risk").path("level").isMissingNode()
                        ? null : records.path("risk").path("level").asText(null));
    }

    private static Path resolveAllowed(String datasetPath) {
        if (datasetPath == null || datasetPath.isBlank()) {
            throw new IllegalStateException("P10_SEAM_DATASET_PATH_MISSING");
        }
        Path allowedRoot = realPath(allowedRoot());
        Path target = Paths.get(datasetPath).toAbsolutePath().normalize();
        Path realTarget = realPath(target);
        if (!realTarget.startsWith(allowedRoot) || realTarget.equals(allowedRoot)) {
            throw new IllegalStateException("P10_SEAM_OUTSIDE_TMP_TEST: " + target);
        }
        if (!Files.isRegularFile(target)) {
            throw new IllegalStateException("P10_SEAM_DATASET_UNREADABLE: " + target);
        }
        return target;
    }

    private static Path allowedRoot() {
        String configured = firstNonBlank(System.getProperty(ROOT_PROPERTY), System.getenv(ROOT_ENV));
        if (configured == null) {
            return Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize()
                    .resolve("tmp").resolve("test");
        }
        Path root = Paths.get(configured).toAbsolutePath().normalize();
        Path parent = root.getParent();
        String name = root.getFileName() == null ? "" : root.getFileName().toString();
        String parentName = parent == null || parent.getFileName() == null ? "" : parent.getFileName().toString();
        if (!"test".equals(name) || !"tmp".equals(parentName)) {
            throw new IllegalStateException("P10_SEAM_ROOT_NOT_TMP_TEST: " + root);
        }
        return root;
    }

    private static Path realPath(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException ignored) {
            return path;
        }
    }

    private static JsonNode requireObject(JsonNode parent, String field) {
        JsonNode value = parent.path(field);
        if (!value.isObject()) {
            throw invalid(field + " is not an object");
        }
        return value;
    }

    private static String requireText(JsonNode parent, String field, String path) {
        JsonNode value = parent.path(field);
        if (!value.isTextual() || value.asText().isBlank()) {
            throw invalid(path + " missing");
        }
        return value.asText();
    }

    private static BigDecimal requireDecimal(JsonNode parent, String field, String path) {
        JsonNode value = parent.path(field);
        if (value.isNumber()) {
            return value.decimalValue();
        }
        if (value.isTextual() && !value.asText().isBlank()) {
            try {
                return new BigDecimal(value.asText());
            } catch (NumberFormatException invalidNumber) {
                throw invalid(path + " is not a decimal");
            }
        }
        throw invalid(path + " missing");
    }

    /** 可选十进制：字段缺失/为 null 返回 {@code null}；存在但非法抛异常（绝不静默吞）。 */
    private static BigDecimal optionalDecimal(JsonNode parent, String field) {
        JsonNode value = parent.path(field);
        if (value.isMissingNode() || value.isNull()) {
            return null;
        }
        if (value.isNumber()) {
            return value.decimalValue();
        }
        if (value.isTextual() && !value.asText().isBlank()) {
            try {
                return new BigDecimal(value.asText());
            } catch (NumberFormatException invalidNumber) {
                throw invalid(field + " is not a decimal");
            }
        }
        return null;
    }

    private static IllegalStateException invalid(String message) {
        return new IllegalStateException("P10_SEAM_DATASET_INVALID: " + message);
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        if (second != null && !second.isBlank()) {
            return second;
        }
        return null;
    }
}
