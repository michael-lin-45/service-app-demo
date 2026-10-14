#!/usr/bin/env python3
"""Drive the five-service SUT through A2A (SendStreamingMessage) and print task state + assistant text.

Bypasses the system HTTP proxy by using http.client (direct connect to 127.0.0.1).
Usage: python verify_mock.py "查询余额" "给张三转账100元" ...
"""
import http.client
import json
import logging
import sys
import uuid

logging.basicConfig(level=logging.INFO, format="%(message)s", stream=sys.stdout)  # NOSONAR(S4792)

BASE_HOST = "127.0.0.1"
BASE_PORT = 18200


def drive(user_text, context_id=None, task_id=None):
    context_id = context_id or "ctx-" + uuid.uuid4().hex[:8]
    payload = {
        "jsonrpc": "2.0",
        "id": str(uuid.uuid4()),
        "method": "SendStreamingMessage",
        "params": {
            "message": {
                "role": "ROLE_USER",
                "messageId": "m-" + uuid.uuid4().hex[:8],
                "contextId": context_id,
                "parts": [{"text": user_text}],
            }
        },
    }
    if task_id:
        payload["params"]["message"]["taskId"] = task_id

    body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    conn = http.client.HTTPConnection(BASE_HOST, BASE_PORT, timeout=300)
    conn.request("POST", "/a2a/", body=body, headers={
        "Content-Type": "application/json",
        "Accept": "text/event-stream",
    })
    resp = conn.getresponse()
    state = None
    task = None
    text = []
    for raw in resp:
        line = raw.decode("utf-8", "replace").rstrip("\n")
        if not line.startswith("data:"):
            continue
        data = line[5:].strip()
        if not data:
            continue
        try:
            ev = json.loads(data)
        except json.JSONDecodeError:
            continue
        result = ev.get("result") or {}
        su = result.get("statusUpdate") or {}
        if su.get("status", {}).get("state"):
            state = su["status"]["state"]
        if su.get("taskId"):
            task = su["taskId"]
        au = result.get("artifactUpdate") or {}
        if au.get("taskId"):
            task = au["taskId"]
        artifact = au.get("artifact") or {}
        for part in artifact.get("parts", []) or []:
            if "text" in part:
                text.append(part["text"])
    conn.close()
    return {"state": state, "taskId": task, "text": "".join(text), "ctx": context_id}


def main():
    cases = sys.argv[1:] or ["查询我的账户余额"]
    for c in cases:
        r = drive(c)
        logging.info("\n=== [%s] ===", c)
        logging.info("  state   = %s", r['state'])
        logging.info("  taskId  = %s", r['taskId'])
        if r["text"]:
            logging.info("  text    = %s", r['text'][:400])


if __name__ == "__main__":
    main()