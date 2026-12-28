"""Validate the release tag and emit a version name/code pair for Gradle."""
import re
import sys


def parse_version(tag):
    match = re.fullmatch(r"v(0|[1-9][0-9]{0,5})\.(0|[1-9][0-9]?)\.(0|[1-9][0-9]?)", tag)
    if not match:
        raise ValueError("版本格式应为 vX.Y.Z，次版本号和补丁号须在 0 到 99 之间，不能有前导零")
    major, minor, patch = map(int, match.groups())
    code = major * 10000 + minor * 100 + patch
    if not 1 <= code <= 2_100_000_000:
        raise ValueError("versionCode 超出可用范围")
    return tag[1:], code


if __name__ == "__main__":
    try:
        print(*parse_version(sys.argv[1]))
    except (ValueError, IndexError) as error:
        sys.exit(str(error))
