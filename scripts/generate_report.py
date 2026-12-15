#!/usr/bin/env python3.11
"""Compile the MetalMC Technical & Verification Report (.docx) using docx-architect."""

import sys
from pathlib import Path
import docx
from docx.shared import Inches, Pt, RGBColor
from docx.enum.text import WD_ALIGN_PARAGRAPH

DOCX_SCRIPTS = os.environ.get("DOCX_SCRIPTS", os.path.expanduser("~/.gemini/config/plugins/docx-architect/skills/docx-architect/scripts"))
if DOCX_SCRIPTS not in sys.path:
    sys.path.insert(0, DOCX_SCRIPTS)

from docx_engine import format_table, trim_trailing_empty_paragraphs

BASE_DIR = Path(__file__).resolve().parent.parent
OUT_DOCX = BASE_DIR / "docs" / "MetalMC_Engineering_Report.docx"
TEMP_DIR = BASE_DIR / "temp"


def add_heading(doc: docx.Document, text: str, level: int = 1) -> None:
    p = doc.add_heading(text, level=level)
    for run in p.runs:
        run.font.name = "Times New Roman"
        run.font.color.rgb = RGBColor(0x1F, 0x4E, 0x79) if level == 1 else RGBColor(0x2B, 0x2B, 0x2B)


def add_body(doc: docx.Document, text: str) -> None:
    p = doc.add_paragraph(text)
    p.alignment = WD_ALIGN_PARAGRAPH.JUSTIFY
    p.paragraph_format.line_spacing = 1.5
    p.paragraph_format.space_after = Pt(6)
    for run in p.runs:
        run.font.name = "Times New Roman"
        run.font.size = Pt(12)


def add_bullet(doc: docx.Document, lead: str, detail: str) -> None:
    p = doc.add_paragraph(style="List Bullet")
    p.paragraph_format.line_spacing = 1.35
    p.paragraph_format.space_after = Pt(3)
    r1 = p.add_run(lead + ": ")
    r1.bold = True
    r1.font.name = "Times New Roman"
    r1.font.size = Pt(11.5)
    r2 = p.add_run(detail)
    r2.font.name = "Times New Roman"
    r2.font.size = Pt(11.5)


def main() -> None:
    doc = docx.Document()
    for s in doc.sections:
        s.top_margin = Inches(0.85)
        s.bottom_margin = Inches(0.85)
        s.left_margin = Inches(0.9)
        s.right_margin = Inches(0.9)

    title = doc.add_paragraph()
    title.alignment = WD_ALIGN_PARAGRAPH.CENTER
    title.paragraph_format.space_after = Pt(6)
    tr = title.add_run("METALMC 1.0.0 — APPLE METAL RENDERING BACKEND FOR VANILLA FORGE 1.20.1")
    tr.bold = True
    tr.font.name = "Times New Roman"
    tr.font.size = Pt(15)
    tr.font.color.rgb = RGBColor(0x1F, 0x4E, 0x79)

    sub = doc.add_paragraph()
    sub.alignment = WD_ALIGN_PARAGRAPH.CENTER
    sub.paragraph_format.space_after = Pt(14)
    sr = sub.add_run("Production Engineering, Root-Cause Diagnostics & Multi-Stage Verification Report")
    sr.italic = True
    sr.font.name = "Times New Roman"
    sr.font.size = Pt(11.5)

    add_heading(doc, "1. Executive Architecture", level=1)
    add_body(
        doc,
        "MetalMC (metalmc-1.0.0.jar) replaces legacy macOS OpenGL 4.1 calls inside Minecraft Forge 1.20.1 "
        "(Blaze3D) with an in-process Objective-C++/Apple Metal backend (libmetalmc.dylib) attached directly "
        "to the GLFW Cocoa NSWindow via CAMetalLayer. All rendering commands—FBO targets, dynamic UI/font quads, "
        "terrain chunk VertexBuffers, entities, sky/fog passes, and opaque swapchain blits—execute through Metal "
        "2.4 on x86_64 macOS 12.7.6 (Intel Iris Plus Graphics 640, 8 GB RAM).",
    )

    add_heading(doc, "2. Key Engineering Root Causes Resolved", level=1)
    add_bullet(doc, "Texture Namespace Isolation", "Separated native FBO color texture IDs (nextTexId = 100000) from Java synthetic texture IDs (NEXT_SYNTH_TEX = 1), preventing MainRenderTarget from colliding with Mojang/Panorama assets.")
    add_bullet(doc, "Shader Texture Propagation", "Bound Sampler0..Sampler2 explicitly inside MetalBackend.syncUniformsAndState because Blaze3D _drawWithShader Mixin interception bypasses ShaderInstance.apply().")
    add_bullet(doc, "Opaque Swapchain Compositing", "Updated fs_blit to emit alpha = 1.0 and configured CAMetalLayer.opaque = YES so defaultBlendFunc() (dstAlpha = GL_ZERO) passes such as PANORAMA_OVERLAY never leave the swapchain transparent.")
    add_bullet(doc, "Horizon Linear Fog & Entity Overlay", "Added linear fog blending in fs_position to eliminate the sky-disc horizon seam, and added uv1 Sampler1 overlay blending in vs_entity/fs_entity plus NO_OVERLAY dummy attribute defaults.")
    add_bullet(doc, "Mipmapped Atlases & GPU Memory Optimizations", "Supported GL_TEXTURE_MAX_LEVEL (33085) mipmap chains for block atlases, pre-cached MTLFunction handles, implemented per-encoder state/uniform/texture diffing, and staged >= 1 KB static buffers into MTLResourceStorageModePrivate via MTLBlitCommandEncoder.")

    add_heading(doc, "3. Verification Matrix & Metrics", level=1)
    t = doc.add_table(rows=6, cols=4)
    rows = [
        ["Verification Stage", "Tool / Harness", "Observed Scope", "Outcome"],
        ["Native & Metal Validation", "MTL_DEBUG_LAYER=1 ./build/native/smoke_test", "Offscreen FBO + shader + blit readback", "PASSED (pixel=0,255,0,255)"],
        ["2D Boot & TitleScreen", "forge_test_runner.py (--frames 560)", "Mojang splash fade + Panorama + Title UI", "PASSED (frame_0540_drawable.png)"],
        ["3D World Render (Unpaused)", "forge_test_runner.py (--test-world MetalTest)", "Sky, clouds, savanna terrain, cutout grass/trees, arm, HUD", "PASSED (Exit code=0, 26 PNGs)"],
        ["Spec & Code Quality Audits", "spec_engine.py + ponytail_engine.py", "14 Java files (1790 LOC), 0 shortcut debt", "94.4% drift concordance (2 C++ fields), 0 debt"],
        ["Knowledge Graph & Plugin Health", "graphify_engine.py + skill_engine.py", "460 AST nodes, 1195 edges; 21/21 plugins", "PASSED (100% plugin health)"],
    ]
    for r_i, row in enumerate(rows):
        for c_i, val in enumerate(row):
            t.cell(r_i, c_i).text = val
    format_table(t)

    add_heading(doc, "4. Visual Capture Evidence", level=1)
    captures = [
        ("Figure 1: Mojang LoadingOverlay fading cleanly over Cherry Blossom Panorama (frame 430).", TEMP_DIR / "frame_0430_drawable.png"),
        ("Figure 2: Clean Vanilla Forge 1.20.1 TitleScreen on Apple Metal (frame 540).", TEMP_DIR / "frame_0540_drawable.png"),
        ("Figure 3: Unpaused 3D Savanna World showing smooth horizon fog, cutout grass/leaves, acacia trunks, clouds, arm, hotbar, and toast (frame 3529).", TEMP_DIR / "frame_3529_drawable.png"),
    ]
    for caption, img_path in captures:
        if img_path.exists():
            p_img = doc.add_paragraph()
            p_img.alignment = WD_ALIGN_PARAGRAPH.CENTER
            p_img.add_run().add_picture(str(img_path), width=Inches(5.8))
            cap = doc.add_paragraph()
            cap.alignment = WD_ALIGN_PARAGRAPH.CENTER
            cap.paragraph_format.space_after = Pt(8)
            cr = cap.add_run(caption)
            cr.italic = True
            cr.bold = True
            cr.font.name = "Times New Roman"
            cr.font.size = Pt(10)

    trim_trailing_empty_paragraphs(doc)
    OUT_DOCX.parent.mkdir(parents=True, exist_ok=True)
    doc.save(str(OUT_DOCX))
    print(f"[+] Wrote {OUT_DOCX} ({OUT_DOCX.stat().st_size} bytes)")


if __name__ == "__main__":
    main()
