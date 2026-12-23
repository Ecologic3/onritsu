import importlib.util
import tempfile
import unittest
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parent.parent
spec = importlib.util.spec_from_file_location("release_version", SCRIPTS / "release-version.py")
release_version = importlib.util.module_from_spec(spec)
spec.loader.exec_module(release_version)


class ReleaseVersion(unittest.TestCase):
    def test_stable_and_prerelease(self):
        self.assertEqual(
            release_version.parse("v1.2.3"),
            {"version": "1.2.3", "version_code": 1020399, "minor": "1.2", "stable": "true"},
        )
        self.assertEqual(release_version.parse("v1.2.3-rc.1")["stable"], "false")

    def test_codes_only_grow(self):
        tags = ["v0.9.9", "v1.0.0-alpha.1", "v1.0.0-beta.1", "v1.0.0-rc.1", "v1.0.0-rc.2", "v1.0.0", "v1.0.1", "v1.1.0", "v2.0.0"]
        codes = [release_version.parse(tag)["version_code"] for tag in tags]
        self.assertEqual(codes, sorted(set(codes)))

    def test_rejects_other_tags(self):
        for tag in ("1.2.3", "v1.2", "v01.2.3", "v1.2.3-foo", "v1.2.3\n", "v1.100.0", "v1.2.3-rc.30", "v1.2.3;id"):
            with self.subTest(tag), self.assertRaises(ValueError):
                release_version.parse(tag)

    def test_apply_changes_only_our_crates(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "crates/core").mkdir(parents=True)
            (root / "crates/core/Cargo.toml").touch()
            (root / "Cargo.toml").write_text('[workspace.package]\nversion = "0.1.0"\n\n[workspace.dependencies]\nserde = "1"\n')
            (root / "Cargo.lock").write_text(
                '[[package]]\nname = "onritsu-core"\nversion = "0.1.0"\n\n[[package]]\nname = "serde"\nversion = "0.1.0"\n'
            )
            release_version.apply(root, "1.2.3")
            self.assertIn('version = "1.2.3"', (root / "Cargo.toml").read_text())
            lock = (root / "Cargo.lock").read_text()
            self.assertIn('name = "onritsu-core"\nversion = "1.2.3"', lock)
            self.assertIn('name = "serde"\nversion = "0.1.0"', lock)


if __name__ == "__main__":
    unittest.main()
