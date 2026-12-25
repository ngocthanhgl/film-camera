#!/usr/bin/env python3
"""Scene-robust JPEG/reference regression metrics (analysis only).

Noise is measured on low-gradient 32 px tiles after removing a fitted plane,
not from whole-image high-pass STD (which conflates foliage/texture with grain).
All images are normalized to the same analysis long edge before comparison.
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path

import numpy as np
from PIL import Image


def srgb_to_linear(x: np.ndarray) -> np.ndarray:
    return np.where(x <= 0.04045, x / 12.92, ((x + 0.055) / 1.055) ** 2.4)


def robust_plane_noise(tile: np.ndarray) -> tuple[float, float, float]:
    """Return luma/chroma robust noise in encoded 8-bit codes and lag-1 rho."""
    h, w, _ = tile.shape
    yy, xx = np.mgrid[-1:1:complex(h), -1:1:complex(w)]
    design = np.stack((np.ones(h * w), xx.ravel(), yy.ravel()), axis=1)
    flat = tile.reshape(-1, 3)
    coef, *_ = np.linalg.lstsq(design, flat, rcond=None)
    residual = (flat - design @ coef).reshape(h, w, 3)
    luma = residual @ np.array([0.2126, 0.7152, 0.0722])
    chroma = residual - luma[..., None]
    # MAD -> Gaussian sigma. Plane removal leaves enough DOF at 32x32.
    y_sigma = 1.4826 * np.median(np.abs(luma - np.median(luma))) * 255.0
    c_sigma = 1.4826 * np.median(np.abs(chroma - np.median(chroma))) * 255.0
    a = luma[:, :-1].ravel()
    b = luma[:, 1:].ravel()
    if np.std(a) < 1e-10 or np.std(b) < 1e-10:
        rho = 0.0
    else:
        rho = float(np.corrcoef(a, b)[0, 1])
    return float(y_sigma), float(c_sigma), rho if np.isfinite(rho) else 0.0


def measure(path: Path, long_edge: int, tile_size: int) -> dict:
    im = Image.open(path).convert("RGB")
    original_size = list(im.size)
    scale = long_edge / max(im.size)
    if scale < 1.0:
        im = im.resize((round(im.width * scale), round(im.height * scale)), Image.Resampling.LANCZOS)
    rgb = np.asarray(im, dtype=np.float64) / 255.0
    encoded_y = rgb @ np.array([0.2126, 0.7152, 0.0722])
    linear_y = srgb_to_linear(rgb) @ np.array([0.2126, 0.7152, 0.0722])
    h, w = encoded_y.shape
    candidates: dict[str, list[tuple[float, float, float, float]]] = {
        "shadow": [], "mid": [], "highlight": []
    }
    for y in range(0, h - tile_size + 1, tile_size):
        for x in range(0, w - tile_size + 1, tile_size):
            tile = rgb[y:y + tile_size, x:x + tile_size]
            ey = encoded_y[y:y + tile_size, x:x + tile_size]
            mean = float(np.mean(ey))
            band = "shadow" if mean < 0.25 else "highlight" if mean > 0.65 else "mid"
            # Flatness based on broad luminance gradients, not noise amplitude.
            gy, gx = np.gradient(ey)
            gradient = float(np.median(np.hypot(gx, gy)))
            y_noise, c_noise, rho = robust_plane_noise(tile)
            candidates[band].append((gradient, y_noise, c_noise, rho))
    noise = {}
    for band, rows in candidates.items():
        if not rows:
            noise[band] = None
            continue
        # First reject the more textured half by broad gradient. Within that
        # set use the lower-noise quartile: lowest gradient alone still picks
        # foliage with fine detail on real photographs. This estimates the
        # clean-patch noise floor, not the scene's average texture amplitude.
        rows.sort(key=lambda row: row[0])
        flat = rows[:max(8, len(rows) // 2)]
        flat.sort(key=lambda row: row[1])
        selected = flat[:max(4, min(32, len(flat) // 4))]
        noise[band] = {
            "tiles": len(selected),
            "gradientMedian": round(float(np.median([r[0] for r in selected])), 6),
            "lumaCodes": round(float(np.median([r[1] for r in selected])), 3),
            "chromaCodes": round(float(np.median([r[2] for r in selected])), 3),
            "lag1": round(float(np.median([r[3] for r in selected])), 3),
        }
    return {
        "file": str(path),
        "originalSize": original_size,
        "analysisSize": [im.width, im.height],
        "encodedY": {f"p{q}": round(float(np.percentile(encoded_y, q)), 5)
                     for q in (0.1, 1, 5, 50, 95, 99, 99.9)},
        "nearBlackFraction": round(float(np.mean(encoded_y < 0.02)), 5),
        "nearWhiteFraction": round(float(np.mean(encoded_y > 0.98)), 5),
        "anyChannelClipFraction": round(float(np.mean(np.max(rgb, axis=2) >= 254 / 255)), 5),
        "linearY": {f"p{q}": round(float(np.percentile(linear_y, q)), 6)
                    for q in (0.1, 1, 50, 99)},
        "flatTileNoise": noise,
    }


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("images", nargs="+", type=Path)
    parser.add_argument("--long-edge", type=int, default=1500)
    parser.add_argument("--tile", type=int, default=32)
    parser.add_argument("--out", type=Path)
    args = parser.parse_args()
    report = [measure(path, args.long_edge, args.tile) for path in args.images]
    text = json.dumps(report, indent=2)
    if args.out:
        args.out.write_text(text + "\n")
    print(text)


if __name__ == "__main__":
    main()
