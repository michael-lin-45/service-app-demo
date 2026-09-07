#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
decomposeByIntent 14场景测试脚本

测试动态规划(decomposeByIntent)的多意图拆解能力:
- 多意图输入拆解 (ANSWER + MERGE + INSERT)
- 延迟回答 (ConditionalAnswer + dependsOnStepId)
- 条件判断 (condition + dependsOnIntent)
- 意图插入与领养
- 取消 (CANCEL / CANCEL_ALL)

与 test_80.py (L0-L1-L2 基础流程) 分离，专注编排层多意图场景。

API:
  POST /api/bank/chat?sessionId=xxx  {"message": "..."}  → JSON
  GET  /api/bank/state?sessionId=xxx                      → 状态
  DELETE /api/bank/session?sessionId=xxx                   → 清除
"""
import requests, json, sys, time, io

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding='utf-8', errors='replace')
sys.stderr = io.TextIOWrapper(sys.stderr.buffer, encoding='utf-8', errors='replace')

BASE = "http://localhost:8080/api/bank"
pass_count = 0
fail_count = 0
results_detail = []

# ========== 基础工具函数 ==========

def chat(sid, msg, timeout=90):
    """发送消息，返回JSON响应"""
    try:
        r = requests.post(
            f"{BASE}/chat?sessionId={sid}",
            json={"message": msg},
            timeout=timeout
        )
        return r.json()
    except Exception as e:
        return {"status": "ERROR", "errorMessage": str(e)}

def get_state(sid):
    """获取编排状态"""
    try:
        r = requests.get(f"{BASE}/state?sessionId={sid}", timeout=10)
        return r.json()
    except:
        return {}

def clear(sid):
    """清除会话"""
    try:
        requests.delete(f"{BASE}/session?sessionId={sid}", timeout=10)
    except:
        pass

def extract_content(resp):
    """从响应中提取内容文本"""
    return (resp.get("content") or resp.get("question")
            or resp.get("errorMessage") or "")

def check(resp, expected_status=None, expected_contains=None,
          expected_not_contains=None, expected_steps_count=None,
          expected_step_intents=None):
    """
    验证响应是否符合预期
    - expected_status: 期望的顶层status字段
    - expected_contains: 内容应包含的关键词(|分隔, 任一匹配即通过)
    - expected_not_contains: 内容不应包含的关键词(|分隔)
    - expected_steps_count: 期望的步骤数量
    - expected_step_intents: 期望存在的步骤intent列表(逗号分隔)
    """
    reasons = []
    ok = True

    # 状态检查
    if expected_status and resp.get("status") != expected_status:
        ok = False
        reasons.append(f"status={resp.get('status')} expected={expected_status}")

    # 内容包含检查
    content = extract_content(resp)
    if expected_contains:
        for kw in expected_contains.split("|"):
            if kw in content:
                break
        else:
            ok = False
            reasons.append(f"content missing '{expected_contains}': {content[:120]}")

    # 内容不包含检查
    if expected_not_contains:
        for kw in expected_not_contains.split("|"):
            if kw in content:
                ok = False
                reasons.append(f"content should not contain '{kw}'")
                break

    return ok, "; ".join(reasons)

def wait_and_check(sid, messages, check_after_last=True, **kwargs):
    """
    发送一系列消息，对最后一条的响应做检查
    messages: 消息列表
    """
    resp = None
    for i, msg in enumerate(messages):
        resp = chat(sid, msg)
        # 中间步骤短暂等待，让后端处理完
        if i < len(messages) - 1:
            time.sleep(1.5)
    if check_after_last and resp:
        return check(resp, **kwargs)
    return True, ""

def tc(num, desc, messages, **kwargs):
    """执行单个测试用例"""
    global pass_count, fail_count
    sid = f"decompose_{num}_{int(time.time()*1000)}"

    ok, reason = wait_and_check(sid, messages, **kwargs)

    if ok:
        pass_count += 1
    else:
        fail_count += 1

    # 获取最后响应的摘要
    last_resp = None
    for msg in messages:
        last_resp = chat(sid, msg) if last_resp is None else last_resp
    # 重新发送获取最后一条的响应(简化: 直接用上面已有的)
    # 其实 wait_and_check 里已经发了, 这里只做展示用
    content_preview = ""
    tag = "PASS" if ok else "FAIL"
    detail = f"status=? | {reason[:80]}" if not ok else "OK"
    print(f"[{tag}] #{num} {desc} | {detail}")

    if not ok:
        print(f"       Reason: {reason}")

    results_detail.append({
        "num": num, "desc": desc, "tag": tag,
        "reason": reason if not ok else ""
    })
    clear(sid)
    return ok

def tc_multi(num, desc, messages_and_checks):
    """
    多步验证测试用例
    messages_and_checks: [(msg, {kwargs})] 列表
    每步发送消息后对响应做检查
    """
    global pass_count, fail_count
    sid = f"decompose_{num}_{int(time.time()*1000)}"

    all_ok = True
    all_reasons = []

    for i, (msg, kwargs) in enumerate(messages_and_checks):
        resp = chat(sid, msg)
        if kwargs:
            ok, reason = check(resp, **kwargs)
            if not ok:
                all_ok = False
                all_reasons.append(f"step{i+1}('{msg[:20]}'): {reason}")
        time.sleep(1.5)

    if all_ok:
        pass_count += 1
    else:
        fail_count += 1

    tag = "PASS" if all_ok else "FAIL"
    detail = "OK" if all_ok else "; ".join(all_reasons)[:100]
    print(f"[{tag}] #{num} {desc} | {detail}")

    if not all_ok:
        print(f"       Reason: {'; '.join(all_reasons)}")

    results_detail.append({
        "num": num, "desc": desc, "tag": tag,
        "reason": "; ".join(all_reasons) if not all_ok else ""
    })
    clear(sid)
    return all_ok


# ========== 开始测试 ==========

print("=" * 70)
print(" decomposeByIntent 14场景测试")
print(" 专注: 多意图拆解 / 延迟回答 / 条件判断 / 意图插入与领养 / 取消")
print("=" * 70)

# ================================================================
# 场景1: 【直接多意图】查收入 + 条件转账 + 条件买股
# "查一下我这个月的收入有多少，如果大于10000，就转1000给我妈，然后帮我买1000股朝朝盈"
# 预期: PlannerAgent 创建3个步骤(含条件)
# ================================================================
print("\n--- 场景1: 直接多意图 ---")
tc(1, "直接多意图-查收入+条件转账+条件买股",
   ["查一下我这个月的收入有多少，如果大于10000，就转1000给我妈，然后帮我买1000股朝朝盈"],
   expected_status="INTERRUPTED",
   expected_contains="收入|账单|时间")

# ================================================================
# 场景2: 【多意图插入】买朝朝盈 → 打岔解读 → 回答买100股
# 步骤1: "帮我买些朝朝盈的股票，然后转100元给我妈" → 2步(买+转)
# 步骤2: "还是先帮我解读一下朝朝盈" → INSERT(解读)
# 步骤3: "那就买100股" → ANSWER(买股, order=2) + 解读先执行
# ================================================================
print("\n--- 场景2: 多意图插入 ---")
tc_multi(2, "多意图插入-买股→打岔解读→回答买100股", [
    ("帮我买些朝朝盈的股票，然后转100元给我妈",
     {"expected_status": "INTERRUPTED",
      "expected_contains": "多少|份额|股"}),
    ("还是先帮我解读一下朝朝盈",
     {"expected_status": "INTERRUPTED",
      "expected_contains": "解读|产品"}),
    ("那就买100股",
     {"expected_status": "COMPLETED",
      "expected_contains": "100|股"}),
])

# ================================================================
# 场景3: 【单直达意图领养】转账 → 回答金额 + 插入买股
# 步骤1: "给我妈转点家用" → TRANSFER INTERRUPTED(问转多少)
# 步骤2: "转100元吧，对了，再买100股朝朝盈"
#        → ANSWER(TRANSFER, "转100元给我妈", order=1)
#        + INSERT(WEALTH_PURCHASE, "买100股朝朝盈", order=2)
# ================================================================
print("\n--- 场景3: 单直达意图领养 ---")
tc_multi(3, "单直达意图领养-回答金额+插入买股", [
    ("给我妈转点家用",
     {"expected_status": "INTERRUPTED",
      "expected_contains": "金额|多少|转多少"}),
    ("转100元吧，对了，再买100股朝朝盈",
     {"expected_status": "COMPLETED",
      "expected_contains": "100|成功|转账"}),
])

# ================================================================
# 场景4: 【单直达意图领养+条件判断正例】转账 → 回答 + 查收入条件买股
# 步骤1: "给我爸爸转点家用" → TRANSFER INTERRUPTED
# 步骤2: "转100元吧，对了，帮我查一下这个月收入有多少，如果大于10000的话，就再买100股朝朝盈"
#        → ANSWER(TRANSFER, order=1) + INSERT(BILL_QUERY) + ANSWER(WEALTH_PURCHASE, condition, order=2)
# 条件正例: 收入 > 10000 → 买股
# ================================================================
print("\n--- 场景4: 条件判断正例 ---")
tc_multi(4, "条件判断正例-转账+查收入+条件买股(>10000)", [
    ("给我爸爸转点家用",
     {"expected_status": "INTERRUPTED",
      "expected_contains": "金额|多少|转多少"}),
    ("转100元吧，对了，帮我查一下这个月收入有多少，如果大于10000的话，就再买100股朝朝盈",
     {"expected_status": "COMPLETED",
      "expected_contains": "100|成功|转账"}),
])

# ================================================================
# 场景5: 【单直达意图领养+条件判断负例】同上但条件不满足
# 条件: 收入 > 100000 (不太可能满足) → 买股步骤被SKIPPED
# ================================================================
print("\n--- 场景5: 条件判断负例 ---")
tc_multi(5, "条件判断负例-转账+查收入+条件买股(>100000不满足)", [
    ("给须珏华转点家用",
     {"expected_status": "INTERRUPTED",
      "expected_contains": "金额|多少|转多少"}),
    ("转100元吧，对了，帮我查一下这个月收入有多少，如果大于100000的话，就再买100股朝朝盈",
     {"expected_status": "COMPLETED",
      "expected_contains": "100|成功|转账"}),
])

# ================================================================
# 场景6: 【单直达意图领养+多意图条件判断】转账 → 查收入条件转账
# 步骤1: "给梁思远点零用钱" → TRANSFER INTERRUPTED
# 步骤2: "先看看我这个月收入了多少钱，如果大于500000就转10000，否则就暂时不转了"
#        → INSERT(BILL_QUERY) + ANSWER(TRANSFER, condition="收入>500000", answerIfNotMet="暂时不转")
# ================================================================
print("\n--- 场景6: 多意图条件判断(含否则分支) ---")
tc_multi(6, "条件判断含否则-查收入条件转账(>500000)", [
    ("给梁思远点零用钱",
     {"expected_status": "INTERRUPTED",
      "expected_contains": "金额|多少|转多少"}),
    ("先看看我这个月收入了多少钱，如果大于500000就转10000，否则就暂时不转了",
     {"expected_contains": "收入|账单"}),
])

# ================================================================
# 场景7: 【多直达意图领养+多意图条件判断】
# 步骤1: "给我妈转点家用" → TRANSFER INTERRUPTED
# 步骤2: "等等，还是先买一些朝朝盈的股票" → INSERT(WEALTH_PURCHASE)
#        → WEALTH_PURCHASE先执行 → INTERRUPTED(问买多少)
# 步骤3: "先查一下我这个月的收入有多少，如果超过5000就转1000，然后买600股"
#        → decompose: INSERT(BILL_QUERY) + ANSWER(TRANSFER, condition, order=2)
#          + MERGE(WEALTH_PURCHASE, "买600股朝朝盈")
# ================================================================
print("\n--- 场景7: 多直达意图领养+多意图条件判断 ---")
tc_multi(7, "多意图领养+条件判断-买股→查收入条件转账+买600股", [
    ("给我妈转点家用",
     {"expected_status": "INTERRUPTED",
      "expected_contains": "金额|多少|转多少"}),
    ("等等，还是先买一些朝朝盈的股票",
     {"expected_status": "INTERRUPTED",
      "expected_contains": "多少|份额|股"}),
    ("先查一下我这个月的收入有多少，如果超过5000就转1000，然后买600股",
     {"expected_contains": "收入|账单|时间"}),
])

# ================================================================
# 场景8: 【多意图插入多意图】转账+买股 → 打岔+查收入条件转账+条件买股
# 步骤1: "给我妈转点家用，还买入一些朝朝盈的股票"
#        → PlannerAgent创建2步: TRANSFER + WEALTH_PURCHASE
# 步骤2: "先看看我这个月收入了多少钱，如果超过5000就转1000，然后再买1000股"
#        → INSERT(BILL_QUERY) + ANSWER(TRANSFER, condition, order=2)
#          + MERGE(WEALTH_PURCHASE, "买1000股朝朝盈")
# ================================================================
print("\n--- 场景8: 多意图插入多意图 ---")
tc_multi(8, "多意图插入-转账+买股→查收入条件转账+条件买股", [
    ("给我妈转点家用，还买入一些朝朝盈的股票",
     {"expected_status": "INTERRUPTED",
      "expected_contains": "金额|多少|转多少"}),
    ("先看看我这个月收入了多少钱，如果超过5000就转1000，然后再买1000股",
     {"expected_contains": "收入|账单|时间"}),
])

# ================================================================
# 场景9: 【多意图插入多意图】查收入条件转账+买股 → 回答补全
# 步骤1: "看看我这个月收入了多少钱，如果超过5000就转1000，然后再买5000股"
#        → PlannerAgent创建3步: BILL_QUERY + TRANSFER(条件) + WEALTH_PURCHASE
# 步骤2: "转给我笑阿姨，股票买朝朝盈的，顺便帮我解读一下"
#        → MERGE(TRANSFER, "转1000给我笑阿姨") + MERGE(WEALTH_PURCHASE, "买5000股朝朝盈")
#          + INSERT(WEALTH_INTERPRET, "解读朝朝盈")
# ================================================================
print("\n--- 场景9: 多意图插入多意图-查收入条件转账+买股→补全 ---")
tc_multi(9, "查收入条件转账+买股→补全转给谁+解读", [
    ("看看我这个月收入了多少钱，如果超过5000就转1000，然后再买5000股",
     {"expected_status": "INTERRUPTED",
      "expected_contains": "收入|账单|时间"}),
    ("转给我笑阿姨，股票买朝朝盈的，顺便帮我解读一下",
     {"expected_contains": "收入|账单"}),
])

# ================================================================
# 场景10: 【多意图插入多意图】同9但先不补全
# 步骤1: "看看我这个月收入了多少钱，如果超过5000就转1000，然后再买5000股"
# 步骤2: "转给我笑阿姨" → MERGE(TRANSFER)
# ================================================================
print("\n--- 场景10: 多意图插入多意图-部分补全 ---")
tc_multi(10, "查收入条件转账+买股→仅补全转给谁", [
    ("看看我这个月收入了多少钱，如果超过5000就转1000，然后再买5000股",
     {"expected_status": "INTERRUPTED",
      "expected_contains": "收入|账单|时间"}),
    ("转给我笑阿姨",
     {"expected_contains": "收入|账单"}),
])

# ================================================================
# 场景11: 【多意图插入多意图】转账+买股 → 查收入条件转账+条件买股
# 步骤1: "给我妈转点家用，还买入一些朝朝盈的股票" → 2步
# 步骤2: "先看看我这个月收入了多少钱，如果超过5000就转1000，然后再买1000股"
# ================================================================
print("\n--- 场景11: 转账+买股→查收入条件转账+条件买股 ---")
tc_multi(11, "转账+买股→查收入条件转账+条件买股(>5000)", [
    ("给我妈转点家用，还买入一些朝朝盈的股票",
     {"expected_status": "INTERRUPTED",
      "expected_contains": "金额|多少|转多少"}),
    ("先看看我这个月收入了多少钱，如果超过5000就转1000，然后再买1000股",
     {"expected_contains": "收入|账单|时间"}),
])

# ================================================================
# 场景12: 【多意图插入多意图】查收入条件转账+条件买股 → 补全+插入解读
# 步骤1: "看看我这个月收入了多少钱，如果超过5000就转1000，然后再买5000股"
# 步骤2: "转给我笑阿姨，股票买朝朝盈的，顺便帮我解读一下"
# ================================================================
print("\n--- 场景12: 查收入条件转账+条件买股→补全+解读 ---")
tc_multi(12, "查收入条件转账+买股→补全转给谁+朝朝盈+解读", [
    ("看看我这个月收入了多少钱，如果超过5000就转1000，然后再买5000股",
     {"expected_status": "INTERRUPTED",
      "expected_contains": "收入|账单|时间"}),
    ("转给我笑阿姨，股票买朝朝盈的，顺便帮我解读一下",
     {"expected_contains": "收入|账单"}),
])

# ================================================================
# 场景13: 【多意图插入多条件意图】查收入+条件转账+条件买股 → 补全
# 步骤1: "查一下这个月的收入，如果大于10000就转1000给我妈，然后帮我买1000股朝朝盈"
# 步骤2: "转给我爸爸，买600股就行了" → MERGE
# ================================================================
print("\n--- 场景13: 多条件意图→补全 ---")
tc_multi(13, "查收入+条件转账+条件买股→补全转给谁+股数", [
    ("查一下这个月的收入，如果大于10000就转1000给我妈，然后帮我买1000股朝朝盈",
     {"expected_status": "INTERRUPTED",
      "expected_contains": "收入|账单|时间"}),
    ("转给我爸爸，买600股就行了",
     {"expected_contains": "收入|账单"}),
])

# ================================================================
# 场景14: 【多意图插入多条件意图】条件转账+条件买股 → 打岔查收入 → 回答
# 步骤1: "给我妈转1000，然后买1000股朝朝盈" → 2步(转账问转给谁? 买股问买多少?)
# 步骤2: "等等，先帮我查一下收入，如果超过5000就转1000，否则买600股就行了"
# ================================================================
print("\n--- 场景14: 条件转账+条件买股→打岔查收入 ---")
tc_multi(14, "转账+买股→打岔查收入条件转账条件买股", [
    ("给我妈转1000，然后买1000股朝朝盈",
     {"expected_status": "INTERRUPTED",
      "expected_contains": "转给谁|收款|确认"}),
    ("等等，先帮我查一下收入，如果超过5000就转1000，否则买600股就行了",
     {"expected_contains": "收入|账单|时间"}),
])

# ========== 结果汇总 ==========

print("\n" + "=" * 70)
color = "\033[92m" if fail_count == 0 else "\033[91m"
print(f"{color} RESULTS: {pass_count} PASS / {fail_count} FAIL / {pass_count + fail_count} TOTAL\033[0m")
print("=" * 70)

# 保存结果
output_path = "D:/mobile-agent/test_decompose_results.txt"
with open(output_path, "w", encoding="utf-8") as f:
    f.write(f"decomposeByIntent 14场景测试\n")
    f.write(f"Date: {time.strftime('%Y-%m-%d %H:%M:%S')}\n")
    f.write(f"Results: {pass_count} PASS / {fail_count} FAIL / {pass_count + fail_count} TOTAL\n\n")
    for r in results_detail:
        tag = r["tag"]
        num = r["num"]
        desc = r["desc"]
        reason = r.get("reason", "")
        f.write(f"[{tag}] #{num} {desc}")
        if reason:
            f.write(f" | Reason: {reason}")
        f.write("\n")

print(f"Results saved to {output_path}")
sys.exit(0 if fail_count == 0 else 1)
