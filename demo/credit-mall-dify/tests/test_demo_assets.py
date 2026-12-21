"""Assets for the Dify carrier demo. Requires PyYAML."""

from __future__ import annotations

import importlib.util
import sys
import unittest
from pathlib import Path

DEMO = Path(__file__).resolve().parents[1]
CHATFLOW = DEMO / "chatflow.yml"
COMPOSE = DEMO / "docker-compose.dify.yml"
READONLY_SQL = DEMO / "initdb" / "10-readonly.sql"
GATEWAY = DEMO / "gateway_stub.py"

import yaml


def _load_module(name: str, path: Path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    spec.loader.exec_module(module)
    return module


class ChatflowTest(unittest.TestCase):
    def test_valid_yaml_with_no_dangling_edges(self):
        doc = yaml.safe_load(CHATFLOW.read_text(encoding="utf-8"))
        graph = doc["workflow"]["graph"]
        ids = {node["id"] for node in graph["nodes"]}
        for edge in graph["edges"]:
            self.assertIn(edge["source"], ids)
            self.assertIn(edge["target"], ids)

    def test_covers_llm_retriever_tool_and_conditional(self):
        doc = yaml.safe_load(CHATFLOW.read_text(encoding="utf-8"))
        types = {node["data"]["type"] for node in doc["workflow"]["graph"]["nodes"]}
        for needed in ("llm", "knowledge-retrieval", "tool", "if-else"):
            self.assertIn(needed, types)

    def test_branch_edges_use_real_case_ids(self):
        doc = yaml.safe_load(CHATFLOW.read_text(encoding="utf-8"))
        graph = doc["workflow"]["graph"]
        case_ids = {
            case["case_id"]
            for node in graph["nodes"]
            if node["data"]["type"] == "if-else"
            for case in node["data"]["cases"]
        }
        handles = {edge["sourceHandle"] for edge in graph["edges"] if edge["source"] == "branch"}
        self.assertEqual(handles, case_ids)


class ComposeTest(unittest.TestCase):
    def setUp(self):
        self.text = COMPOSE.read_text(encoding="utf-8")

    def test_version_is_pinned(self):
        self.assertIn("langgenius/dify-api:1.17.1", self.text)
        self.assertNotIn("langgenius/dify-api:latest", self.text)

    def test_sampling_is_forced_to_one(self):
        self.assertIn("OTEL_SAMPLING_RATE: '1.0'", self.text)
        self.assertIn("ENABLE_OTEL: 'true'", self.text)

    def test_pg_bind_defaults_to_loopback(self):
        # 默认只绑回环；远程拉数据须显式 DIFY_PG_BIND=0.0.0.0 + 防火墙白名单。
        self.assertIn("${DIFY_PG_BIND:-127.0.0.1}:5433:5432", self.text)

    def test_linux_host_gateway_is_mapped(self):
        # Linux 上 host.docker.internal 不自动解析 ⇒ 必须显式 extra_hosts。
        self.assertGreaterEqual(self.text.count("host.docker.internal:host-gateway"), 2)

    def test_migration_enabled_on_api(self):
        # 1.17.x 的 /entrypoint.sh 只在 MIGRATION_ENABLED == "true" 时跑
        # `flask upgrade-db`；漏设则迁移被静默跳过、四表永不创建
        # （2026-10-05 云端实测：public 表数 0、alembic_version 缺失）。
        self.assertIn("MIGRATION_ENABLED: 'true'", self.text)

    def test_worker_amounts_pinned_for_small_host(self):
        # 4C4G 机器：Dify 默认按 CPU 开进程，4 核会开 4×gunicorn + 4×celery ⇒ 内存爆。
        # 必须显式钉为 1；不得出现任何 >1 的 worker 数写法。
        self.assertIn("SERVER_WORKER_AMOUNT: '1'", self.text)
        self.assertIn("CELERY_WORKER_AMOUNT: '1'", self.text)
        for bad in ("SERVER_WORKER_AMOUNT: '2'", "SERVER_WORKER_AMOUNT: '4'",
                    "CELERY_WORKER_AMOUNT: '2'", "CELERY_WORKER_AMOUNT: '4'"):
            self.assertNotIn(bad, self.text)

    def test_every_service_has_mem_limit(self):
        # 每个长驻服务都要有内存上限，避免单容器吃光整机内存并连累 db。
        self.assertGreaterEqual(self.text.count("mem_limit:"), 4)


class LighthouseEnvTest(unittest.TestCase):
    def setUp(self):
        self.text = (DEMO / ".env.lighthouse.example").read_text(encoding="utf-8")

    def test_public_urls_are_placeholders_not_loopback(self):
        self.assertIn("DIFY_CONSOLE_API_URL=http://<公网IP>", self.text)
        self.assertIn("DIFY_APP_API_URL=http://<公网IP>", self.text)

    def test_binds_are_exposed_for_remote_access(self):
        self.assertIn("DIFY_WEB_BIND=0.0.0.0", self.text)
        self.assertIn("DIFY_API_BIND=0.0.0.0", self.text)

    def test_secrets_must_be_provided(self):
        compose = COMPOSE.read_text(encoding="utf-8")
        for name, uses in (("DIFY_DB_PASSWORD", 3), ("DIFY_SECRET_KEY", 2)):
            self.assertIn(name + "=", self.text.splitlines())
            self.assertEqual(compose.count("$" + "{" + name + ":?"), uses)
            self.assertNotIn("$" + "{" + name + ":-", compose)

    def test_pg_bind_stays_loopback_by_default(self):
        self.assertIn("DIFY_PG_BIND=127.0.0.1", self.text)


class ReadonlyAccountTest(unittest.TestCase):
    def test_no_static_exporter_login(self):
        sql = READONLY_SQL.read_text(encoding="utf-8")
        self.assertIn("CREATE ROLE dify_readonly LOGIN PASSWORD NULL;", sql)
        self.assertNotRegex(sql, r"(?i)password\s*'")

    def test_default_readonly_and_select_only(self):
        sql = READONLY_SQL.read_text(encoding="utf-8")
        self.assertIn("default_transaction_read_only = on", sql)
        self.assertIn("GRANT SELECT", sql)
        for forbidden in ("GRANT INSERT", "GRANT UPDATE", "GRANT DELETE", "GRANT ALL"):
            self.assertNotIn(forbidden, sql)


class GatewayStubTest(unittest.TestCase):
    def test_selftest_passes(self):
        module = _load_module("credit_mall_dify_gateway_stub", GATEWAY)
        self.assertEqual(module.selftest(), 0)

    def test_unmapped_never_uses_conversation_as_session(self):
        module = _load_module("credit_mall_dify_gateway_stub2", GATEWAY)
        sessions = module.SessionMap()
        gateway = module.Gateway(module.FakeTransport(), sessions)
        result = gateway.handle("查余额", user_id="U-9")
        self.assertNotEqual(result["biz_session_id"], result["conversation_id"])
        self.assertTrue(result["biz_session_id"].startswith("sess-"))


if __name__ == "__main__":
    unittest.main()
