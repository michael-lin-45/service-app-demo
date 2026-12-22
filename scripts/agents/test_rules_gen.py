"""Tests for drift detection and safe initial deployment; no business tests."""
import contextlib
import importlib.util
import io
import json
from pathlib import Path
import shutil
import tempfile
import unittest

SPEC = importlib.util.spec_from_file_location("rules_gen", Path(__file__).with_name("rules_gen.py"))
gen = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(gen)
ROOT = Path(__file__).resolve().parents[2]

class RuleGenerationTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.source = Path(self.tmp.name) / "source"
        self.target = Path(self.tmp.name) / "target"
        self.target.mkdir()
        shutil.copytree(ROOT / "docs/agents/src", self.source / "docs/agents/src")
        shutil.copytree(ROOT / "docs/agents/references", self.source / "docs/agents/references")
        shutil.copy2(ROOT / "docs/agents/rules.json", self.source / "docs/agents/rules.json")
        (self.source / "scripts/agents").mkdir(parents=True)
        shutil.copy2(ROOT / "scripts/agents/rules_gen.py", self.source / "scripts/agents/rules_gen.py")

        # Only the multi-profile generator tests need the other repository's units.
        # Never fill missing common or native sources, or write fixtures into the checkout.
        for name in ["06-obs-project.md", "14-obs-entry.md"]:
            unit = self.source / "docs/agents/src" / name
            if not unit.exists():
                unit.write_text(f"# Test fixture for {name}\n", encoding="utf-8")

    def test_native_profile_matches_checkout_without_fixtures(self):
        outputs, manifest = gen.render(ROOT, ROOT, "bank")
        self.assertEqual(outputs[manifest], (ROOT / manifest).read_bytes())
        self.assertEqual(outputs["AGENTS.md"], (ROOT / "AGENTS.md").read_bytes())
        for name in ["06-obs-project.md", "14-obs-entry.md"]:
            self.assertNotIn("docs/agents/src/" + name, outputs)

    def render(self, profile="obs"):
        return gen.render(self.source, self.target, profile)[0]

    def deploy(self):
        result = self.render()
        gen.apply(result, self.target, {p: None for p in result})
        return result

    def test_deterministic_and_profiles(self):
        self.assertEqual(self.render(), self.render())
        for profile in ["bank", "ui", "workspace"]:
            result = self.render(profile)
            self.assertNotIn(".codebuddy/rules/project-obs.md", result)
            self.assertNotIn("docs/agents/src/06-obs-project.md", result)
        self.assertIn(b'"paths":', self.render()[".codebuddy/rules/project-obs.md"].replace(b'paths:', b'"paths":'))

    def test_unreviewed_file_stops_before_any_writes(self):
        result = self.render()
        (self.target / "AGENTS.md").write_text("Other owner's edit", encoding="utf-8")
        with self.assertRaises(RuntimeError):
            gen.apply(result, self.target, {p: None for p in result})
        self.assertEqual(list(self.target.iterdir()), [self.target / "AGENTS.md"])

    def test_manual_change_blocks_deploy_and_is_not_reverted(self):
        result = self.deploy()
        old = {p: gen.digest(b) for p, b in result.items()}
        target = self.target / "AGENTS.md"
        target.write_text("Manual change", encoding="utf-8")
        with self.assertRaises(RuntimeError):
            gen.apply(result, self.target, old)
        self.assertEqual(target.read_text(), "Manual change")

    def test_check_detects_missing_and_does_not_write(self):
        result = self.deploy()
        (self.target / "AGENTS.md").unlink()
        before = {p.relative_to(self.target).as_posix(): p.read_bytes() for p in self.target.rglob("*") if p.is_file()}
        with contextlib.redirect_stdout(io.StringIO()):
            code = gen.main(["--source-root", str(self.source), "--root", str(self.target), "--profile", "obs", "--check"])
        after = {p.relative_to(self.target).as_posix(): p.read_bytes() for p in self.target.rglob("*") if p.is_file()}
        self.assertEqual(code, 1)
        self.assertEqual(before, after)

    def test_source_change_recomputes_manifest(self):
        self.deploy()
        source = self.source / "docs/agents/src/00-core.md"
        source.write_text(source.read_text(encoding="utf-8") + "\nChanged policy\n", encoding="utf-8")
        with contextlib.redirect_stdout(io.StringIO()):
            code = gen.main(["--source-root", str(self.source), "--root", str(self.target), "--profile", "obs", "--check"])
        self.assertEqual(code, 1)
        self.assertIn(b"Changed policy", self.render()["AGENTS.md"])

    def test_unmanaged_files_preserved(self):
        extra = self.target / "business.txt"
        extra.write_bytes(b"owner data")
        self.deploy()
        self.assertEqual(extra.read_bytes(), b"owner data")

    def test_personal_source_references_are_local(self):
        output, _ = gen.render(self.source, self.target, "global")
        local = output[".codex/rules-src/15-common-entry.md"].decode("utf-8")
        self.assertNotIn("docs/agents/src/", local)
        self.assertIn((self.target / ".codex/rules-src/01-tier.md").as_posix(), local)
        shell = output[".codex/rules-src/05-shell-escaping.md"].decode("utf-8")
        self.assertIn((self.target / ".codex/reference/shell-escaping.md").as_posix(), shell)

    def test_destination_cannot_escape_root(self):
        with self.assertRaises(ValueError):
            gen.safe(self.target, "../outside.txt")

    def test_specialist_source_edit_does_not_rewrite_all_native_entries(self):
        before, manifest = gen.render(self.source, self.target, "obs", True)
        specialist = self.source / "docs/agents/src/06-obs-project.md"
        specialist.write_text(specialist.read_text(encoding="utf-8") + "\nSpecialist clarification\n", encoding="utf-8")
        after, _ = gen.render(self.source, self.target, "obs", True)
        changed = {p for p in before if before[p] != after[p]}
        self.assertEqual(changed, {"docs/agents/src/06-obs-project.md", manifest})

    def test_same_tool_core_entries_do_not_repeat_common_body(self):
        outputs = self.render()
        for relative in [".cursor/rules/core.mdc", ".trae/rules/project_rules.md", ".codebuddy/rules/core.md", ".qoder/rules/core.md"]:
            content = outputs[relative].decode("utf-8")
            self.assertIn("AGENTS.md", content)
            self.assertNotIn("# 00 通用协作底线", content)
            self.assertNotIn("# 工作方式与按需阅读", content)
            self.assertNotEqual(outputs[relative], outputs["AGENTS.md"])

    def test_provider_neutral_trae_and_on_demand_shell(self):
        outputs, _ = gen.render(self.source, self.target, "global")
        trae = outputs[".trae-cn/user_rules.md"].decode("utf-8")
        self.assertNotIn("Codex's default sandbox", trae)
        self.assertNotIn("npx ctx7@latest", trae)
        self.assertNotIn(".codex/rules-src", trae)
        for relative, content in outputs.items():
            if relative.startswith((".cursor/rules/", ".trae-cn/", ".codebuddy/")):
                self.assertNotIn("docs/agents/src/", content.decode("utf-8"), relative)
        self.assertIn(".agents/rules-src", trae)
        codex = outputs[".codex/AGENTS.md"].decode("utf-8")
        self.assertNotIn("# 05 Shell", codex)
        self.assertIn("05-shell-escaping.md", codex)
        self.assertIn(".codex/rules-src/05-shell-escaping.md", outputs)

    def test_bank_profile_tracks_its_ui_reference(self):
        bank = self.render("bank")
        self.assertIn("docs/agents/src/11-ui-entry.md", bank)
        self.assertNotIn("docs/agents/src/11-ui-entry.md", self.render("global"))

    def test_personal_preferences_only_change_global_entries(self):
        project = self.render()
        unit = self.source / "docs/agents/src/16-global-entry.md"
        unit.write_text("Personal preference", encoding="utf-8")
        self.assertEqual(self.render(), project)
        outputs, manifest = gen.render(self.source, self.target, "global")
        targets = json.loads(outputs[manifest])["target_dependencies"]
        for entry in [".codex/AGENTS.md", ".trae-cn/user_rules.md", ".qoder/AGENTS.md",
                      ".codebuddy/rules/core.md", ".cursor/rules/dev-lifecycle.mdc"]:
            self.assertIn(unit.name, targets[entry])
            self.assertEqual(outputs[entry].count(b"Personal preference"), 1)
            self.assertNotIn("09-efficiency.md", targets[entry])

    def test_registry_must_cover_new_units(self):
        (self.source / "docs/agents/src/99-unregistered.md").write_text("unregistered", encoding="utf-8")
        with self.assertRaises(ValueError):
            gen.render(self.source, self.target, "obs", True)

    def test_manifest_counts_exclude_only_itself(self):
        for profile in ["obs", "bank", "ui", "workspace", "global"]:
            outputs, manifest_path = gen.render(self.source, self.target, profile)
            manifest = json.loads(outputs[manifest_path])
            self.assertEqual(manifest["counts"]["records"], len(manifest["files"]))
            self.assertEqual(manifest["counts"]["checked"], len(outputs))
            self.assertEqual(manifest["counts"]["self"], 1)

    def test_rendered_headers_and_bridges_have_clean_whitespace(self):
        outputs, manifest_path = gen.render(self.source, self.target, "obs", True)
        manifest = json.loads(outputs[manifest_path])
        for relative in manifest["target_dependencies"]:
            text = outputs[relative].decode("utf-8")
            self.assertFalse(text.endswith("\n\n"), relative)
            self.assertTrue(all(line == line.rstrip() for line in text.splitlines()), relative)

    def test_project_and_user_layers_do_not_inline_the_same_units(self):
        project, project_manifest = gen.render(self.source, self.target, "obs")
        user, user_manifest = gen.render(self.source, self.target, "global")
        pdeps = json.loads(project[project_manifest])["target_dependencies"]
        gdeps = json.loads(user[user_manifest])["target_dependencies"]
        common = set(pdeps["AGENTS.md"])
        for global_file in [".codex/AGENTS.md", ".trae-cn/user_rules.md", ".cursor/rules/dev-lifecycle.mdc", ".cursor/rules/pwsh-coreutils.mdc", ".codebuddy/rules/core.md", ".qoder/AGENTS.md"]:
            self.assertFalse(common.intersection(gdeps[global_file]), global_file)

if __name__ == "__main__":
    unittest.main()
