package com.mobileagent.app.fixture;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * P10 双栈同数据对照的最小只读接缝（原栈侧）。
 *
 * <p>开关 {@code p10.fixture.enabled} 默认 {@code false}：关闭时 {@link #load(boolean, String)} 返回
 * {@code null}，调用方完全走原硬编码路径，行为与接入前一致。
 *
 * <p>打开后只读一次 {@code dataset.json}，不写回、不刷状态、不跨请求缓存；数据文件必须位于
 * {@code <工作目录>/tmp/test/**} 内（或用 {@code p10.fixture.root} 显式指定且仍以 {@code tmp/test} 结尾），
 * 越界直接抛 {@code P10_SEAM_OUTSIDE_TMP_TEST}。打开但配置缺失/文件损坏同样抛异常，绝不静默回退到硬编码，
 * 否则「已装载」会被误读。
 *
 * <p>只依赖 JDK，便于离线自证（javac 编译 + 直接运行），不引入 Jackson 等额外依赖。
 */
public final class P10FixtureDataset {

    /** 开关属性名。 */
    public static final String ENABLED_PROPERTY = "p10.fixture.enabled";
    /** 数据集路径属性名。 */
    public static final String DATASET_PROPERTY = "p10.fixture.dataset-path";
    /** 允许根目录显式覆盖属性名（仍必须指向 tmp/test）。 */
    public static final String ROOT_PROPERTY = "p10.fixture.root";
    /** 开关环境变量名。 */
    public static final String ENABLED_ENV = "P10_FIXTURE_ENABLED";
    /** 数据集路径环境变量名。 */
    public static final String DATASET_ENV = "P10_FIXTURE_DATASET";
    /** 允许根目录环境变量名。 */
    public static final String ROOT_ENV = "P10_FIXTURE_ROOT";
    /** 真源数据集属性名（OFF 态 SSOT 装载：夹具关闭时经此装载 db-truth 数据集）。 */
    public static final String TRUTH_DATASET_PROPERTY = "p10.truth.dataset-path";
    /** 真源数据集环境变量名。 */
    public static final String TRUTH_DATASET_ENV = "P10_TRUTH_DATASET";
    /** 数据目录白名单（相对工作目录）。 */
    public static final String ALLOWED_ROOT = "tmp/test";

    private final String sourcePath;
    private final Map<String, Object> account;
    private final List<Product> products;

    private P10FixtureDataset(String sourcePath, Map<String, Object> account, List<Product> products) {
        this.sourcePath = sourcePath;
        this.account = account;
        this.products = products;
    }

    /**
     * 开关取值的判定口径：仅字面 {@code true}（忽略大小写和首尾空白）视为打开。
     *
     * @param raw 配置原始值
     * @return 是否打开
     */
    public static boolean enabledValue(String raw) {
        return raw != null && "true".equalsIgnoreCase(raw.trim());
    }

    /**
     * 显式传入开关与路径（原栈经 Spring 配置注入后调用）。
     *
     * @param enabled 开关
     * @param datasetPath 数据集绝对路径
     * @return 关闭时 {@code null}；打开时已加载的数据集
     */
    public static P10FixtureDataset load(boolean enabled, String datasetPath) {
        if (!enabled) {
            return null;
        }
        return read(datasetPath);
    }

    /**
     * 从系统属性或环境变量读取开关与路径（Jiuwen 静态工具调用）。
     *
     * @return 关闭时 {@code null}；打开时已加载的数据集
     */
    public static P10FixtureDataset loadIfConfigured() {
        if (!enabledValue(firstNonBlank(System.getProperty(ENABLED_PROPERTY), System.getenv(ENABLED_ENV)))) {
            return null;
        }
        return read(firstNonBlank(System.getProperty(DATASET_PROPERTY), System.getenv(DATASET_ENV)));
    }

    /**
     * OFF 态真源装载（2026-11-10 裁决2）：夹具关闭时经 {@code P10_TRUTH_DATASET} 装载
     * 同一构建器生成的 db-truth 数据集，消除 OFF 态第二套硬编码演示数据。
     * 未配置时返回 {@code null}（保持原演示兜底行为，独立运行不受影响）。
     *
     * @return 未配置时 {@code null}；配置时已加载的 db-truth 数据集
     */
    public static P10FixtureDataset loadTruthIfConfigured() {
        String path = firstNonBlank(System.getProperty(TRUTH_DATASET_PROPERTY), System.getenv(TRUTH_DATASET_ENV));
        if (path == null || path.isBlank()) {
            return null;
        }
        return read(path);
    }

    /** @return 本次读取的数据集文件绝对路径 */
    public String sourcePath() {
        return sourcePath;
    }

    /** @return 夹具 account.balance */
    public BigDecimal balance() {
        return requireDecimal(account, "balance", "account.balance");
    }

    /** @return 夹具 account.availableBalance */
    public BigDecimal availableBalance() {
        return requireDecimal(account, "availableBalance", "account.availableBalance");
    }

    /** @return 夹具 account.currency */
    public String currency() {
        return requireText(account, "currency", "account.currency");
    }

    /** @return 夹具 account.accountLabel，缺省时返回 {@code null} */
    public String accountLabel() {
        Object value = account.get("accountLabel");
        return value == null ? null : String.valueOf(value);
    }

    /** @return 夹具 products，顺序与夹具一致 */
    public List<Product> products() {
        return products;
    }

    /**
     * 产品项。{@code annualRatePct} 与 {@code nav} 二者至多一个非空：夹具数据集提供年化，
     * db-truth 数据集（真目录无年化列）提供单位净值，渲染方按非空者选择口径。
     */
    public record Product(String id, String name, String currency, BigDecimal minAmount,
                          BigDecimal annualRatePct, BigDecimal nav, String risk) {
    }

    private static P10FixtureDataset read(String datasetPath) {
        Path path = resolveAllowed(datasetPath);
        Map<String, Object> root = readObject(path);
        Object source = root.get("expectationSource");
        if (!"fixture".equals(source) && !"db-truth".equals(source)) {
            throw invalid("expectationSource must be fixture or db-truth");
        }
        Map<String, Object> records = asMap(root.get("records"), "records");
        Map<String, Object> account = asMap(records.get("account"), "records.account");
        List<Map<String, Object>> rawProducts = asList(records.get("products"), "records.products");
        if (rawProducts.isEmpty()) {
            throw invalid("products is empty");
        }
        requireDecimal(account, "balance", "account.balance");
        requireDecimal(account, "availableBalance", "account.availableBalance");
        requireText(account, "currency", "account.currency");

        List<Product> products = new ArrayList<>();
        for (int i = 0; i < rawProducts.size(); i++) {
            Map<String, Object> item = rawProducts.get(i);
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
        return new P10FixtureDataset(path.toString(), account, products);
    }

    private static Path resolveAllowed(String datasetPath) {
        if (datasetPath == null || datasetPath.isBlank()) {
            throw new IllegalStateException("P10_SEAM_DATASET_PATH_MISSING");
        }
        Path allowedRoot = allowedRoot();
        Path target = Paths.get(datasetPath).toAbsolutePath().normalize();
        Path realRoot = realPath(allowedRoot);
        Path realTarget = realPath(target);
        if (!realTarget.startsWith(realRoot) || realTarget.equals(realRoot)) {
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

    private static Map<String, Object> readObject(Path path) {
        String text;
        try {
            text = new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("P10_SEAM_DATASET_UNREADABLE: " + path, e);
        }
        Object parsed = new JsonParser(text).parse();
        return asMap(parsed, "root");
    }

    private static Map<String, Object> asMap(Object value, String name) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                result.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            return result;
        }
        throw invalid(name + " is not an object");
    }

    private static List<Map<String, Object>> asList(Object value, String name) {
        if (!(value instanceof List<?> list)) {
            throw invalid(name + " is not an array");
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object item : list) {
            result.add(asMap(item, name + " item"));
        }
        return result;
    }

    private static String requireText(Map<String, Object> map, String key, String path) {
        Object value = map.get(key);
        if (!(value instanceof String text) || text.isBlank()) {
            throw invalid(path + " missing");
        }
        return text;
    }

    private static BigDecimal requireDecimal(Map<String, Object> map, String key, String path) {
        Object value = map.get(key);
        if (value instanceof BigDecimal number) {
            return number;
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return new BigDecimal(text);
            } catch (NumberFormatException e) {
                throw invalid(path + " is not a decimal");
            }
        }
        throw invalid(path + " missing");
    }

    /** 可选十进制：键缺失/为 null 返回 {@code null}；存在但非法抛异常（绝不静默吞）。 */
    private static BigDecimal optionalDecimal(Map<String, Object> map, String key) {
        Object value = map.get(key);
        if (value == null) {
            return null;
        }
        if (value instanceof BigDecimal number) {
            return number;
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return new BigDecimal(text);
            } catch (NumberFormatException e) {
                throw invalid(key + " is not a decimal");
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

    /** 最小 JSON 解析器：只覆盖夹具数据集用到的对象/数组/字符串/数字/布尔/null。 */
    private static final class JsonParser {
        private final String source;
        private int cursor;

        JsonParser(String source) {
            this.source = source;
        }

        Object parse() {
            Object value = parseValue();
            skipWhitespace();
            if (cursor < source.length()) {
                throw invalid("trailing content at " + cursor);
            }
            return value;
        }

        private Object parseValue() {
            skipWhitespace();
            if (cursor >= source.length()) {
                throw invalid("unexpected end");
            }
            char c = source.charAt(cursor);
            switch (c) {
                case '{':
                    return parseObject();
                case '[':
                    return parseArray();
                case '"':
                    return parseString();
                case 't':
                    expectWord("true");
                    return Boolean.TRUE;
                case 'f':
                    expectWord("false");
                    return Boolean.FALSE;
                case 'n':
                    expectWord("null");
                    return null;
                default:
                    return parseNumber();
            }
        }

        private Map<String, Object> parseObject() {
            expect('{');
            Map<String, Object> map = new LinkedHashMap<>();
            skipWhitespace();
            if (peek() == '}') {
                cursor++;
                return map;
            }
            while (true) {
                skipWhitespace();
                String key = parseString();
                expect(':');
                map.put(key, parseValue());
                skipWhitespace();
                char c = next();
                if (c == ',') {
                    continue;
                }
                if (c == '}') {
                    return map;
                }
                throw invalid("expected , or } at " + (cursor - 1));
            }
        }

        private List<Object> parseArray() {
            expect('[');
            List<Object> list = new ArrayList<>();
            skipWhitespace();
            if (peek() == ']') {
                cursor++;
                return list;
            }
            while (true) {
                list.add(parseValue());
                skipWhitespace();
                char c = next();
                if (c == ',') {
                    continue;
                }
                if (c == ']') {
                    return list;
                }
                throw invalid("expected , or ] at " + (cursor - 1));
            }
        }

        private String parseString() {
            expect('"');
            StringBuilder builder = new StringBuilder();
            while (true) {
                if (cursor >= source.length()) {
                    throw invalid("unterminated string");
                }
                char c = source.charAt(cursor++);
                if (c == '"') {
                    return builder.toString();
                }
                if (c != '\\') {
                    builder.append(c);
                    continue;
                }
                char escaped = next();
                switch (escaped) {
                    case '"':
                        builder.append('"');
                        break;
                    case '\\':
                        builder.append('\\');
                        break;
                    case '/':
                        builder.append('/');
                        break;
                    case 'b':
                        builder.append('\b');
                        break;
                    case 'f':
                        builder.append('\f');
                        break;
                    case 'n':
                        builder.append('\n');
                        break;
                    case 'r':
                        builder.append('\r');
                        break;
                    case 't':
                        builder.append('\t');
                        break;
                    case 'u':
                        if (cursor + 4 > source.length()) {
                            throw invalid("bad unicode escape");
                        }
                        builder.append((char) Integer.parseInt(source.substring(cursor, cursor + 4), 16));
                        cursor += 4;
                        break;
                    default:
                        throw invalid("bad escape \\" + escaped);
                }
            }
        }

        private BigDecimal parseNumber() {
            int start = cursor;
            while (cursor < source.length() && "-+.eE0123456789".indexOf(source.charAt(cursor)) >= 0) {
                cursor++;
            }
            if (start == cursor) {
                throw invalid("unexpected character at " + cursor);
            }
            try {
                return new BigDecimal(source.substring(start, cursor));
            } catch (NumberFormatException e) {
                throw invalid("bad number at " + start);
            }
        }

        private void expectWord(String word) {
            if (!source.startsWith(word, cursor)) {
                throw invalid("expected " + word + " at " + cursor);
            }
            cursor += word.length();
        }

        private void expect(char expected) {
            skipWhitespace();
            if (cursor >= source.length() || source.charAt(cursor) != expected) {
                throw invalid("expected " + expected + " at " + cursor);
            }
            cursor++;
        }

        private char peek() {
            return cursor < source.length() ? source.charAt(cursor) : '\0';
        }

        private char next() {
            if (cursor >= source.length()) {
                throw invalid("unexpected end");
            }
            return source.charAt(cursor++);
        }

        private void skipWhitespace() {
            while (cursor < source.length() && Character.isWhitespace(source.charAt(cursor))) {
                cursor++;
            }
        }
    }
}
