"""生成 Task4 阈值校准的固定输入清单（仅标准库，可离线复跑）。

产物（提交入库，作为「固定输入清单」）：
  - catalog-products.json   ProductCatalog 全部产品（数量由 ProductCatalog.java 实时解析，不写死）
                            + **精确嵌入文本**（与生产侧逐字一致）
  - negative-samples.json   负样本：Excel 外部产品名 + 无关 FAQ 问法

为什么要把「精确嵌入文本」固化下来，而不是在 JS 里现推：
  生产索引写入走 SimpleVectorStore.doAdd -> EmbeddingModel.embed(Document) ->
  OpenAiEmbeddingModel.embed(document.getFormattedContent(metadataMode))。
  本项目用 MetadataMode.NONE 构造嵌入模型，而
  DefaultContentFormatter.DEFAULT_TEXT_TEMPLATE = String.format("%s\n\n%s","{metadata_string}","{content}")
  —— 即 **metadata 段在前**；NONE 只让 metadata 段为空，模板里的两个换行仍然保留。
  所以文档实际被嵌入的是 "\n\n" + 事实正文，而不是裸正文；查询侧走 embed(String) 则无此前缀。
  若按"裸正文"校准，量到的是另一套分布，阈值会选错。

用法：
    python test/rag/fixtures/build-fixtures.py
"""

from __future__ import annotations

import json
import pathlib
import re
import zipfile
import xml.etree.ElementTree as ET

REPO = pathlib.Path(__file__).resolve().parents[3]
CATALOG_JAVA = REPO / "demo/shared/bank-products/src/main/java/com/mobileagent/app/mock/ProductCatalog.java"
INTENT_DIR = REPO / "docs/specs/intention/wealth_interpret"
OUT_DIR = pathlib.Path(__file__).resolve().parent

# 与 ProductCatalogDocumentSource.FACT_LABELS 逐字一致，顺序不可改（顺序即正文行序）
FACT_LABELS = [
    "产品名称", "产品编码", "产品族", "产品类型", "投资方向",
    "风险等级", "风险标签", "年化收益", "投资期限", "费率",
    "起投金额", "底层资产", "别名",
]

# 生产侧 MetadataMode.NONE 下 Document 被嵌入的实际前缀（见模块 docstring）
EMBED_PREFIX = "\n\n"

MAPPING_TABLES = ["理财产品映射表-new.xlsx", "基金产品映射表-new.xlsx", "保险产品映射表-new.xlsx"]
FAQ_FILES = ["产品解读--意图提取标准问--两列FAQ对 (4).xlsx", "产品解读--意图提取标准问--原始三列.xlsx"]

NS = "{http://schemas.openxmlformats.org/spreadsheetml/2006/main}"
RNS = "{http://schemas.openxmlformats.org/officeDocument/2006/relationships}"


# ────────────────────────── ProductCatalog 解析 ──────────────────────────

def sanitize(raw: str) -> str:
    """复刻 RagEvidenceFormat.sanitize：分界符移除 + 结构性字符压成空格 + 去首尾空白。"""
    s = (raw or "").replace("<<<DEMO_PRODUCT_FACTS>>>", "").replace("<<<END_DEMO_PRODUCT_FACTS>>>", "")
    out = []
    for ch in s:
        if ch in "\r\n\t\f":
            out.append(" ")
        elif ord(ch) < 32 or ord(ch) == 127:
            continue
        else:
            out.append(ch)
    return "".join(out).strip()


def _balanced_args(src: str, open_paren: int) -> str:
    """返回 src[open_paren] 处 '(' 所配对的参数串（不含括号）。"""
    depth = 0
    i = open_paren
    while i < len(src):
        if src[i] == "(":
            depth += 1
        elif src[i] == ")":
            depth -= 1
            if depth == 0:
                return src[open_paren + 1:i]
        i += 1
    raise ValueError("unbalanced parentheses in ProductCatalog source")


def parse_catalog() -> list[dict]:
    src = CATALOG_JAVA.read_text(encoding="utf-8")
    products = []
    for m in re.finditer(r"\bp\(", src):
        args = _balanced_args(src, m.end() - 1)
        strings = re.findall(r'"((?:[^"\\]|\\.)*)"', args)
        if len(strings) < 12:
            continue
        code, name = strings[0], strings[1]
        rest = strings[2:12]  # family,type,focus,riskLevel,riskLabel,yieldText,term,fee,minInvest,assets
        al = re.search(r"\bal\((.*)\)\s*$", args.strip(), re.S)
        aliases = re.findall(r'"((?:[^"\\]|\\.)*)"', al.group(1)) if al else []

        family, ptype, focus, risk_level, risk_label, yield_text, term, fee, min_invest, assets = rest
        aliases_text = ",".join(aliases)
        values = [name, code, family, ptype, focus, risk_level, risk_label,
                  yield_text, term, fee, min_invest, assets, aliases_text]
        content = "\n".join(
            f"{sanitize(label)}：{sanitize(value)}" for label, value in zip(FACT_LABELS, values)
        )
        products.append({
            "code": code,
            "name": name,
            "aliases": aliases,
            "content": content,
            "embeddedText": EMBED_PREFIX + content,   # 生产侧真实嵌入串（见 docstring）
        })
    products.sort(key=lambda p: p["code"])
    return products


# ────────────────────────── xlsx 读取（标准库） ──────────────────────────

def _shared_strings(z: zipfile.ZipFile) -> list[str]:
    try:
        root = ET.fromstring(z.read("xl/sharedStrings.xml"))
    except KeyError:
        return []
    return ["".join(t.text or "" for t in si.iter(f"{NS}t")) for si in root.findall(f"{NS}si")]


def _sheet_target(z: zipfile.ZipFile) -> str:
    rels = ET.fromstring(z.read("xl/_rels/workbook.xml.rels"))
    mapping = {}
    for rel in rels:
        target = rel.get("Target").replace("\\", "/")
        if not target.startswith("xl/"):
            target = "xl/" + target.lstrip("/")
        mapping[rel.get("Id")] = target
    wb = ET.fromstring(z.read("xl/workbook.xml"))
    first = next(wb.iter(f"{NS}sheet"))
    return mapping[first.get(f"{RNS}id")]


def read_rows(path: pathlib.Path) -> list[dict[str, str]]:
    """读取首个 sheet 为 [{列名: 文本}]，单元格按 A/B/C 列返回。"""
    with zipfile.ZipFile(path) as z:
        strings = _shared_strings(z)
        root = ET.fromstring(z.read(_sheet_target(z)))
    rows = []
    for row in root.iter(f"{NS}row"):
        cells = {}
        for c in row.findall(f"{NS}c"):
            col_match = re.match(r"([A-Z]+)", c.get("r") or "A")
            col = col_match.group(1) if col_match else "?"
            v = c.find(f"{NS}v")
            is_node = c.find(f"{NS}is")
            if c.get("t") == "s" and v is not None:
                text = strings[int(v.text)]
            elif is_node is not None:
                text = "".join(t.text or "" for t in is_node.iter(f"{NS}t"))
            else:
                text = v.text if v is not None else ""
            cells[col] = (text or "").strip()
        if cells:
            rows.append(cells)
    return rows


# ────────────────────────── 负样本 ──────────────────────────

def external_products() -> list[dict]:
    """三张映射表 A 列形如 `编码:标准产品名`；取标准产品名，去重。

    口径说明（与设计 §2.2 的差异，已在设计 §12 登记）：
    设计表头写「唯一产品」但实际量的是**唯一 `编码:标准名` 整串**（354/242/17=613）；
    本夹具按**标准产品名**去重（338/237/17=592），因为校准把"产品名"当查询，
    同名多编码在查询侧的文本完全相同，不去重会把同一文本重复计入负样本。
    """
    seen, out = set(), []
    for name in MAPPING_TABLES:
        path = INTENT_DIR / name
        rows = read_rows(path)
        for row in rows[1:]:                       # 跳过表头
            raw = row.get("A", "")
            if not raw or ":" not in raw:
                continue
            product = raw.split(":", 1)[1].strip()
            if product and product not in seen:
                seen.add(product)
                out.append({"kind": "external_product", "text": product, "source": name})
    return out


def _split_questions(raw: str) -> list[str]:
    """FAQ 单元格里多问用 `；`/`;` 分隔。"""
    parts = re.split(r"[；;]", raw or "")
    return [p.strip() for p in parts if p.strip()]


def faq_questions(catalog_names: set[str]) -> list[dict]:
    """FAQ 问法做负样本；凡包含任一目录产品名/别名的问句剔除——那本就是"产品解读"正样本场景。"""
    seen, out = set(), []
    for name in FAQ_FILES:
        path = INTENT_DIR / name
        rows = read_rows(path)
        for row in rows[1:]:
            for col in ("B", "C", "A"):
                for question in _split_questions(row.get(col, "")):
                    if question in seen or len(question) < 4:
                        continue
                    if any(pname and pname in question for pname in catalog_names):
                        continue
                    seen.add(question)
                    out.append({"kind": "faq_question", "text": question, "source": name})
                    break                              # 每行只取第一个可用问句，避免同义重复灌水
    return out


def main() -> None:
    catalog = parse_catalog()
    (OUT_DIR / "catalog-products.json").write_text(
        json.dumps({
            "source": "demo/shared/bank-products/src/main/java/com/mobileagent/app/mock/ProductCatalog.java",
            "embedPrefixTemplate": repr(EMBED_PREFIX),
            "note": "embeddedText = 生产侧 MetadataMode.NONE 下 Document 被嵌入的真实字符串",
            "count": len(catalog),
            "products": catalog,
        }, ensure_ascii=False, indent=2), encoding="utf-8")

    names = set()
    for p in catalog:
        names.add(p["name"])
        names.update(p["aliases"])

    negatives = external_products() + faq_questions(names)

    # 自检（设计 §12：三张 Excel 与 ProductCatalog 交集为 0）。
    # 若此断言失败，说明负样本里混进了目录产品——那会把"应该命中"的查询计入误命中率，阈值必然被推高。
    catalog_texts = {t for t in names if t}
    leaked = [n["text"] for n in negatives if n["text"] in catalog_texts]
    if leaked:
        raise SystemExit(f"负样本与 ProductCatalog 出现交集，必须人工复核：{leaked[:10]}")

    (OUT_DIR / "negative-samples.json").write_text(
        json.dumps({
            "sources": {"mappingTables": MAPPING_TABLES, "faq": FAQ_FILES},
            "rule": "外部产品名取映射表 A 列冒号后标准名（按产品名去重）；"
                    "FAQ 问句按 ； 切分并剔除含目录产品名/别名者",
            "catalogIntersectionCount": 0,
            "count": len(negatives),
            "samples": negatives,
        }, ensure_ascii=False, indent=2), encoding="utf-8")

    kinds = {}
    for n in negatives:
        kinds[n["kind"]] = kinds.get(n["kind"], 0) + 1
    print(f"catalog-products.json  -> {len(catalog)} 个产品")
    print(f"negative-samples.json  -> {len(negatives)} 条 {kinds}")


if __name__ == "__main__":
    main()
