import re
import unittest
from pathlib import Path

COMPOSE = Path(__file__).resolve().parents[1] / "docker-compose.dify.yml"


def _compose_text() -> str:
    return COMPOSE.read_text(encoding="utf-8")


def _image_tags(text: str) -> list[str]:
    return re.findall(r"^\s*image:\s*(\S+)\s*$", text, re.M)


class GD0VersionLockTest(unittest.TestCase):
    def test_the_compose_exists_and_pins_the_api_image(self):
        self.assertTrue(COMPOSE.exists(), f"missing {COMPOSE}")
        tags = _image_tags(_compose_text())
        self.assertIn("langgenius/dify-api:1.17.1", tags)

    def test_no_floating_tags(self):
        """版本锁的意义就在于没有 `latest` —— 漂了就等于没锁。"""
        for tag in _image_tags(_compose_text()):
            self.assertNotIn(":latest", tag, f"floating tag: {tag}")
            self.assertTrue(re.search(r":[\w.\-]+$", tag), f"untagged image: {tag}")

    def test_all_dify_images_share_one_patch_version(self):
        """api / worker / web 必须是同一个补丁版本，混版会出难查的行为差异。"""
        versions = {
            tag.rsplit(":", 1)[1]
            for tag in _image_tags(_compose_text())
            if tag.startswith("langgenius/dify-")
        }
        self.assertEqual(len(versions), 1, f"mixed Dify versions: {sorted(versions)}")
        self.assertEqual(versions.pop(), "1.17.1")

    def test_migration_enabled_is_set_because_tables_are_never_created_without_it(self):
        """★ 1.17.x 的 entrypoint 只在它为 true 时才跑迁移；漏设则四表永不建。"""
        text = _compose_text()
        self.assertRegex(text, r"MIGRATION_ENABLED:\s*['\"]?true['\"]?")
