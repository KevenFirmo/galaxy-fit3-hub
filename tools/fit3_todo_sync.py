#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""fit3_todo_sync.py: Generate To-Do app icon and push custom checklists to Galaxy Fit3 (/user/todo.dat).

Examples:
    python tools/fit3_todo_sync.py --make-icon tools/todo_icon.png
    python tools/fit3_todo_sync.py --addr AA:BB:CC:DD:EE:FF "Comprar cafe" "Academia" "Dentista 15h"
"""
import argparse
import os
import struct
import sys
import unicodedata

from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
sys.path.insert(0, os.path.join(ROOT, "src", "device"))

TODO_MAGIC = 0x31444F54  # "TOD1"
TODO_MAX = 16
TODO_LEN = 28


def to_ascii(text: str, max_len: int) -> bytes:
    norm = unicodedata.normalize("NFKD", text or "")
    clean = "".join(ch for ch in norm if 32 <= ord(ch) < 127)
    return clean.encode("ascii")[: max_len - 1].ljust(max_len, b"\x00")


def pack_todo(items: list[str], done_mask: int = 0) -> bytes:
    items = items[:TODO_MAX]
    buf = bytearray(struct.pack("<IHH", TODO_MAGIC, len(items), done_mask))
    for i in range(TODO_MAX):
        buf.extend(to_ascii(items[i] if i < len(items) else "", TODO_LEN))
    return bytes(buf)


def make_icon(out_path: str):
    im = Image.new("RGBA", (64, 64), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    d.rounded_rectangle([2, 2, 61, 61], radius=16, fill=(26, 152, 92, 255))
    # Checklist lines + checkmark
    d.line([(16, 23), (24, 31), (36, 17)], fill=(255, 255, 255, 255), width=5)
    d.rounded_rectangle([16, 40, 26, 50], radius=3, outline=(255, 255, 255, 255), width=3)
    d.line([(34, 45), (50, 45)], fill=(215, 248, 228, 255), width=4)
    d.line([(40, 27), (50, 27)], fill=(215, 248, 228, 255), width=4)
    os.makedirs(os.path.dirname(os.path.abspath(out_path)), exist_ok=True)
    im.save(out_path)
    print(f"Wrote 64x64 To-Do icon: {out_path}")


def main():
    ap = argparse.ArgumentParser(description="Fit3 To-Do List icon generator & Bluetooth uploader")
    ap.add_argument("--make-icon", metavar="PNG")
    ap.add_argument("--addr", default=os.environ.get("F3_ADDR", "AA:BB:CC:DD:EE:FF"))
    ap.add_argument("items", nargs="*", help="Up to 16 tasks to push to /user/todo.dat")
    args = ap.parse_args()

    if args.make_icon:
        make_icon(args.make_icon)

    if args.items:
        import f3_flash as F
        import f3_link as L

        blob = pack_todo(args.items)
        link = L.open_link(args.addr)
        try:
            F.write_file(link, blob, "/user/todo.dat", trace=print)
        finally:
            link.close()
        print(f"Sent {len(args.items)} tasks to /user/todo.dat!")


if __name__ == "__main__":
    main()
