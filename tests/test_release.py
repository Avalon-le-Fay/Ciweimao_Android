"""Exercise the same file-list checks used by both workflow variants offline."""
import io
import struct
import unittest
from pathlib import Path
from zipfile import ZipFile

from android.check_16kb_alignment import abi_issues, arm32_issues, elf_issues
from android.release_version import parse_version


class ReleaseChecks(unittest.TestCase):
    def test_release_tags_are_canonical(self):
        self.assertEqual(parse_version("v2.1.6"), ("2.1.6", 20106))
        self.assertEqual(parse_version("v10.9.80"), ("10.9.80", 100980))
        for tag in ("v2.1.6.1", "v2.1", "v2.1.6-x", "v2.01.6", "v1.0.100",
                    "v1.100.0", "v0.0.0", "v999999.1.2", "", "main"):
            with self.assertRaises(ValueError, msg=tag):
                parse_version(tag)

    def test_truncated_arm64_is_never_skipped(self):
        name = "lib/arm64-v8a/libcurl.so"
        data = Path("android/app/src/main/jniLibs/arm64-v8a/libcurl.so").read_bytes()
        self.assertEqual(elf_issues(name, data), (True, []))
        for bad in (data[:4], data[:64], data[:4096], b"html"):
            self.assertTrue(elf_issues(name, bad)[1])
        wrong = bytearray(data)
        struct.pack_into("<H", wrong, 18, 40)
        self.assertTrue(elf_issues(name, wrong)[1])

    def test_arm64_shared_object_and_nonempty_load_segments(self):
        name = "lib/arm64-v8a/libcurl.so"
        data = Path("android/app/src/main/jniLibs/arm64-v8a/libcurl.so").read_bytes()
        start = struct.unpack_from("<Q", data, 32)[0]
        width, count = struct.unpack_from("<HH", data, 54)
        segments = [pos for pos in range(start, start + width * count, width)
                    if struct.unpack_from("<I", data, pos)[0] == 1]
        loaded = next(pos for pos in segments if struct.unpack_from("<Q", data, pos + 32)[0])
        for offset, fmt, value in ((6, "B", 0), (16, "H", 1), (20, "I", 0), (52, "H", 0),
                                   (54, "H", 64), (loaded + 40, "Q", 0), (loaded + 48, "Q", 4096)):
            with self.subTest(offset=offset):
                bad = bytearray(data)
                struct.pack_into("<" + fmt, bad, offset, value)
                self.assertTrue(elf_issues(name, bad)[1])
        empty = bytearray(data)
        for segment in segments:
            struct.pack_into("<Q", empty, segment + 32, 0)
        self.assertTrue(elf_issues(name, empty)[1])

    def test_arm32_program_headers_and_segments(self):
        name = "lib/armeabi-v7a/libcurl.so"
        data = Path("android/app/src/main/jniLibs/armeabi-v7a/libcurl.so").read_bytes()
        self.assertEqual(arm32_issues(name, data), [])
        for length in (0, 51, 52, 4096):
            self.assertTrue(arm32_issues(name, data[:length]))
        for offset, fmt, value in ((28, "I", len(data)), (42, "H", 0), (44, "H", 0)):
            bad = bytearray(data)
            struct.pack_into("<" + fmt, bad, offset, value)
            self.assertTrue(arm32_issues(name, bad))

    def test_universal_rejects_header_only_arm32_library(self):
        with ZipFile(io.BytesIO(), "w") as bundle:
            for abi in ("arm64-v8a", "armeabi-v7a"):
                for path in Path("android/app/src/main/jniLibs", abi).glob("*.so"):
                    bundle.write(path, f"lib/{abi}/{path.name}")
                data = path.read_bytes()
                bundle.writestr(f"lib/{abi}/libcwmtransport.so", data if abi == "arm64-v8a" else data[:52])
            errors = abi_issues(bundle, "universal")
            self.assertEqual(len(errors), 1)
            self.assertIn("armeabi-v7a/libcwmtransport.so", errors[0])

    def test_complete_lists_and_missing_libraries(self):
        with ZipFile(io.BytesIO(), "w") as bundle:
            for abi in ("arm64-v8a", "armeabi-v7a"):
                for path in Path("android/app/src/main/jniLibs", abi).glob("*.so"):
                    bundle.write(path, f"lib/{abi}/{path.name}")
                self.assertTrue(abi_issues(bundle, "universal"))
                # This test exercises the list of required paths, not the JNI implementation.
                bundle.write(path, f"lib/{abi}/libcwmtransport.so")
                if abi == "arm64-v8a":
                    self.assertEqual(abi_issues(bundle, "arm64-v8a"), [])
            for i in range(1300):
                bundle.writestr(f"res/test/{i}.xml", b"")
            self.assertEqual(abi_issues(bundle, "universal"), [])
            self.assertTrue(abi_issues(bundle, "arm64-v8a"))
            bundle.writestr("lib/armeabi-v7a/invalid.so", b"")
            self.assertTrue(abi_issues(bundle, "universal"))


if __name__ == "__main__":
    unittest.main()
