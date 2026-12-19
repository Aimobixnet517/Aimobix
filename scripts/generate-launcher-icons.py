#!/usr/bin/env python3
"""Renders crisp PNG launcher icon fallbacks (mdpi..xxxhdpi) from the canonical Aimobix vector A path."""
from __future__ import annotations

import math
import re
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RES_DIR = ROOT / "app" / "src" / "main" / "res"

# Canonical Aimobix A paths (viewBox 0 0 100 100) — exact vector trace of brand A.
OUTER_D = (
    "M 46.69,11.97 L 46.69,21.43 "
    "Q 47.69,21.65 49.25,20.38 "
    "C 51.35,18.95 54.65,19.10 56.60,21.05 "
    "L 90.02,81.75 "
    "Q 93.65,87.37 88.69,88.23 "
    "Q 86.05,88.49 83.40,87.04 "
    "L 53.31,73.15 "
    "Q 50.00,71.50 46.69,73.15 "
    "L 16.60,87.04 "
    "Q 13.95,88.49 11.31,88.23 "
    "Q 6.35,87.37 9.98,81.75 Z"
)

INNER_D = (
    "M 48.81,42.06 L 31.28,69.05 "
    "Q 29.30,71.96 33.00,70.77 "
    "L 47.69,65.41 "
    "Q 50.00,64.42 52.31,65.41 "
    "L 67.00,70.77 "
    "Q 70.70,71.96 68.72,69.05 "
    "L 50.79,42.06 "
    "Q 49.80,40.08 48.81,42.06 Z"
)

SIZES = {
    "mipmap-mdpi": 48,
    "mipmap-hdpi": 72,
    "mipmap-xhdpi": 96,
    "mipmap-xxhdpi": 144,
    "mipmap-xxxhdpi": 192,
}


def parse_poly(d: str) -> list[tuple[float, float]]:
    tokens = re.findall(r"[MLQCZ]|[-+]?\d*\.?\d+", d)
    pts: list[tuple[float, float]] = []
    i = 0
    cur = (0.0, 0.0)
    cmd = None
    while i < len(tokens):
        if tokens[i] in "MLQCZ":
            cmd = tokens[i]
            i += 1
        if cmd in ("M", "L"):
            cur = (float(tokens[i]), float(tokens[i + 1]))
            i += 2
            pts.append(cur)
        elif cmd == "Q":
            x1, y1, x2, y2 = map(float, tokens[i : i + 4])
            i += 4
            x0, y0 = cur
            for k in range(1, 21):
                t = k / 20.0
                u = 1.0 - t
                pts.append((u * u * x0 + 2 * u * t * x1 + t * t * x2, u * u * y0 + 2 * u * t * y1 + t * t * y2))
            cur = (x2, y2)
        elif cmd == "C":
            x1, y1, x2, y2, x3, y3 = map(float, tokens[i : i + 6])
            i += 6
            x0, y0 = cur
            for k in range(1, 21):
                t = k / 20.0
                u = 1.0 - t
                pts.append(
                    (
                        u**3 * x0 + 3 * u * u * t * x1 + 3 * u * t * t * x2 + t**3 * x3,
                        u**3 * y0 + 3 * u * u * t * y1 + 3 * u * t * t * y2 + t**3 * y3,
                    )
                )
            cur = (x3, y3)
        elif cmd == "Z":
            if pts:
                pts.append(pts[0])
    return pts


def inside(px: float, py: float, poly: list[tuple[float, float]]) -> bool:
    ok = False
    j = len(poly) - 1
    for i in range(len(poly)):
        xi, yi = poly[i]
        xj, yj = poly[j]
        if ((yi > py) != (yj > py)) and (px < (xj - xi) * (py - yi) / (yj - yi + 1e-12) + xi):
            ok = not ok
        j = i
    return ok


def gradient_color(nx: float, ny: float) -> tuple[float, float, float]:
    stops = [
        (0.0, (255.0, 224.0, 71.0)),
        (0.34, (255.0, 169.0, 11.0)),
        (0.68, (255.0, 109.0, 0.0)),
        (1.0, (248.0, 57.0, 2.0)),
    ]
    t = ((nx - 24.0) * 58.0 + (ny - 12.0) * 78.0) / (58.0 * 58.0 + 78.0 * 78.0)
    t = max(0.0, min(1.0, t))
    for i in range(len(stops) - 1):
        t0, c0 = stops[i]
        t1, c1 = stops[i + 1]
        if t0 <= t <= t1:
            f = (t - t0) / (t1 - t0)
            return tuple(c0[k] + (c1[k] - c0[k]) * f for k in range(3))  # type: ignore[return-value]
    return stops[-1][1]


def render_icon(size: int, round_mask: bool, out_path: Path) -> None:
    # 2x supersampling for silky anti-aliased edges
    ss = size * 2
    outer = parse_poly(OUTER_D)
    inner = parse_poly(INNER_D)
    buf = bytearray(ss * ss * 4)
    scale_logo = 0.64  # Adaptive safe-zone ratio inside full square
    offset = 50.0 * (1.0 - scale_logo)
    half = ss / 2.0
    corner_r = ss * 0.22

    for y in range(ss):
        for x in range(ss):
            dx = abs(x + 0.5 - half)
            dy = abs(y + 0.5 - half)
            alpha = 1.0
            if round_mask:
                dist = math.hypot(dx, dy)
                if dist > half:
                    alpha = 0.0
                elif dist > half - 1.0:
                    alpha = max(0.0, half - dist)
            else:
                qx = max(0.0, dx - (half - corner_r))
                qy = max(0.0, dy - (half - corner_r))
                dist = math.hypot(qx, qy)
                if dist > corner_r:
                    alpha = 0.0
                elif dist > corner_r - 1.0:
                    alpha = max(0.0, corner_r - dist)

            if alpha <= 0.0:
                continue

            u = (x + 0.5) * 100.0 / ss
            v = (y + 0.5) * 100.0 / ss
            # Subtle ambient ember glow centered behind the A
            glow_d = math.hypot((u - 50.0) / 34.0, (v - 54.0) / 34.0)
            glow = max(0.0, 1.0 - glow_d) ** 2.4 * 0.34
            bg_r = 6.0 + glow * 255.0
            bg_g = 6.0 + glow * 110.0
            bg_b = 8.0 + glow * 12.0

            lx = (u - offset) / scale_logo
            ly = (v - offset) / scale_logo
            if inside(lx, ly, outer) and not inside(lx, ly, inner):
                fg_r, fg_g, fg_b = gradient_color(lx, ly)
            else:
                fg_r, fg_g, fg_b = bg_r, bg_g, bg_b

            idx = (y * ss + x) * 4
            buf[idx] = max(0, min(255, int(fg_r)))
            buf[idx + 1] = max(0, min(255, int(fg_g)))
            buf[idx + 2] = max(0, min(255, int(fg_b)))
            buf[idx + 3] = max(0, min(255, int(alpha * 255.0)))

    out_path.parent.mkdir(parents=True, exist_ok=True)
    tmp_pam = out_path.with_suffix(".pam")
    header = f"P7\nWIDTH {ss}\nHEIGHT {ss}\nDEPTH 4\nMAXVAL 255\nTUPLTYPE RGB_ALPHA\nENDHDR\n".encode("ascii")
    tmp_pam.write_bytes(header + buf)
    subprocess.run(["convert", str(tmp_pam), "-resize", f"{size}x{size}", str(out_path)], check=True)
    tmp_pam.unlink(missing_ok=True)


def main() -> None:
    for folder, px in SIZES.items():
        render_icon(px, round_mask=False, out_path=RES_DIR / folder / "ic_launcher.png")
        render_icon(px, round_mask=True, out_path=RES_DIR / folder / "ic_launcher_round.png")
        print(f"Generated {folder} ({px}px)")


if __name__ == "__main__":
    main()
