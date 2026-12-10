import tempfile
import unittest
from pathlib import Path
import zipfile

from optimize_apk import optimize, verify


class OptimizeApkTest(unittest.TestCase):
    def test_preserves_payload_methods_names_attributes_and_comments(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source, target = root / "input.apk", root / "output.apk"
            with zipfile.ZipFile(source, "w") as archive:
                archive.comment = b"archive-comment"
                archive.writestr("resources.arsc", bytes(range(256)), compress_type=zipfile.ZIP_STORED)
                info = zipfile.ZipInfo("res/测试.xml")
                info.compress_type = zipfile.ZIP_DEFLATED
                info.comment = b"entry-comment"
                info.external_attr = 0o644 << 16
                archive.writestr(info, b"<layout>" + b"hello world" * 1000 + b"</layout>")
                archive.writestr("lib/arm64-v8a/test.so", b"native-payload" * 1000,
                                 compress_type=zipfile.ZIP_DEFLATED)
            original = source.read_bytes()
            optimize(source, target, iterations=1, workers=1, cache=root / "cache")
            self.assertEqual(original, source.read_bytes())
            verify(source, target)
            with zipfile.ZipFile(source) as before, zipfile.ZipFile(target) as after:
                self.assertEqual(before.comment, after.comment)
                for info in before.infolist():
                    other = after.getinfo(info.filename)
                    self.assertEqual(info.comment, other.comment)
                    self.assertEqual(info.external_attr, other.external_attr)
                    self.assertEqual(info.date_time, other.date_time)
            cached_target = root / "cached.apk"
            optimize(source, cached_target, iterations=1, workers=1, cache=root / "cache")
            self.assertEqual(target.read_bytes(), cached_target.read_bytes())

    def test_rejects_overwriting_input(self):
        with self.assertRaises(ValueError):
            optimize(Path("input.apk"), Path("input.apk"))

    def test_rejects_old_jar_signatures(self):
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory) / "input.apk"
            with zipfile.ZipFile(source, "w") as archive:
                archive.writestr("META-INF/OLD.RSA", b"old signature")
            with self.assertRaises(ValueError):
                optimize(source, Path(directory) / "output.apk")

    def test_verification_detects_changed_payload(self):
        with tempfile.TemporaryDirectory() as directory:
            source, target = Path(directory) / "input.apk", Path(directory) / "output.apk"
            for path, data in ((source, b"original"), (target, b"changed")):
                with zipfile.ZipFile(path, "w") as archive:
                    archive.writestr("classes.dex", data)
            with self.assertRaises(ValueError):
                verify(source, target)


if __name__ == "__main__":
    unittest.main()
