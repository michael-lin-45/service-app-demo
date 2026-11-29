#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""共享数据库访问工具——所有脚本 import 此模块"""

import sqlite3
import os
import json
import sys
from contextlib import contextmanager
from pathlib import Path

DB_ENV = "WORKFLOW_BANK_ACCOUNT_DB"


def _resolve_db_path():
    raw = os.environ.get(DB_ENV, "").strip()
    if not raw:
        return Path(__file__).resolve().parent / "db" / "customer_risk.db"
    path = Path(raw)
    if not path.is_absolute():
        raise ValueError(f"{DB_ENV} requires an absolute path")
    return path


DB_PATH = _resolve_db_path()


@contextmanager
def get_db():
    # Keep existing write-capable demo operations, but never create a missing selected database.
    conn = sqlite3.connect(DB_PATH.as_uri() + "?mode=rw", uri=True)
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
