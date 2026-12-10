# SPDX-License-Identifier: Apache-2.0
"""Render icon.svg to the app icons for every OS (developer tool; run after changing icon.svg).

Needs Playwright with Chromium (to rasterize the SVG) and Pillow (to write .ico/.icns); both are
used only here, never shipped:  python packaging/icons/make_icons.py
"""
import os
from pathlib import Path

from PIL import Image
from playwright.sync_api import sync_playwright

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]


def render(svg: Path, png: Path, size: int) -> None:
    with sync_playwright() as p:
        exe = os.environ.get("PW_CHROMIUM")
        browser = p.chromium.launch(executable_path=exe) if exe else p.chromium.launch()
        page = browser.new_page(viewport={"width": size, "height": size})
        page.set_content(f"<html><body style='margin:0;background:transparent'>"
                         f"<img src='data:image/svg+xml;base64,{__import__('base64').b64encode(svg.read_bytes()).decode()}'"
                         f" width='{size}' height='{size}'></body></html>")
        page.screenshot(path=str(png), omit_background=True, clip={"x": 0, "y": 0, "width": size, "height": size})
        browser.close()


def main() -> None:
    master = HERE / "icon-1024.png"
    render(HERE / "icon.svg", master, 1024)
    img = Image.open(master).convert("RGBA")
    img.resize((256, 256), Image.LANCZOS).save(HERE / "icon-256.png")
    img.resize((256, 256), Image.LANCZOS).save(ROOT / "java/app/src/main/resources/tornado-perf/web/logo.png")
    img.save(ROOT / "packaging/windows/icon.ico", sizes=[(16, 16), (24, 24), (32, 32), (48, 48), (64, 64),
                                                         (128, 128), (256, 256)])
    img.save(ROOT / "packaging/macos/icon.icns")
    print("icons written")


if __name__ == "__main__":
    main()
