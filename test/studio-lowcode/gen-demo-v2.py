# -*- coding: utf-8 -*-
"""
Studio 低码 Demo JSON 生成器（1005 重生成 · rev3）

产出（入库件，写到 docs/reviews/observability/evidence/studio-lowcode-demo/）：
  - demo1_check_balance.v2.json   只读查余额（轨 A 正例，无 LLM）
  - demo2_readonly_branch.v2.json 只读条件分支（review / balance 双分支）

本 rev3 相对旧 gen-demo-v2.py 的**规范修正**（逐条有源码真值，见
`docs/reviews/observability/Studio低码Demo-JSON规范复核-1005.md` 与本次追加的更正节）：

  ① 节点 type 用 `ComponentType` 真值，不再照抄 `NODE_TYPE_PREFIX_MAP`：
     code=10（旧写 5=Loop）、http=20（旧写 9=Output）、condition=4（IF）。
     真值源：`agent-studio/backend/openjiuwen_studio/core/common/dsl.py:23-46`。
  ② HTTP 节点 data 结构改为官方形状：
     inputs = {method(常量), inputParameters, httpRequestParam{url,method,headers,
     queryParams,body,auth,response,advanced}}；outputs 固定
     {error_code,error_msg,data}；并补 exceptionConfig。
     真值源：converter/importer.py:559-579 与 schemas/node.py:193-201。
     ★ headers 的值用**纯字符串**：当前转换器 `_http_request_params_convert`
       对非 BaseValue 的值走 `str(value)`，若写成官方的 {"type":...,"content":...}
       会被 `str(dict)` 破坏（源码事实，见 http_request.py:17-28 与
       http_request_comp.py:170-172）。鉴权改用一等公民 `auth.authType=bearer`。
  ③ 条件节点用 `data.branches[{branchId,logic,conditions[{operator,left,right}]}]`，
     两条出边带 `sourcePortID == branchId`（校验器 `validate_branch_connection`
     按此匹配，否则判错）。
     ★ operator 取映射表内的字符串：`gte` / `lt`。
       真值源：manager/convertor/components/switch.py:36-49（`">="` / `"<"` 不在表内，
       会在 `_bool_expression_assemble` 落空表达式）。前端枚举同口径：
       frontend/packages/workflow-canvas/src/form-materials/components/condition-context/op.ts
  ④ Code 节点契约：运行时注入 `class Args` 且沙箱调用 `main(args)`，
     取参必须 `args.params['x']`（不是 `def main(x)` 的平铺 kwargs）。
     真值源：core/executor/component/component_impl/code_comp.py:46-53,111-120
             + sandbox_server/sandbox/.../app/util.py:48-58；
     同时补 exceptionConfig（schemas/node.py:277-282、:298）。
  ⑤ 顶层 `url` 给非空占位 `"test"`（与官方三个 zh 模板一致）。
  ⑥ end 节点补 `inputs.inputParameters` + `streaming` + `content{type:template}`；
     双分支合流用「同一个 end 节点挂两个 ref」（官方
     `tests/fixtures/autonomous_market_analyst_workflow.json` 的 end 即此形态）。
  ⑦ 所有 ref 补 `extra.index`（schemas/node.py:20-22；官方模板与 fixtures 均带）。
  ⑧ S-9/S-10 业务语义修正：两分支请求体带 amount 且各带专属 `X-Probe-Scene`，
     fixture 对大额返回专属 outcome=NEED_REVIEW，使分支在**业务语义**上可区分；
     demo1 的 code 输出 `query` 真正被 body 模板消费。

★ 本生成器的自检（check）：
     A. type 白名单（只允许 ComponentType 编号）
    A2. id 前缀 ↔ type 一致性（A 只拦越界值，拦不住 S-1 那类"用合法编号错配"）
     B. 分支边必须带 sourcePortID 且等于某 branchId；每个 branch 必须有出边
     C. HTTP 节点必须有 inputs.httpRequestParam / inputs.method / data.exceptionConfig
     D. ref 的 (节点,字段) 必须真实存在
     E. IF 条件 left 必须 ref 且 operator 在白名单
  以下四条为 1005 C-2 前置补充的「上游判据静态等价断言」（不依赖 openjiuwen，故本机可跑）：
     F. end 节点 streaming=True 时 content.content 必须非空（validate_streaming_template）
     G. 所有 outputs.properties.*.type 必须在 output_type_mapping 白名单内（code.py:11-19）
     H. HTTP 的 inputs.method 与 httpRequestParam.method 必须是合法 HTTP 方法
     I. 任何 constant 的 content 不得为空（validate_input_parameters 会拒）

用法：
    python test/studio-lowcode/gen-demo-v2.py
"""
import io
import json
import os

GENERATOR_REVISION = "1005-regen-rev3"

OUT = r"D:/GitHub/mobile-ai-bank-demo/docs/reviews/observability/evidence/studio-lowcode-demo"

# 本地只读 fixture（test/studio-lowcode/fixture_server.py）基址。
# SP-C：http 节点只允许指向本机白名单端口；本常量即账本须登记的基址。
FIXTURE_BASE = "http://127.0.0.1:18080"
FIXTURE_URL = FIXTURE_BASE + "/api/bank/chat"
# 固定测试身份（占位串，非真实凭据）
FIXTURE_TOKEN = "probe-test-token-not-a-real-credential"

# ---------------- ComponentType 真值（dsl.py:23-46） ----------------
CT = {
    "EMPTY": "0", "START": "1", "END": "2", "LLM": "3", "IF": "4", "LOOP": "5",
    "INTENT": "6", "QUESTION": "7", "INPUT": "8", "OUTPUT": "9", "CODE": "10",
    "TEXT_EDITOR": "11", "CONTINUE": "12", "BREAK": "13", "SUB_WORKFLOW": "14",
    "EMPTY_START": "15", "EMPTY_END": "16", "SET_VARIABLE": "17",
    "VARIABLE_MERGE": "18", "PLUGIN": "19", "HTTP_REQUEST": "20",
    "REACT_AGENT": "21", "KNOWLEDGE_RETRIEVAL": "22",
}
ALLOWED_TYPES = set(CT.values())

# 条件运算符白名单 = 后端 operator_type_mapping（switch.py:36-49）。
# 注意：前端另有 is_true / is_false，后端**未映射**，故不列入。
OP_WHITELIST = {
    "eq", "neq", "gt", "gte", "lt", "lte",
    "in", "nin", "contains", "not_contains", "is_empty", "is_not_empty",
}

# outputs.properties.*.type 白名单 = `components/code.py:11-19` 的 output_type_mapping。
# 其它字面量会在转换期 KeyError。
OUTPUT_TYPES = {
    "string", "boolean", "array", "integer", "number", "object", "date-time",
}

# HTTP 方法白名单：`inputs.method` 与 `httpRequestParam.method` 都必须是它之一。
HTTP_METHODS = {"GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS"}

# 节点 id 前缀 ↔ ComponentType（自检用）。
# ★ 必要性：S-1 的错配用的是**合法**编号（code 写 5=LOOP、http 写 9=OUTPUT），
#   单纯"type 白名单"只能拦越界值（如 99），拦不住这类错配；
#   故额外断言「名字前缀与 type 必须一致」才能证伪 S-1 同类缺陷。
ID_PREFIX_TYPE = {
    "start_": CT["START"],
    "end_": CT["END"],
    "code_": CT["CODE"],
    "http_": CT["HTTP_REQUEST"],
    "condition_": CT["IF"],
}

# ---------------- 构造器 ----------------
def ref(nid, field, index=0):
    """typed ref；import 时按节点 ID 重写（SP-B 前置），常量 JSON 内的 ref 形态不受影响。"""
    return {"type": "ref", "content": [nid, field], "extra": {"index": index}}


def const(value, schema_type=None):
    d = {"type": "constant", "content": value}
    if schema_type:
        d["schema"] = {"type": schema_type}
    return d


def template(text):
    return {"type": "template", "content": text}


def node(nid, ntype, x, y, title, data_extra=None, outputs=None, inputs=None):
    data = {"title": title}
    if inputs is not None:
        data["inputs"] = inputs
    if data_extra:
        data.update(data_extra)
    if outputs is not None:
        data["outputs"] = outputs
    return {"id": nid, "type": ntype,
            "meta": {"position": {"x": x, "y": y}}, "data": data}


def start_node(nid, x, y, props, title="开始"):
    return node(nid, CT["START"], x, y, title, outputs={
        "type": "object",
        "properties": {k: dict(v) for k, v in props.items()},
    })


def code_node(nid, x, y, title, input_params, code, out_props, out_required=None,
              retry_times=3, timeout=30):
    return node(nid, CT["CODE"], x, y, title,
                inputs={"inputParameters": input_params,
                        "language": "python3",
                        "code": code},
                outputs={"type": "object", "properties": out_props,
                         "required": list(out_required or [])},
                data_extra={"exceptionConfig": {
                    "retryTimes": retry_times, "timeoutSeconds": timeout,
                    "processType": "break",
                    "executeStep": {"defaultStep": "0", "errorStep": "1"}}})


def if_node(nid, x, y, title, input_params, branches):
    return node(nid, CT["IF"], x, y, title,
                inputs={"inputParameters": input_params},
                data_extra={"branches": branches})


HTTP_OUTPUTS = {
    "type": "object",
    "properties": {
        "error_code": {"type": "integer", "extra": {"index": 1}},
        "error_msg": {"type": "string", "extra": {"index": 2}},
        "data": {"type": "object", "extra": {"index": 3}},
    },
    "required": ["error_code", "error_msg", "data"],
}


def http_node(nid, x, y, title, body_text, input_params, scene, timeout=60,
              retry_times=0):
    """HTTP 节点（type=20）。headers 用纯字符串；鉴权走 auth(bearer)。"""
    return node(nid, CT["HTTP_REQUEST"], x, y, title,
                inputs={
                    "method": const("POST"),
                    "inputParameters": input_params,
                    "httpRequestParam": {
                        "url": const(FIXTURE_URL, "string"),
                        "method": "POST",
                        "headers": {
                            "Content-Type": "application/json",
                            # SP-D/E 取证辅助：fixture 回显该场景标记
                            "X-Probe-Scene": scene,
                        },
                        "queryParams": {},
                        "body": {"contentType": "application/json",
                                 "content": template(body_text)},
                        "auth": {
                            "authType": "bearer",
                            "username": "", "password": "",
                            "token": FIXTURE_TOKEN,
                            "apiKey": "", "apiKeyLocation": "header",
                            "apiKeyParamName": "X-API-Key",
                        },
                        "response": {
                            "responseFormat": "auto",
                            "successStatusCodes": [200],
                            "failureStatusCodes": [],
                            "responseMode": "full",
                            "dataProperty": None,
                        },
                        "advanced": {
                            "followRedirects": True,
                            "ignoreSslIssues": True,
                            "proxyUrl": None,
                            "timeout": timeout,
                            "retry": {
                                "enabled": False, "maxRetries": 3,
                                "retryOnStatusCodes": [429, 500, 502, 503, 504],
                                "retryDelayMs": 1000,
                                "backoffType": "exponential",
                            },
                            "rateLimit": {"enabled": False,
                                          "requestsPerUnit": 10, "unit": "minute"},
                        },
                    },
                },
                outputs=HTTP_OUTPUTS,
                data_extra={"exceptionConfig": {
                    "retryTimes": retry_times, "timeoutSeconds": timeout,
                    "processType": "break",
                    "executeStep": {"defaultStep": "0", "errorStep": "1"}}})


def end_node(nid, x, y, title, input_params, text, streaming=True):
    return node(nid, CT["END"], x, y, title,
                inputs={"inputParameters": input_params,
                        "streaming": streaming,
                        "content": template(text)})


def edge(src, dst, port=None):
    e = {"sourceNodeID": src, "targetNodeID": dst}
    if port:
        e["sourcePortID"] = port
    return e


# ================= demo1：只读查余额（轨 A 正例） =================
# 无 LLM；HTTP 只打本地只读 fixture。query 由上游 code 节点产出并被 body 模板消费
# （修 S-10：旧件 code 输出 query 却硬编码 body）。
DEMO1_CODE = (
    "def main(args: Args):\n"
    "    p = args.params\n"
    "    return {\n"
    "        \"account_no\": str(p.get(\"account_no\", \"\")),\n"
    "        \"query\": str(p.get(\"user_query\", \"\")),\n"
    "    }\n"
)
DEMO1_BODY = '{"message": "{{query}}", "account_no": "{{account_no}}"}'

demo1 = {
    "name": "bank_check_balance_demo_v2",
    "desc": ("银行查余额低码工作流 Demo（无 LLM 轨 A）。HTTP 只指本地只读 fixture"
             "（127.0.0.1:18080），不连接真实手机银行接口，无资金操作。"),
    "url": "test",
    "icon_uri": "",
    "schema": {
        "nodes": [
            start_node("start_0", 180, 38, {
                "account_no": {"type": "string", "default": "6222********1234"},
                "user_query": {"type": "string", "default": "查一下我的账户余额"},
            }),
            code_node("code_0", 460, 38, "解析入参",
                      input_params={
                          "account_no": ref("start_0", "account_no"),
                          "user_query": ref("start_0", "user_query"),
                      },
                      code=DEMO1_CODE,
                      out_props={"account_no": {"type": "string"},
                                 "query": {"type": "string"}},
                      out_required=["account_no", "query"]),
            http_node("http_0", 760, 38, "调本地只读 fixture",
                      body_text=DEMO1_BODY,
                      input_params={
                          "account_no": ref("code_0", "account_no"),
                          "query": ref("code_0", "query"),
                      },
                      scene="check_balance"),
            end_node("end_0", 1040, 38, "结束",
                     input_params={"result": ref("http_0", "data")},
                     text="查余额完成：{{result}}"),
        ],
        "edges": [
            edge("start_0", "code_0"),
            edge("code_0", "http_0"),
            edge("http_0", "end_0"),
        ],
    },
}

# ================= demo2：只读条件分支（review / balance） =================
# 关键：两条分支都是只读 HTTP，不存在任何一条走真实转账/资金操作。
# 条件直接判 start_0.amount（官方 switch 条件 left 必须为 ref），
# 大额 ⇒ branch_review；小额 ⇒ branch_balance。两分支条件互斥且穷尽。
DEMO2_CODE = (
    "def main(args: Args):\n"
    "    p = args.params\n"
    "    return {\n"
    "        \"account_no\": str(p.get(\"account_no\", \"\")),\n"
    "    }\n"
)
DEMO2_BODY_REVIEW = ('{"message": "查询余额", "account_no": "{{account_no}}", '
                     '"amount": "{{amount}}"}')
DEMO2_BODY_BALANCE = DEMO2_BODY_REVIEW

DEMO2_BRANCHES = [
    {
        "branchId": "branch_review",
        "logic": 0,
        "conditions": [{
            "operator": "gte",
            "left": ref("start_0", "amount"),
            "right": const(50000, "number"),
        }],
    },
    {
        "branchId": "branch_balance",
        "logic": 0,
        "conditions": [{
            "operator": "lt",
            "left": ref("start_0", "amount"),
            "right": const(50000, "number"),
        }],
    },
]

demo2 = {
    "name": "bank_readonly_branch_demo_v2",
    "desc": ("银行低码条件分支 Demo（无 LLM 轨 A，只读）。两条分支均为只读 HTTP，"
             "不执行任何资金操作；大额走 branch_review，小额走 branch_balance。"),
    "url": "test",
    "icon_uri": "",
    "schema": {
        "nodes": [
            start_node("start_0", 180, 38, {
                "account_no": {"type": "string", "default": "6222********1234"},
                # 测试金额仅用于触发分支判定，不产生任何资金操作
                "amount": {"type": "number", "default": 99999},
            }),
            code_node("code_0", 440, 38, "准备请求参数",
                      input_params={"account_no": ref("start_0", "account_no")},
                      code=DEMO2_CODE,
                      out_props={"account_no": {"type": "string"}},
                      out_required=["account_no"]),
            if_node("condition_0", 720, 38, "是否大额",
                    input_params={"amount": ref("start_0", "amount")},
                    branches=DEMO2_BRANCHES),
            # 真分支：大额 ⇒ 只读查询（fixture 返 outcome=NEED_REVIEW），非资金操作
            http_node("http_review", 980, -60, "大额：只读查复核说明",
                      body_text=DEMO2_BODY_REVIEW,
                      input_params={
                          "account_no": ref("code_0", "account_no"),
                          "amount": ref("start_0", "amount"),
                      },
                      scene="review"),
            # 假分支：小额 ⇒ 只读查余额（fixture 返 outcome=BUSINESS_SUCCEEDED）
            http_node("http_balance", 980, 150, "小额：只读查余额",
                      body_text=DEMO2_BODY_BALANCE,
                      input_params={
                          "account_no": ref("code_0", "account_no"),
                          "amount": ref("start_0", "amount"),
                      },
                      scene="balance"),
            # 双分支合流：同一个 end 挂两个 ref（官方 autonomous 样例的 end 即此形态）
            end_node("end_0", 1280, 38, "结束",
                     input_params={
                         "review_result": ref("http_review", "data"),
                         "balance_result": ref("http_balance", "data"),
                     },
                     text="{{review_result}}{{balance_result}}"),
        ],
        "edges": [
            edge("start_0", "code_0"),
            edge("code_0", "condition_0"),
            edge("condition_0", "http_review", "branch_review"),
            edge("condition_0", "http_balance", "branch_balance"),
            edge("http_review", "end_0"),
            edge("http_balance", "end_0"),
        ],
    },
}


# ---------------- 自检 ----------------
def check(name, d):
    errs = []
    warns = []

    # --- 顶层四层键 ---
    for k in ("name", "desc", "url", "icon_uri", "schema"):
        if k not in d:
            errs.append("缺顶层键 %s" % k)
    if not str(d.get("url", "")).strip():
        errs.append("顶层 url 为空（官方模板用非空占位 'test'）")

    sc = d["schema"]
    for k in ("nodes", "edges"):
        if k not in sc:
            errs.append("缺 schema.%s" % k)
    nodes, edges = sc["nodes"], sc["edges"]

    # --- 节点四键 + meta.position + type 白名单(A) ---
    by_id = {}
    for n in nodes:
        for k in ("id", "type", "meta", "data"):
            if k not in n:
                errs.append("节点 %s 缺 %s" % (n.get("id"), k))
        if "position" not in n.get("meta", {}):
            errs.append("节点 %s 缺 meta.position" % n.get("id"))
        if str(n.get("type")) not in ALLOWED_TYPES:          # ★A
            errs.append("[A] 节点 %s type=%r 不在 ComponentType 白名单"
                        % (n.get("id"), n.get("type")))
        for pfx, t in ID_PREFIX_TYPE.items():                # ★A2
            if str(n.get("id", "")).startswith(pfx) and str(n.get("type")) != t:
                errs.append("[A2] 节点 %s 前缀 %r 应为 type=%s，实际 type=%s"
                            "（S-1 同类错配）"
                            % (n.get("id"), pfx, t, n.get("type")))
        if not str(n.get("data", {}).get("title", "")).strip():
            errs.append("节点 %s title 为空（validate_title 会拒）" % n.get("id"))
        by_id[n["id"]] = n

    # --- IF 分支表 + 分支边(B) ---
    branch_ports = {}          # if_node_id -> set(branchId)
    for n in nodes:
        if str(n.get("type")) == CT["IF"]:
            brs = n.get("data", {}).get("branches") or []
            if not brs:
                errs.append("[B] IF 节点 %s branches 为空（validate_branch_node 会拒）"
                            % n["id"])
            for b in brs:
                if not b.get("branchId"):
                    errs.append("[B] IF 节点 %s 有分支缺 branchId" % n["id"])
                if not b.get("conditions"):
                    errs.append("[B] IF 节点 %s 分支 %s 无 conditions"
                                % (n["id"], b.get("branchId")))
            branch_ports[n["id"]] = {b.get("branchId") for b in brs}

    used_ports = set()
    for e in edges:
        for k in ("sourceNodeID", "targetNodeID"):
            if k not in e:
                errs.append("边缺 %s" % k)
            elif e[k] not in by_id:
                errs.append("悬空边: %s" % e[k])
        src = e.get("sourceNodeID")
        sp = e.get("sourcePortID")
        if sp:
            if src in branch_ports:
                if sp not in branch_ports[src]:
                    errs.append("[B] 边 sourcePortID=%s 不是 %s 的 branchId" % (sp, src))
                used_ports.add((src, sp))
            else:
                errs.append("[B] 边带 sourcePortID 但源 %s 非 IF 节点" % src)
        elif src in branch_ports:
            errs.append("[B] IF 节点 %s 的出边(→%s) 缺 sourcePortID"
                        % (src, e.get("targetNodeID")))
    for nid, ports in branch_ports.items():
        for b in ports:
            if (nid, b) not in used_ports:
                errs.append("[B] IF 节点 %s 分支 %s 无出边" % (nid, b))

    # --- IF 条件形态(E) ---
    for n in nodes:
        if str(n.get("type")) == CT["IF"]:
            for b in n.get("data", {}).get("branches") or []:
                for c in b.get("conditions") or []:
                    if (c.get("left") or {}).get("type") != "ref":
                        errs.append("[E] IF %s 条件 left 必须为 ref（switch_convert 会拒）"
                                    % n["id"])
                    if c.get("operator") not in OP_WHITELIST:
                        errs.append("[E] IF %s operator=%r 不在 operator_type_mapping"
                                    % (n["id"], c.get("operator")))

    # --- HTTP 节点结构(C) 与 localhost 白名单 ---
    for n in nodes:
        if str(n.get("type")) == CT["HTTP_REQUEST"]:
            data = n.get("data", {})
            ins = data.get("inputs") or {}
            if "httpRequestParam" not in ins:                 # ★C
                errs.append("[C] HTTP 节点 %s 缺 inputs.httpRequestParam" % n["id"])
            if "method" not in ins:
                errs.append("[C] HTTP 节点 %s 缺 inputs.method" % n["id"])
            if "exceptionConfig" not in data:
                errs.append("[C] HTTP 节点 %s 缺 data.exceptionConfig" % n["id"])
            hp = ins.get("httpRequestParam") or {}
            for k in ("url", "method", "headers", "queryParams", "body",
                      "auth", "response", "advanced"):
                if k not in hp:
                    errs.append("[C] HTTP %s httpRequestParam 缺 %s" % (n["id"], k))
            for hk, hv in (hp.get("headers") or {}).items():
                if not isinstance(hv, str):
                    errs.append("[C] HTTP %s header %s 值非字符串 —— 当前转换器会 "
                                "str(dict) 破坏它" % (n["id"], hk))
            url_content = str((hp.get("url") or {}).get("content", ""))
            if not url_content.startswith(("http://127.0.0.1", "http://localhost")):
                errs.append("[C] HTTP %s url 非 localhost 白名单: %r"
                            % (n["id"], url_content))
            if FIXTURE_URL not in url_content:
                errs.append("[C] HTTP %s 未指向本地 fixture(%s)" % (n["id"], FIXTURE_URL))

            # --- H. 方法必须是合法 HTTP 方法（两处都要对） ---
            # inputs.method 官方形态是常量 Getter（{type,content}）；旧平铺件里是裸串。
            # 裸串时取它本身（结构问题由 [C] 另行报告），避免此处 AttributeError。
            m_in = ins.get("method")
            m_const = m_in.get("content") if isinstance(m_in, dict) else m_in
            if m_const not in HTTP_METHODS:                     # ★H
                errs.append("[H] HTTP %s inputs.method=%r 非法（须为常量且属 "
                            "HTTP 方法白名单）" % (n["id"], m_const))
            m_hp = hp.get("method")
            if m_hp not in HTTP_METHODS:                        # ★H
                errs.append("[H] HTTP %s httpRequestParam.method=%r 非法"
                            % (n["id"], m_hp))

    # --- ref 存在性(D) / 悬空 ref ---
    declared = {}
    for n in nodes:
        props = ((n.get("data", {}).get("outputs") or {})
                 .get("properties") or {})
        declared[n["id"]] = set(props.keys())
    ref_hits = []

    def walk(o):
        if isinstance(o, dict):
            if o.get("type") == "ref" and isinstance(o.get("content"), list):
                ref_hits.append(o)
            for v in o.values():
                walk(v)
        elif isinstance(o, list):
            for v in o:
                walk(v)

    walk(sc)
    for r in ref_hits:
        c = r["content"]
        if len(c) < 2:
            errs.append("[D] ref content 长度 <2: %r" % (c,))
            continue
        if c[0] not in by_id:
            errs.append("[D] 悬空 ref: %s" % c[0])
            continue
        need = declared.get(c[0])
        if need is not None and c[1] not in need:
            errs.append("[D] ref 字段不存在: %s.%s（该节点 outputs 仅 %s）"
                        % (c[0], c[1], sorted(need)))

    # --- end 节点 streaming 模板(F) + outputs type 白名单(G) ---
    for n in nodes:
        data = n.get("data", {})
        if str(n.get("type")) == CT["END"]:
            ins = data.get("inputs") or {}
            if ins.get("streaming"):
                if not str((ins.get("content") or {}).get("content", "")).strip():
                    errs.append("[F] end %s streaming=True 但 content.content 为空"
                                "（validate_streaming_template 会拒）" % n["id"])
        props = (data.get("outputs") or {}).get("properties") or {}
        for pname, pv in props.items():
            ptype = (pv or {}).get("type")
            if ptype not in OUTPUT_TYPES:                       # ★G
                errs.append("[G] 节点 %s 输出 %s type=%r 不在 output_type_mapping"
                            % (n["id"], pname, ptype))

    # --- 常量非空(I)：validate_input_parameters 对 constant 要求 content 非空 ---
    consts = []

    def collect_const(o):
        if isinstance(o, dict):
            if o.get("type") == "constant":
                consts.append(o)
            for v in o.values():
                collect_const(v)
        elif isinstance(o, list):
            for v in o:
                collect_const(v)

    collect_const(sc)
    for c in consts:
        if c.get("content") in (None, ""):                     # ★I
            errs.append("[I] 存在空常量 content（validate_input_parameters 会拒）")

    # --- start/end 齐 ---
    types = [str(n["type"]) for n in nodes]
    if CT["START"] not in types:
        errs.append("无 start 节点(type=1)")
    if CT["END"] not in types:
        errs.append("无 end 节点(type=2)")

    # --- 安全面：不得指向真实手机银行 / 不得残留资金语义 ---
    txt = json.dumps(d, ensure_ascii=False)
    for h in ("127.0.0.1:8080", "localhost:8080"):
        if h in txt:
            errs.append("仍指向真实手机银行 %s" % h)
    for bad in ("transfer", "/pay", "转账执行"):
        if bad in txt:
            errs.append("残留资金操作语义: %s" % bad)

    print("  [%s] %s" % (name, "OK" if not errs else "FAIL"))
    print("        节点 %d / 边 %d / ref %d / IF 分支 %d"
          % (len(nodes), len(edges), len(ref_hits),
             sum(len(v) for v in branch_ports.values())))
    for w in warns:
        print("        WARN %s" % w)
    for e in errs:
        print("        ERR  %s" % e)
    return not errs


def main():
    print("=" * 80)
    print("Studio 低码 Demo JSON 生成 + 自检   (generator %s)" % GENERATOR_REVISION)
    print("fixture 基址: %s   (SP-C 账本须登记)" % FIXTURE_BASE)
    print("=" * 80)

    if not os.path.isdir(OUT):
        raise SystemExit("输出目录不存在: %s" % OUT)

    ok = True
    for fname, doc in (("demo1_check_balance.v2.json", demo1),
                       ("demo2_readonly_branch.v2.json", demo2)):
        ok = check(fname, doc) and ok
        path = os.path.join(OUT, fname)
        with io.open(path, "w", encoding="utf-8") as f:
            json.dump(doc, f, ensure_ascii=False, indent=2)
            f.write("\n")

    print()
    print("生成完毕: %s" % ("全部自检通过" if ok else "存在失败项，未通过"))
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
