#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""共享数据库访问工具——所有脚本 import 此模块

库路径必须与 Java 侧（AccountTruthProvider）指向同一份文件：
  1) 环境变量 WORKFLOW_BANK_ACCOUNT_DB（对应 Java 系统属性 workflow.bank.account.db）
  2) 脚本相邻 db/customer_risk.db（开发期兜底）
显式配置时它就是唯一权威路径，且原始值必须是完整绝对路径（相对路径直接拒绝，
不按 cwd 变换）；文件不存在时直接报错，不会静默新建空库、也不回落到脚本相邻副本。
"""

import sqlite3
import os
import json
import sys
from contextlib import contextmanager
from pathlib import Path

DB_ENV = "WORKFLOW_BANK_ACCOUNT_DB"


def _resolve_db_path():
    """解析账户库绝对路径。

    显式配置必须是原始值即为完整绝对路径；相对路径、盘符相对（C:foo.db）与
    根相对（\\foo.db）一律拒绝，且不回落到脚本相邻副本。此前 os.path.abspath
    会按当前工作目录变换相对路径，导致 Java 两栈与 Python 子进程在不同 cwd 下
    读到不同的库文件。
    """
    raw = os.environ.get(DB_ENV, "").strip()
    if not raw:
        return os.path.normpath(os.path.join(
            os.path.dirname(os.path.abspath(__file__)), "db", "customer_risk.db"))
    if not Path(raw).is_absolute():
        raise RuntimeError(
            f"{DB_ENV} 必须是完整绝对路径（当前值：{raw!r}）；"
            "拒绝按当前工作目录解析，也不回落到脚本相邻库，避免两栈读到不同副本"
        )
    return os.path.normpath(raw)


DB_PATH = _resolve_db_path()


@contextmanager
def get_db():
    if not os.path.isfile(DB_PATH):
        raise FileNotFoundError(f"账户库不存在: {DB_PATH}（检查 {DB_ENV} 或脚本相邻 db/customer_risk.db）")
    # Retain writes for an existing demo database while refusing to create a missing file.
    conn = sqlite3.connect(Path(DB_PATH).as_uri() + "?mode=rw", uri=True)
    conn.row_factory = sqlite3.Row
    try:
        yield conn
        conn.commit()
    except Exception:
        conn.rollback()
        raise
    finally:
        conn.close()


def output(data, state_updates=None, error=None):
    """输出标准 JSON 响应到 stdout（UTF-8）"""
    result = {"success": error is None, "data": data, "stateUpdates": state_updates or {}, "error": error}
    sys.stdout.buffer.write(json.dumps(result, ensure_ascii=False).encode('utf-8'))
    sys.stdout.buffer.write(b'\n')


def output_error(code, message):
    """输出错误响应"""
    output({}, {}, {"code": code, "message": message})
