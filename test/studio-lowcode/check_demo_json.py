# -*- coding: utf-8 -*-
"""
Studio 低码 Demo JSON 校验器 / 自检证伪测试

两种用法：
  1) 校验任意 JSON：
       python test/studio-lowcode/check_demo_json.py <file.json> [file2.json ...]
     退出码 0 = 全部通过；1 = 存在失败项。

  2) 证伪测试（证明自检**真的能抓缺陷**，而不是恒绿）：
       python test/studio-lowcode/check_demo_json.py --negatives
     用已知缺陷反例跑同一套 check()，逐条断言必须失败且报出期望的错误标签：
       - docs/.../demo1_check_balance.json   （v1 旧件：code 写 type=5、http 写 type=9、url 为空）
       - docs/.../demo2_transfer_branch.json（v1 旧件：同上 + IF 节点缺 branches/sourcePortID）
       - 合成反例（type=20 但缺 inputs.httpRequestParam）

★ 为什么需要「id 前缀 ↔ type」这条断言（标签 A2）：
  旧件错配用的是**合法** ComponentType 编号（5=LOOP、9=OUTPUT），单纯的
  「type 白名单」只能拦越界值，拦不住这类错配。见 gen-demo-v2.py 的 ID_PREFIX_TYPE 注释。

本脚本复用 `gen-demo-v2.py` 的 check()，不重复实现规则（单一真源）。
"""
import contextlib
import copy
import importlib.util
import io
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
REPO_ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))
GEN_PATH = os.path.join(HERE, "gen-demo-v2.py")
EVIDENCE = os.path.join(REPO_ROOT, "docs", "reviews", "observability",
                        "evidence", "studio-lowcode-demo")


def load_generator():
    """按路径加载生成器模块；其 __main__ 段受保护，不会生成/覆盖文件。"""
    spec = importlib.util.spec_from_file_location("gen_demo_v2", GEN_PATH)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def run_check(mod, name, doc):
    """跑一次 check()，返回 (ok, output_text)。"""
    buf = io.StringIO()
    with contextlib.redirect_stdout(buf):
        ok = mod.check(name, doc)
    return ok, buf.getvalue()


# ---------------- 合成反例 ----------------
def synthetic_http_without_param(mod):
    """type=20 的 HTTP 节点，但 inputs 平铺（旧结构）⇒ 必须命中 [C]。"""
    return {
        "name": "synthetic_bad_http", "desc": "d", "url": "test", "icon_uri": "",
        "schema": {
            "nodes": [
                {"id": "start_0", "type": "1",
                 "meta": {"position": {"x": 0, "y": 0}},
                 "data": {"title": "开始",
                          "outputs": {"type": "object", "properties": {
                              "q": {"type": "string"}}}}},
                {"id": "http_0", "type": "20",
                 "meta": {"position": {"x": 1, "y": 0}},
                 "data": {"title": "调 fixture",
                          "inputs": {"method": "POST",
                                     "url": "http://127.0.0.1:18080/api/bank/chat"}}},
                {"id": "end_0", "type": "2",
                 "meta": {"position": {"x": 2, "y": 0}},
                 "data": {"title": "结束"}},
            ],
            "edges": [
                {"sourceNodeID": "start_0", "targetNodeID": "http_0"},
                {"sourceNodeID": "http_0", "targetNodeID": "end_0"},
            ],
        },
    }


def _mutate_demo1(mod, fn):
    """复制生成器的 demo1 再定点破坏 ⇒ 用于逐条证伪 check() 的断言。"""
    doc = copy.deepcopy(mod.demo1)
    fn(doc)
    return doc


def _find(doc, node_id):
    for n in doc["schema"]["nodes"]:
        if n["id"] == node_id:
            return n
    raise KeyError(node_id)


def syn_streaming_empty(mod):
    """end 节点 streaming=True 但 content.content 置空 ⇒ 必须命中 [F]。"""
    def fn(doc):
        end = _find(doc, "end_0")
        end["data"]["inputs"]["streaming"] = True
        end["data"]["inputs"]["content"] = {"type": "template", "content": "   "}
    return _mutate_demo1(mod, fn)


def syn_bad_output_type(mod):
    """输出属性 type 写成非法字面量 ⇒ 必须命中 [G]。"""
    return _mutate_demo1(mod, lambda d: _find(d, "code_0")["data"]["outputs"]
                         ["properties"]["query"].__setitem__("type", "str"))


def syn_bad_method(mod):
    """HTTP inputs.method 写成非法方法 ⇒ 必须命中 [H]。"""
    return _mutate_demo1(mod, lambda d: _find(d, "http_0")["data"]["inputs"]
                         ["method"].__setitem__("content", "FETCH"))


def syn_empty_const(mod):
    """constant 的 content 置空 ⇒ 必须命中 [I]。"""
    return _mutate_demo1(mod, lambda d: _find(d, "http_0")["data"]["inputs"]
                         ["httpRequestParam"]["url"].__setitem__("content", ""))


def main(argv):
    mod = load_generator()

    if "--negatives" in argv:
        negatives = [
            ("demo1_check_balance.json",
             os.path.join(EVIDENCE, "demo1_check_balance.json"),
             {"[A2]"}, None),
            ("demo2_transfer_branch.json",
             os.path.join(EVIDENCE, "demo2_transfer_branch.json"),
             {"[A2]", "[B]"}, None),
            ("synthetic_http_without_param.json", None, {"[C]"},
             synthetic_http_without_param),
            ("synthetic_streaming_empty.json", None, {"[F]"}, syn_streaming_empty),
            ("synthetic_bad_output_type.json", None, {"[G]"}, syn_bad_output_type),
            ("synthetic_bad_method.json", None, {"[H]"}, syn_bad_method),
            ("synthetic_empty_const.json", None, {"[I]"}, syn_empty_const),
        ]
        all_ok = True
        print("=" * 80)
        print("自检证伪测试：反例必须 FAIL 且报出期望标签")
        print("=" * 80)
        for label, path, want_tags, builder in negatives:
            if path is None:
                doc = builder(mod)
            else:
                if not os.path.isfile(path):
                    print("  [SKIP] %s 不存在: %s" % (label, path))
                    continue
                with io.open(path, "r", encoding="utf-8") as f:
                    doc = json.load(f)
            ok, out = run_check(mod, label, doc)
            got_tags = set()
            for tag in ("[A]", "[A2]", "[B]", "[C]", "[D]", "[E]",
                        "[F]", "[G]", "[H]", "[I]"):
                if tag in out:
                    got_tags.add(tag)
            passed = (not ok) and want_tags.issubset(got_tags)
            all_ok = all_ok and passed
            print("  [%s] %-34s 期望标签 %s / 实测命中 %s"
                  % ("OK" if passed else "FAIL", label,
                     sorted(want_tags), sorted(got_tags)))
            if not passed:
                print(out)
        print()
        print("证伪测试: %s" % ("全部符合预期（自检确能抓缺陷）" if all_ok
                               else "存在不符合预期的反例"))
        return 0 if all_ok else 1

    targets = [a for a in argv if not a.startswith("--")]
    if not targets:
        print(__doc__)
        return 2

    all_ok = True
    print("=" * 80)
    print("Demo JSON 校验")
    print("=" * 80)
    for path in targets:
        if not os.path.isfile(path):
            print("  [FAIL] 文件不存在: %s" % path)
            all_ok = False
            continue
        with io.open(path, "r", encoding="utf-8") as f:
            doc = json.load(f)
        ok, out = run_check(mod, os.path.basename(path), doc)
        sys.stdout.write(out)
        all_ok = all_ok and ok
    print()
    print("校验结果: %s" % ("全部通过" if all_ok else "存在失败项"))
    return 0 if all_ok else 1


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
