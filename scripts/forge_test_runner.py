#!/usr/bin/env python3
"""Permanent standalone Forge 1.20.1 + MetalMC test runner (isolated inside antigravity/metalmc/run)."""

import json
import os
import shlex
import shutil
import subprocess
import sys
from pathlib import Path

MC_ROOT = Path("/Users/Chris David/Library/Application Support/minecraft")
METALMC_ROOT = MC_ROOT / "antigravity" / "metalmc"
FORGE_VER_DIR = MC_ROOT / "versions" / "Forge 1.20.1"
FORGE_JSON = FORGE_VER_DIR / "Forge 1.20.1.json"
FORGE_JAR = FORGE_VER_DIR / "Forge 1.20.1.jar"
NATIVES_DIR = FORGE_VER_DIR / "natives"
LIBS_DIR = MC_ROOT / "libraries"
ASSETS_DIR = MC_ROOT / "assets"
JAVA17 = Path("/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home/bin/java")


def rules_allow_osx(rules: list) -> bool:
    if not rules:
        return True
    allowed = False
    for rule in rules:
        action = rule.get("action") == "allow"
        if "features" in rule:
            return False
        os_rule = rule.get("os", {})
        if not os_rule or os_rule.get("name") == "osx":
            allowed = action
    return allowed


def resolve_lib_path(rel: str) -> Path:
    if rel.startswith("libraries/"):
        return MC_ROOT / rel
    return LIBS_DIR / rel


def build_command(frames: int, world: str, test_world: str, diag: bool, metal_debug: bool, opengl: bool = False, strict: bool = False, render_scale: float = 1.0, bench_seconds: int = 0) -> tuple[list[str], dict[str, str], Path, Path]:
    data = json.loads(FORGE_JSON.read_text(encoding="utf-8"))
    cp_entries: list[str] = []
    seen: set[str] = set()
    for lib in data.get("libraries", []):
        if not rules_allow_osx(lib.get("rules", [])):
            continue
        name = lib.get("name", "")
        if "natives-macos-arm64" in name:
            continue
        art = lib.get("artifact") or lib.get("downloads", {}).get("artifact")
        if not art or "path" not in art:
            continue
        p = resolve_lib_path(art["path"])
        if p.exists():
            sp = str(p)
            if sp not in seen:
                seen.add(sp)
                cp_entries.append(sp)
    if str(FORGE_JAR) not in seen:
        cp_entries.append(str(FORGE_JAR))

    vars_map = {
        "${natives_directory}": str(NATIVES_DIR),
        "${library_directory}": str(LIBS_DIR),
        "${classpath}": os.pathsep.join(cp_entries),
        "${classpath_separator}": os.pathsep,
        "${version_name}": "Forge 1.20.1",
        "${launcher_name}": "metalmc-test",
        "${launcher_version}": "1.0",
    }

    jvm_args: list[str] = ["-Xmx2G"]
    for item in data["arguments"]["jvm"]:
        if isinstance(item, dict):
            if not rules_allow_osx(item.get("rules", [])):
                continue
            vals = item.get("values", item.get("value", []))
            if isinstance(vals, str):
                vals = [vals]
        else:
            vals = [item]
        for v in vals:
            for k, rep in vars_map.items():
                v = v.replace(k, rep)
            jvm_args.append(v)

    run_dir = METALMC_ROOT / "run"
    mods_dir = run_dir / "mods"
    mods_dir.mkdir(parents=True, exist_ok=True)
    jar_src = METALMC_ROOT / "build" / "libs" / "metalmc-1.0.0.jar"
    if not jar_src.exists():
        raise FileNotFoundError(f"Missing built mod JAR: {jar_src}")
    shutil.copy2(jar_src, mods_dir / "metalmc-1.0.0.jar")

    temp_dir = METALMC_ROOT / "temp"
    temp_dir.mkdir(parents=True, exist_ok=True)
    for old in temp_dir.glob("frame_*.png"):
        old.unlink()

    game_args = [
        "--username", "MetalMCTest",
        "--version", "Forge 1.20.1",
        "--gameDir", str(run_dir),
        "--assetsDir", str(ASSETS_DIR),
        "--assetIndex", data.get("assets", "5"),
        "--uuid", "00000000-0000-0000-0000-000000000000",
        "--accessToken", "0",
        "--userType", "mojang",
        "--versionType", "modified",
        "--width", "925",
        "--height", "530",
        "--launchTarget", "forgeclient",
        "--fml.forgeVersion", "47.4.20",
        "--fml.mcVersion", "1.20.1",
        "--fml.forgeGroup", "net.minecraftforge",
        "--fml.mcpVersion", "20230612.114412",
    ]
    if world:
        game_args.extend(["--quickPlaySingleplayer", world])

    env = os.environ.copy()
    env["METALMC_DIAG"] = "1" if diag else "0"
    env["METALMC_DUMP_DIR"] = str(temp_dir)
    env["METALMC_AUTO_EXIT_FRAMES"] = str(frames)
    if test_world:
        env["METALMC_TEST_WORLD"] = test_world
    if metal_debug:
        env["MTL_DEBUG_LAYER"] = "1"

    if strict:
        jvm_args.append("-Dmetalmc.strict=true")
    if render_scale != 1.0:
        jvm_args.append(f"-Dmetalmc.renderScale={render_scale}")

    if bench_seconds > 0:
        jvm_args.append(f"-Dmetalmc.benchSeconds={bench_seconds}")

    if opengl:
        jvm_args.append("-Dmetalmc.disabled=true")
        jvm_args.append(f"-Dmetalmc.autoExitFrames={frames}")

    cmd = [str(JAVA17)] + jvm_args + [data["mainClass"]] + game_args
    return cmd, env, temp_dir, run_dir


def run_test(argv: list[str]) -> int:
    frames = 650
    world = ""
    test_world = ""
    diag = True
    metal_debug = False
    opengl = False
    strict = False
    render_scale = 1.0
    bench_seconds = 0
    timeout = 150
    i = 0
    while i < len(argv):
        tok = argv[i]
        if tok == "--frames" and i + 1 < len(argv):
            frames = int(argv[i + 1]); i += 2
        elif tok == "--world" and i + 1 < len(argv):
            world = argv[i + 1]; i += 2
        elif tok == "--test-world" and i + 1 < len(argv):
            test_world = argv[i + 1]; i += 2
        elif tok == "--no-diag":
            diag = False; i += 1
        elif tok == "--metal-debug":
            metal_debug = True; i += 1
        elif tok == "--opengl":
            opengl = True; i += 1
        elif tok == "--strict":
            strict = True; i += 1
        elif tok == "--render-scale" and i + 1 < len(argv):
            render_scale = float(argv[i + 1]); i += 2
        elif tok == "--bench-seconds" and i + 1 < len(argv):
            bench_seconds = int(argv[i + 1]); i += 2
        elif tok == "--timeout" and i + 1 < len(argv):
            timeout = int(argv[i + 1]); i += 2
        else:
            i += 1

    cmd, env, temp_dir, run_dir = build_command(frames, world, test_world, diag, metal_debug, opengl, strict, render_scale, bench_seconds)
    print(f"[MetalMC-Test] Launching Forge 1.20.1 (backend={'OpenGL' if opengl else 'Metal'}, frames={frames}, world={world or test_world or '<menu>'}, diag={diag}, strict={strict}, renderScale={render_scale}, benchSeconds={bench_seconds})")
    sys.stdout.flush()
    log_path = temp_dir / "test_run.log"
    try:
        proc = subprocess.run(cmd, cwd=str(run_dir), env=env, timeout=timeout, capture_output=True, text=True)
        out = (proc.stdout or "") + "\n" + (proc.stderr or "")
        log_path.write_text(out, encoding="utf-8", errors="replace")
        for line in out.splitlines():
            if any(k in line for k in ("MetalMC", "OpenGL-Bench", "ERROR", "Exception", "Backend library", "OpenAL", "PNG snapshot")):
                print(line)
        pngs = sorted(temp_dir.glob("frame_*.png"))
        print(f"[MetalMC-Test] Exit code={proc.returncode}, PNG snapshots={len(pngs)}, log={log_path}")
        for p in pngs:
            print(f"  -> {p}")
        return proc.returncode
    except subprocess.TimeoutExpired as exc:
        out_b = (exc.stdout or b"") if isinstance(exc.stdout, bytes) else (exc.stdout or "").encode("utf-8", "replace")
        err_b = (exc.stderr or b"") if isinstance(exc.stderr, bytes) else (exc.stderr or "").encode("utf-8", "replace")
        out = (out_b + b"\n" + err_b).decode("utf-8", errors="replace")
        log_path.write_text(out, encoding="utf-8", errors="replace")
        print(f"[MetalMC-Test] TIMEOUT after {timeout}s, full log written to {log_path}")
        pngs = sorted(temp_dir.glob("frame_*.png"))
        print(f"[MetalMC-Test] PNG snapshots={len(pngs)}")
        return 124


def main() -> int:
    if len(sys.argv) > 1:
        return run_test(sys.argv[1:])
    sys.stdout.write("forge_test_runner> ")
    sys.stdout.flush()
    line = sys.stdin.readline()
    if not line:
        return 0
    return run_test(shlex.split(line.strip()))


if __name__ == "__main__":
    raise SystemExit(main())
