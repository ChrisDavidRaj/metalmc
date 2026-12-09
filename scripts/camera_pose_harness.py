#!/usr/bin/env python3
"""
Scripted camera-pose & tearing capture harness for METALMC_CAMERA_GOAL.md.
Uses CoreGraphics (ctypes) for input events and screencapture -l <wid> for
identical window captures on OpenGL 4.1 and Apple Metal.
"""
from __future__ import annotations

import ctypes
import ctypes.util
import os
import subprocess
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import forge_test_runner as ftr

METALMC_ROOT = Path(__file__).resolve().parent.parent
LOG_PATH = METALMC_ROOT / "run" / "logs" / "latest.log"

# CoreGraphics bindings via ctypes
cg_path = ctypes.util.find_library("CoreGraphics")
cg = ctypes.cdll.LoadLibrary(cg_path)

class CGPoint(ctypes.Structure):
    _fields_ = [("x", ctypes.c_double), ("y", ctypes.c_double)]

cg.CGEventCreateKeyboardEvent.argtypes = [ctypes.c_void_p, ctypes.c_uint16, ctypes.c_bool]
cg.CGEventCreateKeyboardEvent.restype = ctypes.c_void_p
cg.CGEventPost.argtypes = [ctypes.c_uint32, ctypes.c_void_p]
cg.CGEventPost.restype = None
cg.CGEventCreateMouseEvent.argtypes = [ctypes.c_void_p, ctypes.c_uint32, CGPoint, ctypes.c_uint32]
cg.CGEventCreateMouseEvent.restype = ctypes.c_void_p
cg.CGEventSetIntegerValueField.argtypes = [ctypes.c_void_p, ctypes.c_uint32, ctypes.c_int64]
cg.CGEventSetIntegerValueField.restype = None
cg.CFRelease.argtypes = [ctypes.c_void_p]
cg.CFRelease.restype = None

kCGHIDEventTap = 0
kCGEventMouseMoved = 5
kCGMouseEventDeltaX = 4
kCGMouseEventDeltaY = 5

KEY_W = 13
KEY_A = 0
KEY_ESC = 53


def send_key(keycode: int, down: bool) -> None:
    ev = cg.CGEventCreateKeyboardEvent(None, keycode, down)
    if ev:
        cg.CGEventPost(kCGHIDEventTap, ev)
        cg.CFRelease(ev)


def hold_key(keycode: int, seconds: float) -> None:
    send_key(keycode, True)
    time.sleep(seconds)
    send_key(keycode, False)


def move_mouse_dx(dx: int, steps: int = 20, duration: float = 0.5) -> None:
    step_dx = dx // steps
    dt = duration / steps
    for _ in range(steps):
        ev = cg.CGEventCreateMouseEvent(None, kCGEventMouseMoved, CGPoint(460.0, 300.0), 0)
        if ev:
            cg.CGEventSetIntegerValueField(ev, kCGMouseEventDeltaX, step_dx)
            cg.CGEventSetIntegerValueField(ev, kCGMouseEventDeltaY, 0)
            cg.CGEventPost(kCGHIDEventTap, ev)
            cg.CFRelease(ev)
        time.sleep(dt)


def find_java_window_id() -> int | None:
    # Use Quartz via swift/python? We have python3.11; let's use lsappinfo/CGWindowListCopyWindowInfo or screencapture -x
    # Quickest reliable way without osascript: python Quartz if installed, else screencapture full/region
    try:
        import Quartz
        wins = Quartz.CGWindowListCopyWindowInfo(Quartz.kCGWindowListOptionOnScreenOnly, Quartz.kCGNullWindowID)
        for w in wins:
            owner = w.get("kCGWindowOwnerName", "")
            layer = w.get("kCGWindowLayer", -1)
            bounds = w.get("kCGWindowBounds", {})
            if "java" in owner.lower() and layer == 0 and bounds.get("Width", 0) >= 800:
                return int(w["kCGWindowNumber"])
    except Exception:
        pass
    return None


def capture_window(wid: int | None, out_path: Path) -> None:
    out_path.parent.mkdir(parents=True, exist_ok=True)
    if wid is not None:
        subprocess.run(["screencapture", "-x", "-l", str(wid), str(out_path)], check=True)
    else:
        subprocess.run(["screencapture", "-x", str(out_path)], check=True)


def wait_for_world_join(timeout: float = 90.0) -> bool:
    start = time.time()
    while time.time() - start < timeout:
        if LOG_PATH.exists():
            txt = LOG_PATH.read_text(encoding="utf-8", errors="replace")
            if "joined the game" in txt:
                time.sleep(5.0)  # let initial chunks settle
                return True
        time.sleep(0.5)
    return False


def run_backend(backend: str, out_dir: Path) -> None:
    opengl = (backend == "gl")
    cmd, env, _, run_dir = ftr.build_command(
        frames=0, world="MetalTest", test_world="", diag=False, metal_debug=False, opengl=opengl
    )
    if LOG_PATH.exists():
        LOG_PATH.unlink()

    proc = subprocess.Popen(cmd, cwd=str(run_dir), env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        if not wait_for_world_join(90.0):
            raise RuntimeError(f"{backend}: timed out waiting for world join")
        wid = find_java_window_id()
        print(f"[CameraHarness] {backend}: joined world, window_id={wid}")

        # P0: spawn
        capture_window(wid, out_dir / "P0.png")
        print(f"[CameraHarness] {backend}: saved P0.png")

        # P1: rotate ~90 deg yaw (approx 600px mouse delta)
        move_mouse_dx(600, steps=25, duration=0.6)
        time.sleep(0.3)
        capture_window(wid, out_dir / "P1.png")
        print(f"[CameraHarness] {backend}: saved P1.png")

        # Rotate back ~90 deg, then P2: W held for 2s
        move_mouse_dx(-600, steps=25, duration=0.5)
        time.sleep(0.2)
        hold_key(KEY_W, 2.0)
        time.sleep(0.2)
        capture_window(wid, out_dir / "P2.png")
        print(f"[CameraHarness] {backend}: saved P2.png")

        # P3: A held for 2s
        hold_key(KEY_A, 2.0)
        time.sleep(0.2)
        capture_window(wid, out_dir / "P3.png")
        print(f"[CameraHarness] {backend}: saved P3.png")

        # Tearing sequence: 3s while turning & walking
        seq_dir = out_dir / "tearing_seq"
        seq_dir.mkdir(parents=True, exist_ok=True)
        send_key(KEY_W, True)
        t0 = time.time()
        idx = 0
        while time.time() - t0 < 3.0:
            move_mouse_dx(40, steps=2, duration=0.02)
            capture_window(wid, seq_dir / f"seq_{idx:03d}.png")
            idx += 1
        send_key(KEY_W, False)
        print(f"[CameraHarness] {backend}: saved {idx} tearing_seq frames")
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=10)
        except subprocess.TimeoutExpired:
            proc.kill()


def main() -> int:
    backend = sys.argv[1] if len(sys.argv) > 1 else "both"
    cam_dir = METALMC_ROOT / "temp" / "camera"
    if backend in ("gl", "both"):
        run_backend("gl", cam_dir / "gl")
    if backend in ("metal", "both"):
        run_backend("metal", cam_dir / "metal")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
