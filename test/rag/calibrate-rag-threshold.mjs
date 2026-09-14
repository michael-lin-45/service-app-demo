#!/usr/bin/env node
/**
 * Task4 · RAG 命中阈值校准（真实向量，禁止用词面分数代替）
 *
 * 设计依据：docs/specs/observability/design/27-理财解读接入RAG知识检索-开发详细设计-0912-v1.1.md §5
 * 用例依据：CAL-001（约束内取 F1 最高）、CAL-002（F1 同分取更高阈值）、CAL-003（无真实向量 => BLOCKED_ENV）
 *
 * 打分口径与生产**逐字对齐**（考据见设计 §12）：
 *   - SimpleVectorStore.doAdd -> EmbeddingModel.embed(Document)
 *     -> OpenAiEmbeddingModel.embed(document.getFormattedContent(metadataMode))
 *   - 本项目以 MetadataMode.NONE 构造嵌入模型，而
 *     DefaultContentFormatter.DEFAULT_TEXT_TEMPLATE = String.format("%s\n\n%s", "{metadata_string}", "{content}")
 *     => 文档实际被嵌入的是 "\n\n" + 事实正文（前缀由 fixtures 固化，本脚本不自行拼接）
 *   - 查询侧走 EmbeddingModel.embed(String)，无模板 => 用原始问句
 *   - 相似度 = SimpleVectorStore$EmbeddingMath.cosineSimilarity = dot/(|a|·|b|)
 *   - 检索取全部文档按分降序的前 candidateK 个；"最佳分"即 max cosine
 *
 * 用法：
 *   node test/rag/calibrate-rag-threshold.mjs
 *   node test/rag/calibrate-rag-threshold.mjs --max-negatives 600
 *
 * 凭证：优先取环境变量 RAG_EMBEDDING_API_KEY / RAG_EMBEDDING_BASE_URL / RAG_EMBEDDING_MODEL；
 *      缺省时回落到本机 config/application-local.yml 与 application.yml。
 *      **密钥绝不打印、绝不写入产物。**
 */

import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = path.dirname(fileURLToPath(import.meta.url));
const REPO = path.resolve(HERE, '..', '..');
const FIXTURES = path.join(REPO, 'test', 'rag', 'fixtures');
const OUT_DIR = path.join(REPO, 'tmp', 'test', 'rag-calibration-20260912');
const OUT_FILE = path.join(OUT_DIR, 'calibration.json');

const MAX_FALSE_POSITIVE_RATE = 0.05;   // 设计 §5：负样本误命中率不高于 5%
// Provider 契约：单请求 input 数组**不得超过 25 条**（实测 400：batch size is invalid, it should not
// be larger than 25）。16 与 rag.embedding-batch-size 一致，留有余量。
const DOC_BATCH = 16;
const QUERY_BATCH = 16;

// ─────────────────────────── 参数与配置 ───────────────────────────

function argOf(name, fallback) {
  const i = process.argv.indexOf(`--${name}`);
  return i >= 0 && process.argv[i + 1] ? process.argv[i + 1] : fallback;
}

/** 极简按行读取 yml 的 `键: 值` 成扁平点号表；不引入 yaml 依赖。 */
function readFlatYml(file) {
  const flat = new Map();
  if (!fs.existsSync(file)) return flat;
  let prefix = [];
  for (const raw of fs.readFileSync(file, 'utf8').split(/\r?\n/)) {
    if (!raw.trim() || raw.trim().startsWith('#')) continue;
    const indent = raw.match(/^ */)[0].length;
    const m = raw.match(/^\s*([A-Za-z0-9_.-]+)\s*:\s*(.*)$/);
    if (!m) continue;
    prefix = prefix.slice(0, Math.floor(indent / 2));
    prefix[Math.floor(indent / 2)] = m[1];
    const dotted = prefix.filter(Boolean).join('.');
    if (!flat.has(dotted)) flat.set(dotted, m[2].trim().replace(/\s+#.*$/, ''));
  }
  return flat;
}

/**
 * 递归解析 `${ENV:default}`：
 *   1) 环境变量优先；2) 否则把名字当点号键名查表；3) 否则用 default —— 而 default 本身也可能是
 *   嵌套占位符（本仓 `rag-embedding.base-url` 的默认值就是 `${models.wealth-interpret.base-url}`），
 *   所以 default 必须再走一遍同样的解析，不能当字面量直接返回。
 */
function resolveFlatYml(flat) {
  const resolved = new Map();

  const resolveRaw = (raw, seen) => {
    const m = raw.match(/^\$\{([A-Za-z0-9_.-]+)(?::([\s\S]*))?\}$/);
    if (m) {
      const [, name, fallback] = m;
      if (process.env[name]) return process.env[name];
      if (flat.has(name)) return resolveOne(name, seen);
      if (fallback !== undefined) return resolveRaw(fallback, seen);
      return undefined;
    }
    if (flat.has(raw)) return resolveOne(raw, seen);
    return raw.replace(/^['"]|['"]$/g, '');
  };

  const resolveOne = (key, seen = new Set()) => {
    if (resolved.has(key)) return resolved.get(key);
    if (seen.has(key) || !flat.has(key)) return undefined;
    seen.add(key);
    const value = resolveRaw(flat.get(key).trim(), seen);
    resolved.set(key, value);
    return value;
  };

  for (const k of flat.keys()) resolveOne(k);
  return resolved;
}

function ymlScalar(file, keyPath) {
  const value = resolveFlatYml(readFlatYml(file)).get(keyPath);
  return value ? String(value).trim() : undefined;
}

function resolveConfig() {
  const local = path.join(REPO, 'config', 'application-local.yml');
  const main = path.join(REPO, 'src', 'main', 'resources', 'application.yml');
  const apiKey = process.env.RAG_EMBEDDING_API_KEY || ymlScalar(local, 'models.wealth-interpret.api-key');
  const baseUrl = process.env.RAG_EMBEDDING_BASE_URL
    || ymlScalar(main, 'models.rag-embedding.base-url')
    || ymlScalar(main, 'models.wealth-interpret.base-url');
  const model = process.env.RAG_EMBEDDING_MODEL
    || ymlScalar(main, 'models.rag-embedding.model')
    || 'qwen3.7-text-embedding-flash';
  const indexName = ymlScalar(main, 'rag.index-name') || 'demo-product-catalog-v1';
  return { apiKey, baseUrl, model, indexName };
}

// ─────────────────────────── 向量与相似度 ───────────────────────────

/** 复刻 SimpleVectorStore$EmbeddingMath.cosineSimilarity：dot/(sqrt(Σa²)·sqrt(Σb²))。 */
function cosine(a, b) {
  let dot = 0, na = 0, nb = 0;
  for (let i = 0; i < a.length; i++) {
    dot += a[i] * b[i];
    na += a[i] * a[i];
    nb += b[i] * b[i];
  }
  if (na === 0 || nb === 0) throw new Error('Vectors cannot have zero norm');
  return dot / (Math.sqrt(na) * Math.sqrt(nb));
}

function chunk(items, size) {
  const out = [];
  for (let i = 0; i < items.length; i += size) out.push(items.slice(i, i + size));
  return out;
}

/** POST {baseUrl}/v1/embeddings（OpenAI 兼容）。返回按 index 排序的向量。 */
async function embedBatch(cfg, texts) {
  const url = `${cfg.baseUrl.replace(/\/$/, '')}/v1/embeddings`;
  const res = await fetch(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${cfg.apiKey}` },
    body: JSON.stringify({ model: cfg.model, input: texts }),
  });
  if (!res.ok) {
    const body = await res.text();
    throw new Error(`embeddings HTTP ${res.status}: ${body.slice(0, 200)}`);
  }
  const json = await res.json();
  if (json.model && json.model !== cfg.model) {
    throw new Error(`provider silently switched model: expected=${cfg.model} actual=${json.model}`);
  }
  return json.data
    .slice()
    .sort((x, y) => x.index - y.index)
    .map((d) => d.embedding);
}

async function embedAll(cfg, texts, batchSize, label) {
  const vectors = [];
  const batches = chunk(texts, batchSize);
  for (let i = 0; i < batches.length; i++) {
    const got = await embedBatch(cfg, batches[i]);
    if (got.length !== batches[i].length) {
      throw new Error(`${label} batch ${i + 1}: returned ${got.length} vectors for ${batches[i].length} texts`);
    }
    vectors.push(...got);
    process.stderr.write(`\r[calibrate] ${label}: ${vectors.length}/${texts.length}   `);
  }
  process.stderr.write('\n');
  return vectors;
}

// ─────────────────────────── 校准 ───────────────────────────

function buildPositives(products) {
  // 同一文本可能出现多次（例如基金的真实编码同时被登记为别名），按 (文本, 期望编码) 去重：
  // 否则同一条查询会在 precision/recall 里被重复计权，样本数也就不诚实了。
  const seen = new Set();
  const out = [];
  const push = (text, expect, kind) => {
    if (!text) return;
    const key = `${text}\u0000${expect}`;
    if (seen.has(key)) return;
    seen.add(key);
    out.push({ text, expect, kind });
  };
  for (const p of products) {
    push(p.name, p.code, 'catalog_name');
    push(p.code, p.code, 'catalog_code');
    for (const alias of p.aliases) push(alias, p.code, 'catalog_alias');
  }
  return out;
}

function evaluate(samples, threshold) {
  let tp = 0, fp = 0, fn = 0, tn = 0;
  for (const s of samples) {
    const hit = s.score >= threshold;
    if (s.positive) (hit ? tp++ : fn++);
    else (hit ? fp++ : tn++);
  }
  const pos = tp + fn, neg = fp + tn;
  const precision = tp + fp === 0 ? 0 : tp / (tp + fp);
  const recall = pos === 0 ? 0 : tp / pos;
  const f1 = precision + recall === 0 ? 0 : (2 * precision * recall) / (precision + recall);
  return { tp, fp, fn, tn, precision, recall, f1, falsePositiveRate: neg === 0 ? 0 : fp / neg };
}

function round(v, digits) {
  const f = 10 ** digits;
  return Math.round(v * f) / f;
}

function main() {
  const cfg = resolveConfig();
  if (!cfg.apiKey || !cfg.baseUrl) {
    console.error('[calibrate] BLOCKED_ENV: 缺少 RAG_EMBEDDING_API_KEY / RAG_EMBEDDING_BASE_URL，且本机配置不可读取。');
    console.error('[calibrate] 按 CAL-003，不生成任何"最终阈值"。');
    process.exit(2);
  }

  return (async () => {
    const catalog = JSON.parse(fs.readFileSync(path.join(FIXTURES, 'catalog-products.json'), 'utf8'));
    const negativesFile = JSON.parse(fs.readFileSync(path.join(FIXTURES, 'negative-samples.json'), 'utf8'));
    const maxNegatives = Number(argOf('max-negatives', String(negativesFile.samples.length)));
    const negatives = negativesFile.samples.slice(0, maxNegatives);

    const docs = catalog.products.map((p) => ({ code: p.code, text: p.embeddedText }));
    const positives = buildPositives(catalog.products);

    console.error(`[calibrate] baseUrl=${cfg.baseUrl} model=${cfg.model} indexName=${cfg.indexName}`);
    console.error(`[calibrate] docs=${docs.length} positives=${positives.length} negatives=${negatives.length}`);

    const docVectors = await embedAll(cfg, docs.map((d) => d.text), DOC_BATCH, 'documents');
    const dimension = docVectors[0].length;
    for (const v of docVectors) {
      if (v.length !== dimension) throw new Error('dimension mismatch across documents');
    }

    const qTexts = [...positives.map((p) => p.text), ...negatives.map((n) => n.text)];
    const qVectors = await embedAll(cfg, qTexts, QUERY_BATCH, 'queries');

    const samples = [];
    qTexts.forEach((text, i) => {
      let best = -Infinity, bestCode = null;
      for (let j = 0; j < docVectors.length; j++) {
        const s = cosine(qVectors[i], docVectors[j]);
        if (s > best) { best = s; bestCode = docs[j].code; }
      }
      const positive = i < positives.length;
      samples.push({
        text, score: best, positive, bestCode,
        expect: positive ? positives[i].expect : null,
        kind: positive ? positives[i].kind : negatives[i - positives.length].kind,
      });
    });

    const posScores = samples.filter((s) => s.positive).map((s) => s.score);
    const negScores = samples.filter((s) => !s.positive).map((s) => s.score);

    // 扫描候选阈值：步长 0.005，覆盖 [0,1]
    const candidates = [];
    for (let t = 0; t <= 1.0001; t += 0.005) candidates.push(round(t, 3));
    const feasible = candidates
      .map((threshold) => ({ threshold, ...evaluate(samples, threshold) }))
      .filter((r) => r.falsePositiveRate <= MAX_FALSE_POSITIVE_RATE);

    if (feasible.length === 0) {
      console.error('[calibrate] 无任何阈值能把误命中率压到 5% 以内 —— 需人工复核向量模型或样本集。');
      process.exit(3);
    }
    // CAL-001：约束内 F1 最高；CAL-002：F1 同分取更高阈值
    feasible.sort((a, b) => (b.f1 - a.f1) || (b.threshold - a.threshold));
    const chosen = feasible[0];

    const report = {
      model: cfg.model,
      dimension,
      knowledgeVersion: cfg.indexName,
      positiveCount: posScores.length,
      negativeCount: negScores.length,
      threshold: chosen.threshold,
      precision: round(chosen.precision, 4),
      recall: round(chosen.recall, 4),
      f1: round(chosen.f1, 4),
      falsePositiveRate: round(chosen.falsePositiveRate, 4),
    };

    fs.mkdirSync(OUT_DIR, { recursive: true });
    fs.writeFileSync(OUT_FILE, `${JSON.stringify(report, null, 2)}\n`, 'utf8');

    // 附：分布与 Top 负样本（脱敏：只含夹具文本与分数，不含任何凭证）
    const detail = {
      generatedAt: new Date().toISOString(),
      constraint: `falsePositiveRate <= ${MAX_FALSE_POSITIVE_RATE}`,
      positiveScore: {
        min: round(Math.min(...posScores), 4),
        max: round(Math.max(...posScores), 4),
      },
      negativeScore: {
        min: round(Math.min(...negScores), 4),
        p95: round(negScores.slice().sort((a, b) => a - b)[Math.floor(negScores.length * 0.95)] ?? 0, 4),
        max: round(Math.max(...negScores), 4),
      },
      topNegatives: samples.filter((s) => !s.positive)
        .sort((a, b) => b.score - a.score).slice(0, 15)
        .map((s) => ({ text: s.text, score: round(s.score, 4), kind: s.kind })),
    };
    fs.writeFileSync(path.join(OUT_DIR, 'calibration-detail.json'),
      `${JSON.stringify(detail, null, 2)}\n`, 'utf8');

    console.log(JSON.stringify(report, null, 2));
    console.log(`\n[calibrate] 写入 ${path.relative(REPO, OUT_FILE)}`);
  })();
}

main().catch((err) => {
  console.error(`[calibrate] FAILED: ${err.message}`);
  process.exit(1);
});
