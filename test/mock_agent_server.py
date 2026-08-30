#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
mock_agent_server.py — 轻量被测Agent模拟器 (仅用于离线自测下发脚本)

行为: 模拟 POST /api/bank/chat?sessionId=xxx 的 WorkflowOutput JSON 响应,
按关键词粗略映射意图并支持转账/购买二轮确认(INTERRUPTED→COMPLETED),
响应体格式与真实 Spring Boot 端(BankController→WorkflowOutput)一致:
    {"status","intent","content"/"question","errorMessage"}

用法:
    python mock_agent_server.py [--port 18080]
配合业务下发脚本:
    python business_seed.py --count 5 --base-url http://127.0.0.1:18080/api/bank/chat
"""

import argparse
import json
import re
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse

# 简易会话内挂起状态: sessionId -> intent (等待确认)
PENDING = {}


def classify(msg):
    """按确定性关键词粗分类, 模拟 L0/L1 路由结果"""
    m = msg.strip()
    if re.fullmatch(r"(确认|好的|是的|对|继续|可以|取消|算了|不转了)", m):
        return None  # 属于上一轮的应答
    if "消歧" in m or m == "我想看看理财":
        return "DISAMBIGUATION"
    if any(k in m for k in ("贷款", "信用卡", "积分", "挂失", "开户", "存款")):
        return "UNSUPPORTED"
    if any(k in m for k in ("你好", "天气", "谢谢")):
        return "CHAT"
    if "行情" in m or "大盘" in m:
        return "WEALTH_MARKET_INSIGHT"
    if "规划报告" in m or "理财规划" in m:
        return "ORCHESTRATION"
    if "资产" in m and ("分析" in m or "配置" in m):
        return "ACCOUNT_ASSET_ANALYSIS"
    if "评估" in m or "问卷" in m:
        return "WEALTH_RISK_ASSESSMENT"
    if any(k in m for k in ("对比", "比较")):
        return "WEALTH_PORTFOLIO_COMPARE"
    if any(k in m for k in ("买", "申购")):
        return "WEALTH_PURCHASE"
    if any(k in m for k in ("解读", "怎么样")):
        return "WEALTH_INTERPRET"
    if any(k in m for k in ("推荐", "建议")):
        return "WEALTH_RECOMMEND"
    if any(k in m for k in ("筛选", "有哪些", "列一下")):
        return "WEALTH_FILTER"
    if any(k in m for k in ("余额", "总资产", "持仓")):
        return "BILL_ACCOUNT_QUERY"
    if any(k in m for k in ("账单", "流水", "消费", "花了")):
        return "BILL_QUERY"
    if any(k in m for k in ("转账", "转钱", "汇款", "打款", "转到")):
        return "TRANSFER"
    return "CHAT"


class MockAgent(BaseHTTPRequestHandler):

    def _json(self, payload):
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_POST(self):
        parsed = urlparse(self.path)
        if not parsed.path.startswith("/api/bank/chat"):
            self._json({"status": "ERROR", "errorMessage": "unknown path"})
            return
        qs = dict(p.split("=", 1) for p in parsed.query.split("&") if "=" in p)
        session_id = qs.get("sessionId", "unknown")

        length = int(self.headers.get("Content-Length") or 0)
        try:
            req = json.loads(self.rfile.read(length).decode("utf-8"))
        except Exception:
            self._json({"timestamp": "...", "status": 400,
                        "error": "Bad Request"})
            return

        message = (req.get("message") or "").strip()
        if not message:
            self._json({"status": "ERROR",
                        "errorMessage": "Message cannot be empty"})
            return

        time.sleep(0.15)  # 模拟处理延迟

        # 有挂起的写操作等待二轮应答
        pend = PENDING.get(session_id)
        if pend in ("TRANSFER", "WEALTH_PURCHASE"):
            if re.search(r"确认|好的|是的|对|继续|可以", message):
                PENDING.pop(session_id, None)
                self._json({"status": "COMPLETED", "intent": pend,
                            "content": "%s成功：%s" % (
                                "转账" if pend == "TRANSFER" else "购买", message)})
                return
            if re.search(r"取消|算了|不转了|不要了", message):
                PENDING.pop(session_id, None)
                self._json({"status": "COMPLETED", "intent": pend,
                            "content": "已取消本次操作。"})
                return
            # 其他输入继续按意图路由处理
            intent = classify(message)
        else:
            intent = classify(message)

        if intent == "TRANSFER":
            PENDING[session_id] = "TRANSFER"
            self._json({"status": "INTERRUPTED", "intent": "TRANSFER",
                        "question": "请确认是否执行本次转账？回复\"确认\"或\"取消\"。"})
        elif intent == "WEALTH_PURCHASE":
            PENDING[session_id] = "WEALTH_PURCHASE"
            self._json({"status": "INTERRUPTED", "intent": "WEALTH_PURCHASE",
                        "question": "请确认购买信息：金额/份额无误后回复\"确认\"。"})
        elif intent == "DISAMBIGUATION":
            self._json({"status": "DISAMBIGUATION",
                        "question": "请问您需要筛选理财产品、个性化投资推荐还是产品解读？",
                        "candidateIntents": ["WEALTH_FILTER",
                                             "WEALTH_RECOMMEND",
                                             "WEALTH_INTERPRET"]})
        elif intent == "UNSUPPORTED":
            feature = next((k for k in ("贷款", "信用卡", "积分", "挂失", "开户", "存款")
                            if k in message), "该")
            self._json({"status": "COMPLETED", "intent": "UNSUPPORTED",
                        "content": "%s功能暂不支持。" % feature})
        else:
            fake = {
                "BILL_QUERY": "本月支出合计 3,240.50 元，收入 12,000.00 元。",
                "BILL_ACCOUNT_QUERY": "可用余额 58,320.18 元；总资产 128,650 元。",
                "WEALTH_FILTER": "为您筛选出：朝朝盈、稳利宝货币基金、科技成长基金…",
                "WEALTH_RECOMMEND": "根据您的风险偏好，建议：40%债券+30%混合+30%货币基金。",
                "WEALTH_INTERPRET": "【产品解读】风险等级、历史业绩、费用结构如下…",
                "WEALTH_PORTFOLIO_COMPARE": "对比结果：收益、风险、期限、流动性多维对比表…",
                "WEALTH_RISK_ASSESSMENT": "Q1: 您的年龄段是？A.25岁以下 B.26-45岁…",
                "WEALTH_MARKET_INSIGHT": "今日市场摘要：上证指数 +0.42%…",
                "ACCOUNT_ASSET_ANALYSIS": "近3个月资产分析：储蓄率32%…",
                "ORCHESTRATION": "理财规划报告：结合风险评估与市场行情生成如下计划…",
                "CHAT": "您好！我是手机银行AI助手，可以帮您办理转账、查账单、买理财等。",
                "ERROR_HINT": "",
            }.get(intent, "已为您完成操作，感谢使用。")
            self._json({"status": "COMPLETED", "intent": intent,
                        "content": fake})

    def log_message(self, fmt, *args):  # 安静模式
        pass


def main():
    ap = argparse.ArgumentParser(description="轻量被测Agent模拟器")
    ap.add_argument("--port", type=int, default=18080)
    args = ap.parse_args()
    srv = ThreadingHTTPServer(("127.0.0.1", args.port), MockAgent)
    print("[mock-agent] listening on http://127.0.0.1:%d/api/bank/chat" % args.port)
    srv.serve_forever()


if __name__ == "__main__":
    main()
