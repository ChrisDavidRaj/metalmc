#!/usr/bin/env python3.11
"""Scan official-mapped Forge/Minecraft 1.20.1 JAR for all LWJGL OpenGL call sites."""

import struct
import sys
import zipfile
from collections import defaultdict
from pathlib import Path

MAPPED_JAR = Path(
    os.environ.get("FORGE_CACHE_DIR", os.path.expanduser("~/.gradle/caches/forge_gradle/minecraft_user_repo/net/minecraftforge/forge/"))
    "1.20.1-47.4.0_mapped_official_1.20.1/forge-1.20.1-47.4.0_mapped_official_1.20.1.jar"
)

GL_TARGETS = {
    "org/lwjgl/opengl/GL",
    "org/lwjgl/opengl/GL11", "org/lwjgl/opengl/GL11C",
    "org/lwjgl/opengl/GL13", "org/lwjgl/opengl/GL13C",
    "org/lwjgl/opengl/GL15", "org/lwjgl/opengl/GL15C",
    "org/lwjgl/opengl/GL20", "org/lwjgl/opengl/GL20C",
    "org/lwjgl/opengl/GL30", "org/lwjgl/opengl/GL30C",
    "org/lwjgl/opengl/GL32", "org/lwjgl/opengl/GL32C",
    "org/lwjgl/opengl/GL42", "org/lwjgl/opengl/GL42C",
    "org/lwjgl/opengl/GL43", "org/lwjgl/opengl/GL43C",
    "org/lwjgl/opengl/GL45", "org/lwjgl/opengl/GL45C",
}


def parse_cp_gl_refs(data: bytes) -> set[tuple[str, str, str]]:
    """Return set of (owner, name, descriptor) GL Methodrefs referenced by a .class file."""
    if len(data) < 10 or data[:4] != b"\xCA\xFE\xBA\xBE":
        return set()
    cp_count = struct.unpack_from(">H", data, 8)[0]
    pos = 10
    cp = [None] * cp_count
    i = 1
    while i < cp_count:
        tag = data[pos]
        pos += 1
        if tag == 1:  # Utf8
            ln = struct.unpack_from(">H", data, pos)[0]
            pos += 2
            cp[i] = ("utf8", data[pos:pos + ln].decode("utf-8", errors="replace"))
            pos += ln
        elif tag in (3, 4):  # Int, Float
            pos += 4
        elif tag in (5, 6):  # Long, Double (takes 2 slots)
            pos += 8
            i += 1
        elif tag in (7, 8, 16, 19, 20):  # Class, String, MethodType, Module, Package
            idx = struct.unpack_from(">H", data, pos)[0]
            cp[i] = (tag, idx)
            pos += 2
        elif tag in (9, 10, 11, 12, 17, 18):  # Fieldref, Methodref, InterfaceMethodref, NameAndType, Dynamic
            a, b = struct.unpack_from(">HH", data, pos)
            cp[i] = (tag, a, b)
            pos += 4
        elif tag == 15:  # MethodHandle
            pos += 3
        else:
            break
        i += 1

    def get_utf8(idx: int) -> str:
        item = cp[idx] if 0 < idx < cp_count else None
        return item[1] if item and item[0] == "utf8" else ""

    def get_class(idx: int) -> str:
        item = cp[idx] if 0 < idx < cp_count else None
        return get_utf8(item[1]) if item and item[0] == 7 else ""

    refs: set[tuple[str, str, str]] = set()
    for item in cp:
        if item and item[0] in (10, 11):  # Methodref / InterfaceMethodref
            owner = get_class(item[1])
            if owner in GL_TARGETS:
                nt = cp[item[2]] if 0 < item[2] < cp_count else None
                if nt and nt[0] == 12:
                    refs.add((owner, get_utf8(nt[1]), get_utf8(nt[2])))
    return refs


def main() -> None:
    if not MAPPED_JAR.exists():
        print(f"Missing JAR: {MAPPED_JAR}", file=sys.stderr)
        sys.exit(1)

    by_caller: dict[str, list[tuple[str, str, str]]] = defaultdict(list)
    with zipfile.ZipFile(MAPPED_JAR, "r") as zf:
        for name in zf.namelist():
            if not name.endswith(".class"):
                continue
            cls_name = name[:-6].replace("/", ".")
            refs = parse_cp_gl_refs(zf.read(name))
            if refs:
                by_caller[cls_name].extend(sorted(refs))

    print(f"Scanned {MAPPED_JAR.name}: {len(by_caller)} caller classes with GL refs")
    for cls_name in sorted(by_caller):
        print(f"\n=== {cls_name} ===")
        for owner, mname, desc in by_caller[cls_name]:
            short_owner = owner.rsplit("/", 1)[-1]
            print(f"  {short_owner}.{mname}{desc}")


if __name__ == "__main__":
    main()
