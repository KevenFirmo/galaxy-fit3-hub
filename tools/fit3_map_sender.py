#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""fit3_map_sender.py: Build, preview, and send live .f3m map frames to Galaxy Fit3 over Bluetooth.

Examples:
    # 1. Generate 64x64 app icon for build_f3x.py
    python tools/fit3_map_sender.py --make-icon tools/map_icon.png

    # 2. Generate a demo live navigation frame (.f3m) and preview PNG
    python tools/fit3_map_sender.py --demo local/live.f3m --preview local/live_preview.png

    # 3. Convert any 256x272 (or any size) map image into a .f3m frame
    python tools/fit3_map_sender.py --image map.png --out local/live.f3m --seq 1 --nav --turn right --dist 180 --street "Av. Paulista" --eta 12 --total 3400 --speed 38 --zoom 16

    # 4. Send a .f3m frame directly to the Galaxy Fit3 over Bluetooth RFCOMM
    python tools/fit3_map_sender.py --send local/live.f3m --addr AA:BB:CC:DD:EE:FF
"""
import argparse
import os
import struct
import sys
import unicodedata
import zlib

import numpy as np
from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
sys.path.insert(0, os.path.join(ROOT, "src", "device"))

F3M_MAGIC = b"F3M1"
F3M_VER = 1
MAP_W = 256
MAP_H = 296
MAP_IMG_SIZE = 64 + (MAP_W * MAP_H) // 2  # 37,952 bytes
HEADER_STRUCT = struct.Struct("<4sHHIIHHBBHHHII44s48s")
assert HEADER_STRUCT.size == 128

FLAG_NAV = 1 << 0
FLAG_GPS = 1 << 1
FLAG_BUZZ = 1 << 2

TURN_CODES = {
    "none": 0,
    "straight": 1,
    "left": 2,
    "right": 3,
    "slight_left": 4,
    "slight_right": 5,
    "uturn": 6,
    "arrive": 7,
    "roundabout": 8,
}

# Fixed 16-color dark navigation map palette (R, G, B) — high contrast for AMOLED
MAP_PALETTE_RGB = [
    (18, 22, 28),     # 0: background / land (dark slate)
    (28, 36, 46),     # 1: building footprints
    (22, 58, 42),     # 2: parks / green areas
    (16, 52, 88),     # 3: water / rivers
    (56, 66, 80),     # 4: minor roads
    (92, 104, 122),   # 5: secondary roads
    (155, 165, 180),  # 6: primary roads
    (235, 185, 65),   # 7: highways / avenues
    (45, 130, 255),   # 8: active route polyline
    (95, 185, 255),   # 9: route highlight / border
    (0, 220, 130),    # 10: user position / heading arrow
    (255, 75, 75),    # 11: destination pin / alert
    (255, 255, 255),  # 12: white labels / arrow border
    (190, 200, 212),  # 13: light gray accents
    (110, 82, 42),    # 14: pedestrian / paths
    (255, 145, 40),   # 15: traffic / POI marker
]


def to_ascii(text: str, max_len: int) -> bytes:
    """Transliterate accents to plain ASCII (watch-face fonts are ASCII-only)."""
    norm = unicodedata.normalize("NFKD", text or "")
    clean = "".join(ch for ch in norm if 32 <= ord(ch) < 127)
    return clean.encode("ascii")[: max_len - 1].ljust(max_len, b"\x00")


def encode_indexed4_opaque(im: Image.Image, fixed_palette=False) -> bytes:
    """Convert an RGB image (256x272) into LVGL LV_IMG_CF_INDEXED_4BIT (64B BGRA palette + 4bpp)."""
    im = im.convert("RGB").resize((MAP_W, MAP_H), Image.Resampling.LANCZOS)
    if fixed_palette:
        pal_im = Image.new("P", (1, 1))
        flat = []
        for r, g, b in MAP_PALETTE_RGB:
            flat.extend([r, g, b])
        flat.extend([0, 0, 0] * (256 - len(MAP_PALETTE_RGB)))
        pal_im.putpalette(flat)
        q = im.quantize(palette=pal_im, dither=Image.Dither.NONE)
        pal_rgb = MAP_PALETTE_RGB
    else:
        q = im.quantize(colors=16, method=Image.Quantize.MEDIANCUT, dither=Image.Dither.FLOYDSTEINBERG)
        raw_pal = q.getpalette()[:48]
        pal_rgb = [(raw_pal[i], raw_pal[i + 1], raw_pal[i + 2]) for i in range(0, 48, 3)]

    # LVGL 4-bit indexed palette: 16 entries of (B, G, R, A)
    pal_bytes = bytearray()
    for r, g, b in pal_rgb:
        pal_bytes.extend((b, g, r, 255))

    idx = np.asarray(q, dtype=np.uint8) & 0x0F
    packed = ((idx[:, 0::2] << 4) | idx[:, 1::2]).tobytes()
    out = bytes(pal_bytes) + packed
    assert len(out) == MAP_IMG_SIZE
    return out


def pack_f3m(
    img_bytes: bytes,
    seq: int = 1,
    nav: bool = False,
    gps: bool = True,
    buzz: bool = False,
    turn_code: int = 0,
    zoom: int = 16,
    heading: int = 0,
    speed_kmh: int = 0,
    eta_min: int = 0,
    dist_turn_m: int = 0,
    dist_total_m: int = 0,
    turn_text: str = "",
    info_text: str = "",
) -> bytes:
    assert len(img_bytes) == MAP_IMG_SIZE
    flags = (FLAG_NAV if nav else 0) | (FLAG_GPS if gps else 0) | (FLAG_BUZZ if buzz else 0)
    crc = zlib.crc32(img_bytes) & 0xFFFFFFFF
    hdr = HEADER_STRUCT.pack(
        F3M_MAGIC,
        F3M_VER,
        flags,
        seq,
        crc,
        MAP_W,
        MAP_H,
        turn_code,
        zoom,
        heading % 360,
        min(speed_kmh, 999),
        min(eta_min, 9999),
        dist_turn_m,
        dist_total_m,
        to_ascii(turn_text, 44),
        to_ascii(info_text, 48),
    )
    return hdr + img_bytes


def decode_f3m_to_image(data: bytes) -> tuple[dict, Image.Image]:
    if len(data) != HEADER_STRUCT.size + MAP_IMG_SIZE:
        raise ValueError(f"Invalid .f3m size: {len(data)} (expected {HEADER_STRUCT.size + MAP_IMG_SIZE})")
    vals = HEADER_STRUCT.unpack_from(data, 0)
    magic, ver, flags, seq, crc, w, h, turn_code, zoom, heading, speed, eta, dturn, dtotal, ttxt, itxt = vals
    if magic != F3M_MAGIC or ver != F3M_VER or w != MAP_W or h != MAP_H:
        raise ValueError("Invalid .f3m header")
    payload = data[HEADER_STRUCT.size :]
    if (zlib.crc32(payload) & 0xFFFFFFFF) != crc:
        raise ValueError("CRC mismatch in .f3m")

    pal = []
    for i in range(16):
        b, g, r, a = payload[i * 4 : i * 4 + 4]
        pal.append((r, g, b))
    raw = np.frombuffer(payload[64:], dtype=np.uint8).reshape(h, w // 2)
    idx = np.empty((h, w), dtype=np.uint8)
    idx[:, 0::2] = raw >> 4
    idx[:, 1::2] = raw & 0x0F
    rgb = np.array(pal, dtype=np.uint8)[idx]
    meta = dict(
        seq=seq,
        flags=flags,
        turn_code=turn_code,
        zoom=zoom,
        heading=heading,
        speed_kmh=speed,
        eta_min=eta,
        dist_turn_m=dturn,
        dist_total_m=dtotal,
        turn_text=ttxt.rstrip(b"\x00").decode("ascii", "replace"),
        info_text=itxt.rstrip(b"\x00").decode("ascii", "replace"),
    )
    return meta, Image.fromarray(rgb, mode="RGB")


def render_demo_map() -> Image.Image:
    """Render a crisp dark-mode street navigation map for local testing."""
    im = Image.new("RGB", (MAP_W, MAP_H), MAP_PALETTE_RGB[0])
    d = ImageDraw.Draw(im)

    # Park & river
    d.polygon([(0, 0), (88, 0), (74, 110), (0, 96)], fill=MAP_PALETTE_RGB[2])
    d.polygon([(190, 170), (256, 155), (256, 272), (175, 272)], fill=MAP_PALETTE_RGB[3])

    # City blocks
    for bx, by, bw, bh in [(96, 18, 42, 34), (154, 24, 48, 36), (18, 124, 52, 42), (96, 128, 44, 48), (158, 112, 46, 36), (20, 194, 54, 46)]:
        d.rectangle([bx, by, bx + bw, by + bh], fill=MAP_PALETTE_RGB[1])

    # Minor street grid
    for x in (48, 148, 214):
        d.line([(x, 0), (x, MAP_H)], fill=MAP_PALETTE_RGB[4], width=4)
    for y in (68, 178, 242):
        d.line([(0, y), (MAP_W, y)], fill=MAP_PALETTE_RGB[4], width=4)

    # Primary avenues
    d.line([(0, 108), (256, 108)], fill=MAP_PALETTE_RGB[6], width=10)
    d.line([(84, 0), (84, MAP_H)], fill=MAP_PALETTE_RGB[6], width=10)
    d.line([(0, 210), (256, 46)], fill=MAP_PALETTE_RGB[7], width=7)

    # Active route polyline (south -> north, then turn right onto Av. Paulista)
    route = [(84, 268), (84, 108), (242, 108)]
    d.line(route, fill=MAP_PALETTE_RGB[9], width=12)
    d.line(route, fill=MAP_PALETTE_RGB[8], width=8)

    # Destination pin
    d.ellipse([226, 96, 246, 116], fill=MAP_PALETTE_RGB[11], outline=MAP_PALETTE_RGB[12], width=2)

    # User heading arrow at (84, 186) pointing up
    arrow = [(84, 168), (97, 198), (84, 191), (71, 198)]
    d.polygon(arrow, fill=MAP_PALETTE_RGB[10], outline=MAP_PALETTE_RGB[12])
    return im


def make_app_icon(out_path: str):
    """Generate a clean 64x64 transparent PNG icon for the Fit3 Hub."""
    im = Image.new("RGBA", (64, 64), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    # Rounded blue badge
    d.rounded_rectangle([2, 2, 61, 61], radius=16, fill=(28, 92, 210, 255))
    # Folded map cards inside
    d.polygon([(12, 18), (25, 13), (25, 48), (12, 52)], fill=(195, 225, 255, 255))
    d.polygon([(25, 13), (39, 18), (39, 52), (25, 48)], fill=(145, 195, 245, 255))
    d.polygon([(39, 18), (52, 13), (52, 48), (39, 52)], fill=(195, 225, 255, 255))
    # Route line across map
    d.line([(16, 44), (28, 30), (42, 34), (48, 22)], fill=(0, 210, 120, 255), width=4)
    # Red location pin
    d.ellipse([26, 15, 38, 27], fill=(240, 60, 60, 255), outline=(255, 255, 255, 255), width=2)
    d.polygon([(28, 24), (36, 24), (32, 33)], fill=(240, 60, 60, 255))
    os.makedirs(os.path.dirname(os.path.abspath(out_path)), exist_ok=True)
    im.save(out_path)
    print(f"Wrote 64x64 icon: {out_path}")


def send_f3m_bluetooth(f3m_path: str, addr: str):
    import f3_flash as F
    import f3_link as L

    data = open(f3m_path, "rb").read()
    meta, _ = decode_f3m_to_image(data)
    print(f"Validated {f3m_path}: seq={meta['seq']} ({len(data)} bytes) -> /user/map/live.f3m")
    link = L.open_link(addr)
    try:
        F.write_file(link, data, "/user/map/live.f3m", trace=print)
    finally:
        link.close()
    print("Sent /user/map/live.f3m successfully!")


def main():
    ap = argparse.ArgumentParser(description="Fit3 Live Map (.f3m) builder, previewer, and Bluetooth sender")
    ap.add_argument("--make-icon", metavar="PNG", help="generate 64x64 map app icon PNG")
    ap.add_argument("--demo", metavar="OUT_F3M", help="generate a demo navigation .f3m frame")
    ap.add_argument("--image", metavar="IMG", help="convert an input image to .f3m")
    ap.add_argument("--out", metavar="OUT_F3M", help="output .f3m path (with --image)")
    ap.add_argument("--preview", metavar="PNG", help="decode the generated .f3m back to PNG for inspection")
    ap.add_argument("--send", metavar="F3M", help="send an existing .f3m file to the Fit3 over Bluetooth RFCOMM")
    ap.add_argument("--addr", default=os.environ.get("F3_ADDR", ""), help="Fit3 Bluetooth MAC address")
    ap.add_argument("--seq", type=int, default=1)
    ap.add_argument("--nav", action="store_true")
    ap.add_argument("--buzz", action="store_true")
    ap.add_argument("--turn", choices=sorted(TURN_CODES), default="right")
    ap.add_argument("--dist", type=int, default=180, help="distance to next turn (m)")
    ap.add_argument("--total", type=int, default=3400, help="total remaining distance (m)")
    ap.add_argument("--eta", type=int, default=12, help="ETA in minutes")
    ap.add_argument("--speed", type=int, default=38, help="speed in km/h")
    ap.add_argument("--zoom", type=int, default=16)
    ap.add_argument("--street", default="Av. Paulista")
    ap.add_argument("--info", default="")
    args = ap.parse_args()

    if args.make_icon:
        make_app_icon(args.make_icon)

    f3m_out = None
    if args.demo:
        im = render_demo_map()
        payload = encode_indexed4_opaque(im, fixed_palette=True)
        blob = pack_f3m(
            payload,
            seq=args.seq,
            nav=True,
            gps=True,
            buzz=args.buzz,
            turn_code=TURN_CODES[args.turn],
            zoom=args.zoom,
            heading=0,
            speed_kmh=args.speed,
            eta_min=args.eta,
            dist_turn_m=args.dist,
            dist_total_m=args.total,
            turn_text=args.street,
            info_text=args.info,
        )
        os.makedirs(os.path.dirname(os.path.abspath(args.demo)), exist_ok=True)
        open(args.demo, "wb").write(blob)
        f3m_out = args.demo
        print(f"Wrote demo .f3m: {args.demo} ({len(blob)} bytes)")

    elif args.image:
        if not args.out:
            ap.error("--out is required with --image")
        im = Image.open(args.image)
        payload = encode_indexed4_opaque(im, fixed_palette=False)
        blob = pack_f3m(
            payload,
            seq=args.seq,
            nav=args.nav,
            gps=True,
            buzz=args.buzz,
            turn_code=TURN_CODES[args.turn],
            zoom=args.zoom,
            speed_kmh=args.speed,
            eta_min=args.eta,
            dist_turn_m=args.dist,
            dist_total_m=args.total,
            turn_text=args.street,
            info_text=args.info,
        )
        os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
        open(args.out, "wb").write(blob)
        f3m_out = args.out
        print(f"Wrote .f3m: {args.out} ({len(blob)} bytes)")

    if args.preview:
        src = f3m_out or args.send
        if not src:
            ap.error("--preview requires --demo, --image, or --send")
        meta, im = decode_f3m_to_image(open(src, "rb").read())
        os.makedirs(os.path.dirname(os.path.abspath(args.preview)), exist_ok=True)
        im.save(args.preview)
        print(f"Decoded preview {args.preview}: {meta}")

    if args.send:
        send_f3m_bluetooth(args.send, args.addr)


if __name__ == "__main__":
    main()
