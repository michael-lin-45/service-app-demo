package com.mobileagent.app.rag;

/**
 * 依据文本的格式契约（设计 v1.1 §6.2）。
 *
 * <p>把「事实段分界符」「知识版本」「未获取占位」这三类字面量收敛到一处，
 * 避免 Prompt 层与文档源各写一份、日后改一处漏一处。
 *
 * <p><b>安全要点</b>：分界符一旦出现在知识正文里，模型就可能把知识内容误读成指令边界
 * （Prompt 逃逸）。故所有进入正文/元数据的字段都必须先过 {@link #sanitize(String)}。
 * 该性质由用例 DOC-006 钉住。
 */
public final class RagEvidenceFormat {

    private RagEvidenceFormat() {
        // 常量与工具方法容器，禁止实例化
    }

    /** 事实段开始分界符。 */
    public static final String EVIDENCE_START = "<<<DEMO_PRODUCT_FACTS>>>";

    /** 事实段结束分界符。 */
    public static final String EVIDENCE_END = "<<<END_DEMO_PRODUCT_FACTS>>>";

    /** Demo 知识版本，随文档 metadata 出现（并作为 `knowledge_version` 投影字段上报）。 */
    public static final String KNOWLEDGE_VERSION = "product-catalog-v1";

    /** 来源类型标识。 */
    public static final String SOURCE_TYPE = "DEMO_PRODUCT_CATALOG";

    /**
     * 目录未覆盖字段的占位文案（设计 §6.2 逐字要求）。
     */
    public static final String NOT_AVAILABLE = "该信息暂未获取";

    /**
     * 目录中查不到目标产品时的受控回答前缀（设计 §6.3、用例 ANS-003 逐字要求）。
     *
     * <p>此时业务<b>不调用</b>生成式 Prompt —— 没有依据就没有可核验的数值，
     * 让模型"自由发挥"等于允许它编造风险等级与收益率。
     */
    public static final String NO_CATALOG_EVIDENCE = "当前暂无法为";

    /**
     * 清洗进入知识正文的字段值。
     *
     * <p>做三件事：
     * <ol>
     *   <li>移除事实段分界符，杜绝 Prompt 逃逸（DOC-006）；</li>
     *   <li>把换行（CR/LF）与制表符压成单个空格，使注入的换行无法伪造"标签：值"行结构（DOC-006）；</li>
     *   <li>剔除其余控制字符，并去掉首尾空白。</li>
     * </ol>
     *
     * <p>刻意<b>不</b>删除字段内容本身：产品名/别名即使包含可疑文本也必须原样保留，
     * 因为"字段丢失"会让模型看不到真实事实，比"可疑文本"更危险。清洗只处理结构性字符。
     *
     * @param raw 原始字段值，可为 {@code null}
     * @return 清洗后的文本；{@code null} 归一为空白串
     */
    public static String sanitize(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.replace(EVIDENCE_START, "").replace(EVIDENCE_END, "");
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\r' || c == '\n' || c == '\t' || c == '\f') {
                sb.append(' ');
            } else if (Character.isISOControl(c)) {
                // 其余控制字符直接丢弃
                continue;
            } else {
                sb.append(c);
            }
        }
        return sb.toString().trim();
    }

    /**
     * 把若干「标签：值」字段渲染成多行事实正文。
     *
     * <p>每行都经过 {@link #sanitize(String)}，因此调用方拼接出的正文必然保持
     * "每行一个字段"的结构，注入内容无法借换行越出该结构。
     *
     * @param labels 与 {@code values} 一一对应的中文标签
     * @param values 字段值
     * @return 以 {@code \n} 分隔的事实正文
     */
    public static String renderFacts(java.util.List<String> labels, java.util.List<String> values) {
        if (labels == null || values == null || labels.size() != values.size()) {
            throw new IllegalArgumentException("labels 与 values 必须等长且非空");
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < labels.size(); i++) {
            if (i > 0) {
                sb.append('\n');
            }
            sb.append(sanitize(labels.get(i))).append('：').append(sanitize(values.get(i)));
        }
        return sb.toString();
    }
}
