#!/usr/bin/env python3
"""Generate a compact ICC v2 Display P3 profile (matrix/TRC, D50 PCS).

Primaries: SMPTE ST 2110-50 / Display P3 (D65). Transfer function: sRGB
(IEC 61966-2-1), sampled to a 1024-entry ICC v2 curveType. Colorants are
Bradford-adapted from D65 to the ICC PCS illuminant D50, as required for a
v2 display profile. Deterministic output (fixed date, zero profile ID).

Usage: python3 tools/make_display_p3_icc.py [--out app/src/main/assets/display_p3.icc]
"""
from __future__ import annotations

import argparse
import struct
from pathlib import Path

D65 = (0.3127, 0.3290)
D50 = (0.3457, 0.3585)
P3_PRIMARIES = ((0.680, 0.320), (0.265, 0.690), (0.150, 0.060))


def xy_to_xyz(xy: tuple[float, float], luminance: float = 1.0) -> tuple[float, float, float]:
    x, y = xy
    if y == 0.0:
        raise ValueError("zero chromaticity y")
    return x * luminance / y, luminance, (1.0 - x - y) * luminance / y


def mat_mul(a, b):
    return [[sum(a[i][k] * b[k][j] for k in range(3)) for j in range(3)] for i in range(3)]


def mat_vec(a, v):
    return [sum(a[i][k] * v[k] for k in range(3)) for i in range(3)]


def inv3(m):
    det = (m[0][0] * (m[1][1] * m[2][2] - m[1][2] * m[2][1])
           - m[0][1] * (m[1][0] * m[2][2] - m[1][2] * m[2][0])
           + m[0][2] * (m[1][0] * m[2][1] - m[1][1] * m[2][0]))
    if abs(det) < 1e-15:
        raise ValueError("singular matrix")
    cof = [[0.0] * 3 for _ in range(3)]
    for i in range(3):
        for j in range(3):
            rows = [r for r in range(3) if r != i]
            cols = [c for c in range(3) if c != j]
            minor = m[rows[0]][cols[0]] * m[rows[1]][cols[1]] - m[rows[0]][cols[1]] * m[rows[1]][cols[0]]
            cof[j][i] = ((-1) ** (i + j)) * minor / det
    return cof


def rgb_to_xyz(primaries, white_xy):
    # Columns are xyY->XYZ of primaries with Y=1, then scaled so white maps to Y=1.
    p = [[0.0] * 3 for _ in range(3)]
    for j, xy in enumerate(primaries):
        x, y = xy
        p[0][j], p[1][j], p[2][j] = x / y, 1.0, (1.0 - x - y) / y
    w = xy_to_xyz(white_xy)
    s = mat_vec(inv3(p), w)
    return [[p[i][j] * s[j] for j in range(3)] for i in range(3)]


def bradford_adapt(src_xy, dst_xy):
    # Standard Bradford cone response matrix (linear RGB->cone).
    m = [[0.8951, 0.2664, -0.1614],
         [-0.7502, 1.7135, 0.0367],
         [0.0389, -0.0685, 1.0296]]
    mi = inv3(m)
    src = mat_vec(m, xy_to_xyz(src_xy))
    dst = mat_vec(m, xy_to_xyz(dst_xy))
    scale = [[dst[i] / src[i] if i == j else 0.0 for j in range(3)] for i in range(3)]
    return mat_mul(mi, mat_mul(scale, m))


def s15(v: float) -> int:
    return round(v * 65536.0)


def xyz_tag(x: float, y: float, z: float) -> bytes:
    return b"XYZ " + b"\0\0\0\0" + struct.pack(">iii", s15(x), s15(y), s15(z))


def curve_tag() -> bytes:
    # ICC v2 curveType: 1024 samples of the sRGB EOTF, device code -> linear.
    vals = []
    for i in range(1024):
        x = i / 1023.0
        y = x / 12.92 if x <= 0.04045 else ((x + 0.055) / 1.055) ** 2.4
        vals.append(max(0, min(65535, round(y * 65535.0))))
    return b"curv" + b"\0\0\0\0" + struct.pack(">I", len(vals)) + struct.pack(f">{len(vals)}H", *vals)


def desc_tag(text: str) -> bytes:
    # ICC v2 textDescriptionType (ASCII + empty Unicode/ScriptCode/Macintosh).
    raw = text.encode("ascii") + b"\0"
    return (b"desc" + b"\0\0\0\0" + struct.pack(">I", len(raw)) + raw
            + struct.pack(">II", 0, 0) + struct.pack(">H", 0) + b"\0" + bytes(67))


def text_tag(text: str) -> bytes:
    return b"text" + b"\0\0\0\0" + text.encode("ascii") + b"\0"


def matrix_tag(m) -> bytes:
    return b"sf32" + b"\0\0\0\0" + struct.pack(">9i", *(s15(m[i][j]) for i in range(3) for j in range(3)))


def build_profile() -> tuple[bytes, dict]:
    p3_to_xyz_d65 = rgb_to_xyz(P3_PRIMARIES, D65)
    adapt = bradford_adapt(D65, D50)
    p3_to_xyz_d50 = mat_mul(adapt, p3_to_xyz_d65)
    colorants = {
        "rXYZ": xyz_tag(p3_to_xyz_d50[0][0], p3_to_xyz_d50[1][0], p3_to_xyz_d50[2][0]),
        "gXYZ": xyz_tag(p3_to_xyz_d50[0][1], p3_to_xyz_d50[1][1], p3_to_xyz_d50[2][1]),
        "bXYZ": xyz_tag(p3_to_xyz_d50[0][2], p3_to_xyz_d50[1][2], p3_to_xyz_d50[2][2]),
    }
    trc = curve_tag()
    tags = {
        "bTRC": trc, "bXYZ": colorants["bXYZ"],
        "chad": matrix_tag(adapt),
        "cprt": text_tag("No copyright; generated from published P3/sRGB definitions"),
        "desc": desc_tag("Display P3"),
        "gTRC": trc, "gXYZ": colorants["gXYZ"],
        "rTRC": trc, "rXYZ": colorants["rXYZ"],
        "wtpt": xyz_tag(0.9642, 1.0, 0.8249),
    }
    count = len(tags)
    table_size = 4 + count * 12
    offset = 128 + table_size
    entries = []
    blobs = []
    for sig in sorted(tags):
        data = tags[sig]
        entries.append((sig.encode("ascii"), offset, len(data)))
        blobs.append(data)
        pad = (-len(data)) % 4
        if pad:
            blobs.append(bytes(pad))
        offset += len(data) + pad
    header = bytearray(128)
    struct.pack_into(">I", header, 0, offset)
    struct.pack_into(">I", header, 4, 0)             # preferred CMM
    struct.pack_into(">I", header, 8, 0x02100000)    # ICC v2.1.0
    header[12:16] = b"mntr"                           # display device
    header[16:20] = b"RGB "
    header[20:24] = b"XYZ "
    struct.pack_into(">HHHHHH", header, 24, 2026, 1, 1, 0, 0, 0)  # deterministic date
    header[36:40] = b"acsp"
    # platform (40), flags (44), manufacturer (48), model (52), attributes (56..63),
    # intent (64) all zero; PCS illuminant at 68:
    struct.pack_into(">iii", header, 68, s15(0.9642), s15(1.0), s15(0.8249))
    table = bytearray(struct.pack(">I", count))
    for sig, off, size in entries:
        table += struct.pack(">4sII", sig, off, size)
    profile = bytes(header) + bytes(table) + b"".join(blobs)
    assert len(profile) == offset
    info = {"size": len(profile), "p3D50": p3_to_xyz_d50, "adapt": adapt, "tags": sorted(tags)}
    return profile, info


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", type=Path, default=Path("app/src/main/assets/display_p3.icc"))
    args = ap.parse_args()
    profile, info = build_profile()
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_bytes(profile)
    print(f"wrote {args.out} ({info['size']} bytes) tags={','.join(info['tags'])}")
    print("P3(D65)->XYZ(D50) matrix:")
    for row in info["p3D50"]:
        print("  " + " ".join(f"{v:.6f}" for v in row))


if __name__ == "__main__":
    main()
