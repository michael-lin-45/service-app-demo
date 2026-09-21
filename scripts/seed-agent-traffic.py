#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""seed-agent-traffic.py — 给被测 Agent 灌一批覆盖多意图的真实流量。

为什么必须有这个脚本（不是"顺手造点数据"）：
  受治理指标面是**懒创建**的 —— `MicrometerMetricRecorder` 的潜在计量器一律
  `computeIfAbsent`，**首次记录时才注册到 MeterRegistry**；而 Prometheus 侧
  `recording-rules.yml` 的每条 `expr` 又硬要求 `ai_metric_id!=""`。
  两条合起来的后果：**App 起来了但没人用过 ⇒ 受治理面一条序列都没有**，
  `/v2/overview` 的 44 项 AVAILABLE 会**全部 `NO_DATA`**、`dataReadiness.withValue=0`、
  `topInsights` 恒空，而 Prometheus 本身是活的、录制规则也在正常评估。
  ⇒ 任何「断言真实值」的洞察 E2E 若不在**灌流量之后**跑，只能记 `BLOCKED_ENV`。

一击判据（不必改任何配置）：把 Collector `http://127.0.0.1:9464/metrics` 的序列
  按「是否带 `ai_metric_id`」分成两族 ——
    两族并存 ⇒ 链路正常、只是缺流量（跑本脚本即可）；
    带 id 那族为空 ⇒ 才是链路/配置问题（别先改配置）。

用法：
    python scripts/seed-agent-traffic.py                    # 默认 16 条多意图
    python scripts/seed-agent-traffic.py --base http://127.0.0.1:8080
    python scripts/seed-agent-traffic.py --rounds 3         # 同一批打 3 轮（抬高样本量）
    python scripts/seed-agent-traffic.py --wait 120         # 打完等 OTLP 落地并复检

★ 只打本机 Agent，不触达云端。云端已对外体验，未经明示不得改动/重启云上服务。
"""
import argparse
import json
import sys
import time
import urllib.request

OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))

# 覆盖：账户查询 / 持仓 / 产品推荐 / 筛选 / 产品解读 / 转账（含缺参） / 活动 / 闲聊 / 账单 / 多轮追问
CASES = [
    ("seed-a1", "查询我的账户余额"),
    ("seed-a2", "查一下我的持仓明细"),
    ("seed-b1", "推荐几款稳健型理财产品"),
    ("seed-b2", "有什么好的基金推荐"),
    ("seed-b3", "帮我筛选一下低风险的理财"),
    ("seed-b4", "解释一下稳利宝这个产品"),
    ("seed-c1", "我想转账"),
    ("seed-c2", "帮我转 100 元给张三"),
    ("seed-d1", "今天有什么优惠活动"),
    ("seed-d2", "最近有什么新活动"),
    ("seed-e1", "你好"),
    ("seed-e2", "你能做什么"),
    ("seed-f1", "我的信用卡账单是多少"),
    ("seed-f2", "最近的消费记录"),
    ("seed-g1", "推荐几款理财产品"),
    ("seed-g1", "第一个产品详细说说"),
]


def post(base, sid, message, timeout=180):
    url = "%s/api/bank/chat?sessionId=%s" % (base.rstrip("/"), sid)
    req = urllib.request.Request(url, method="POST")
    req.add_header("Content-Type", "application/json")
    started = time.time()
    try:
        with OPENER.open(req, json.dumps({"message": message}).encode("utf-8"), timeout=timeout) as resp:
            return resp.status, time.time() - started, resp.read().decode("utf-8", "replace")
    except Exception as exc:  # noqa: BLE001 - 单条失败不影响整批
        return None, time.time() - started, repr(exc)


def ai_metric_id_series(base):
    """复检：Collector 9464 里带 ai_metric_id 的序列行数（0 = 受治理面仍空）。"""
    with OPENER.open("%s/metrics" % base.rstrip("/"), timeout=30) as resp:
        return resp.read().decode("utf-8", "replace").count("ai_metric_id")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default="http://127.0.0.1:8080", help="被测 Agent 基址")
    ap.add_argument("--collector", default="http://127.0.0.1:9464", help="Collector Prometheus 导出端点")
    ap.add_argument("--rounds", type=int, default=1, help="把整批打几轮（抬高样本量）")
    ap.add_argument("--wait", type=int, default=0, help="打完后等待/轮询秒数（0 = 不等）")
    ap.add_argument("--tag", default="", help="会话 ID 前缀，便于与其它轮次区分")
    ns = ap.parse_args()

    total = ok = 0
    for rnd in range(1, ns.rounds + 1):
        for i, (sid, msg) in enumerate(CASES, 1):
            code, secs, body = post(ns.base, ns.tag + sid, msg)
            status = ""
            try:
                status = json.loads(body).get("status") or ""
            except Exception:  # noqa: BLE001
                status = "-"
            total += 1
            if code == 200:
                ok += 1
            print("[r%d %2d/%d] %-12s %-24s -> %s %s %.1fs" % (
                rnd, i, len(CASES), sid, msg, code, status, secs))
            sys.stdout.flush()

    print("-" * 72)
    print("成功 %d / %d" % (ok, total))

    if ns.wait > 0:
        deadline = time.time() + ns.wait
        while time.time() < deadline:
            n = ai_metric_id_series(ns.collector)
            print("[%s] Collector 带 ai_metric_id 的序列行数 = %d" % (time.strftime("%H:%M:%S"), n))
            sys.stdout.flush()
            if n > 0:
                print("★ 受治理面已有点。接下来等一轮录制规则评估（interval 15s）后查 /v2/overview 的 dataReadiness.withValue。")
                break
            time.sleep(20)
        else:
            print("★ 超时仍未出现 ai_metric_id —— 该走链路/配置排查（见本文件顶部的一击判据），不要再灌流量。")

    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
