#!/usr/bin/env python3
"""检查 APK 中 AArch64 ELF 的 16 KB LOAD 对齐和 lib/ 下的 ZIP 对齐。"""

from __future__ import annotations

import re
import struct
import sys
import zipfile
from pathlib import Path

PAGE_SIZE = 16 * 1024
EM_AARCH64 = 183
PT_LOAD = 1


def elf_issues(name: str, data: bytes) -> tuple[bool, list[str]]:
    # 其他 ABI 或资源文件仍按实际 ELF 类型筛选。声明为 arm64 的库损坏时必须报告。
    expected = name.startswith("lib/arm64-v8a/")
    if len(data) < 64 or data[:4] != b"\x7fELF":
        return False, [f"{name}: 缺少有效的 ELF64 文件头"] if expected else []

    elf_class = data[4]
    byte_order = data[5]
    if byte_order == 1:
        endian = "<"
    elif byte_order == 2:
        endian = ">"
    else:
        return False, [f"{name}: ELF 字节序无效"] if expected else []

    machine = struct.unpack_from(endian + "H", data, 18)[0]
    if machine != EM_AARCH64:
        return False, [f"{name}: ELF 机器类型不是 AArch64"] if expected else []

    if expected and byte_order != 1:
        return True, [f"{name}: Android arm64 需要小端字节序"]
    if elf_class != 2:
        return True, [f"{name}: AArch64 库必须为 ELF64"]
    elf_type, _, version = struct.unpack_from(endian + "HHI", data, 16)
    if elf_type != 3 or data[6] != 1 or version != 1:
        return True, [f"{name}: ELF64 共享库类型或版本无效"]
    phoff = struct.unpack_from(endian + "Q", data, 32)[0]
    ehsize, phentsize, phnum = struct.unpack_from(endian + "HHH", data, 52)
    if ehsize != 64 or phoff < ehsize or phentsize != 56:
        return True, [f"{name}: ELF64 程序头位置或大小无效"]
    if phoff + phnum * phentsize > len(data):
        return True, [f"{name}: 程序头被截断"]

    problems: list[str] = []
    load_count = 0
    for index in range(phnum):
        base = phoff + index * phentsize
        p_type = struct.unpack_from(endian + "I", data, base)[0]
        p_offset, p_vaddr = struct.unpack_from(endian + "QQ", data, base + 8)
        p_filesz, p_memsz, p_align = struct.unpack_from(endian + "QQQ", data, base + 32)
        if p_filesz and p_offset + p_filesz > len(data):
            problems.append(f"{name}: ELF64 段 {index} 被截断")
        if p_type != PT_LOAD:
            continue
        if p_filesz > p_memsz:
            problems.append(f"{name}: PT_LOAD[{index}] 超过内存范围")
        if p_filesz:
            load_count += 1
        if p_align < PAGE_SIZE:
            problems.append(
                f"{name}: PT_LOAD[{index}] p_align=0x{p_align:x}，小于 0x4000"
            )
        elif p_align & (p_align - 1):
            problems.append(f"{name}: PT_LOAD[{index}] p_align 必须为 2 的幂")
        if p_offset % PAGE_SIZE != p_vaddr % PAGE_SIZE:
            problems.append(
                f"{name}: PT_LOAD[{index}] offset/vaddr 不满足 16 KB 同余对齐"
            )

    if load_count == 0:
        problems.append(f"{name}: 没有 PT_LOAD 段")
    return True, problems


def arm32_issues(name: str, data: bytes) -> list[str]:
    if (len(data) < 52 or data[:7] != b"\x7fELF\x01\x01\x01"
            or struct.unpack_from("<HH", data, 16) != (3, 40)):
        return [f"{name}: ARM ELF32 共享库文件头无效"]
    phoff = struct.unpack_from("<I", data, 28)[0]
    ehsize, phentsize, phnum = struct.unpack_from("<HHH", data, 40)
    if ehsize != 52 or phoff < ehsize or phentsize != 32 or phoff + phnum * phentsize > len(data):
        return [f"{name}: ELF32 程序头无效或被截断"]
    has_load = False
    for index in range(phnum):
        kind, offset, _, _, filesz, memsz = struct.unpack_from("<6I", data, phoff + index * phentsize)
        if filesz and offset + filesz > len(data):
            return [f"{name}: ELF32 段 {index} 被截断"]
        if kind == PT_LOAD:
            if filesz > memsz:
                return [f"{name}: ELF32 加载段 {index} 超过内存范围"]
            has_load |= filesz > 0
    return [] if has_load else [f"{name}: ELF32 没有有效的 PT_LOAD 段"]


def local_data_offset(apk_file, info: zipfile.ZipInfo) -> int:
    apk_file.seek(info.header_offset)
    header = apk_file.read(30)
    if len(header) != 30:
        raise ValueError("ZIP 本地文件头被截断")
    fields = struct.unpack("<IHHHHHIIIHH", header)
    if fields[0] != 0x04034B50:
        raise ValueError("ZIP 本地文件头签名错误")
    return info.header_offset + 30 + fields[-2] + fields[-1]


def abi_issues(archive: zipfile.ZipFile, variant: str) -> list[str]:
    expected = {"arm64-v8a"}
    if variant == "universal":
        expected.add("armeabi-v7a")
    required = {"libcurl.so", "libssl.so", "libcrypto.so", "libcwmtransport.so"}
    present = set()
    problems = []
    for entry in archive.infolist():
        match = re.fullmatch(r"lib/([^/]+)/([^/]+[.]so)", entry.filename)
        if not match:
            continue
        abi, name = match.groups()
        if abi not in expected or (abi, name) in present:
            problems.append(f"{entry.filename}: 架构错误或库重复")
        present.add((abi, name))
        if abi == "armeabi-v7a":
            problems.extend(arm32_issues(entry.filename, archive.read(entry)))
    for abi in sorted(expected):
        for name in sorted(required):
            if (abi, name) not in present:
                problems.append(f"缺少 lib/{abi}/{name}")
    return problems


def main() -> int:
    if len(sys.argv) not in (2, 3) or (len(sys.argv) == 3 and sys.argv[2] not in ("arm64-v8a", "universal")):
        print(f"用法: {Path(sys.argv[0]).name} <apk> [arm64-v8a|universal]")
        return 2

    apk = Path(sys.argv[1])
    if not apk.is_file():
        print(f"APK 不存在: {apk}")
        return 2

    problems: list[str] = []
    arm64_count = 0

    with apk.open("rb") as raw, zipfile.ZipFile(apk) as archive:
        if len(sys.argv) == 3:
            problems.extend(abi_issues(archive, sys.argv[2]))
        for info in archive.infolist():
            if not info.filename.startswith("lib/arm64-v8a/") or not info.filename.endswith(".so"):
                continue
            data = archive.read(info)
            is_arm64, current = elf_issues(info.filename, data)
            problems.extend(current)
            if not is_arm64:
                continue
            arm64_count += 1

            if info.filename.startswith("lib/arm64-v8a/"):
                if info.compress_type != zipfile.ZIP_STORED:
                    problems.append(f"{info.filename}: native library 被压缩，无法直接页对齐加载")
                else:
                    try:
                        offset = local_data_offset(raw, info)
                        if offset % PAGE_SIZE:
                            problems.append(
                                f"{info.filename}: APK 数据偏移 0x{offset:x} 未按 16 KB 对齐"
                            )
                    except ValueError as exc:
                        problems.append(f"{info.filename}: {exc}")

    if arm64_count == 0:
        problems.append("APK 中没有检测到 AArch64 ELF")

    print(f"检查了 {arm64_count} 个 AArch64 ELF")
    if problems:
        print("16 KB 兼容性检查发现问题：")
        for problem in problems:
            print(f"::error::{problem}")
        return 1

    print("16 KB ELF 与 APK 对齐检查通过")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
