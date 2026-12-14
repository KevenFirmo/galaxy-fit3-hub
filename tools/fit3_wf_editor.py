#!/usr/bin/env python3
"""fit3_wf_editor.py: Inspect and edit native Samsung Galaxy Fit3 watchfaces (LQ_WF styleN.bin).

Examples:
  # List all widgets, positions (x, y) and RGBA colors of a styleN.bin
  python tools/fit3_wf_editor.py inspect local/wf_dump/wf1_style0.bin

  # Move widget #2 to (x=40, y=80) and recolor text widget #7 to #2D82FF
  python tools/fit3_wf_editor.py edit local/wf_dump/wf1_style0.bin out_style0.bin --move 2:40,80 --color 7:2D82FF
"""
import argparse, struct, sys

WTYPE_NAMES = {1: "IMAGE", 3: "SELECT_PIC", 5: "TEXT", 13: "TEXT_GROUP"}
DTYPE_NAMES = {0: "static", 2: "hour_tens", 3: "hour_ones", 10: "min_tens", 11: "min_ones", 29: "steps", 37: "battery", 41: "hr"}

def parse_widgets(data: bytes):
    magic, n_widgets, desc_size, data_size, ver, data_off = struct.unpack_from("<6I", data, 0)
    if magic != 0x12345678:
        raise ValueError(f"Bad magic: {magic:#x}")
    widgets = []
    off = 24
    for _ in range(n_widgets):
        wtype, dtype, unk, rsize, wid = struct.unpack_from("<IIIHH", data, off)
        x, y = struct.unpack_from("<hh", data, off + 0x18)
        color = None
        if wtype == 5 and rsize >= 0x28:
            r, g, b, a = struct.unpack_from("<BBBB", data, off + 0x24)
            color = f"#{r:02X}{g:02X}{b:02X}"
        widgets.append({"off": off, "size": rsize, "id": wid, "wtype": wtype, "dtype": dtype, "x": x, "y": y, "color": color})
        off += rsize
    return widgets

def cmd_inspect(path: str):
    data = open(path, "rb").read()
    widgets = parse_widgets(data)
    print(f"{path}: {len(data)} bytes, {len(widgets)} widgets")
    for w in widgets:
        wt = WTYPE_NAMES.get(w["wtype"], str(w["wtype"]))
        dt = DTYPE_NAMES.get(w["dtype"], str(w["dtype"]))
        col = f" color={w['color']}" if w["color"] else ""
        print(f"  [{w['id']:2d}] {wt:10s} ({dt:9s}) pos=({w['x']:3d},{w['y']:3d}) size={w['size']:3d}{col}")

def cmd_edit(inp: str, outp: str, moves, colors):
    buf = bytearray(open(inp, "rb").read())
    widgets = {w["id"]: w for w in parse_widgets(bytes(buf))}
    for spec in moves or []:
        wid_s, xy_s = spec.split(":")
        x_s, y_s = xy_s.split(",")
        w = widgets[int(wid_s)]
        struct.pack_into("<hh", buf, w["off"] + 0x18, int(x_s), int(y_s))
        print(f"moved widget [{w['id']}] -> ({x_s}, {y_s})")
    for spec in colors or []:
        wid_s, hex_s = spec.split(":")
        hex_s = hex_s.lstrip("#")
        r, g, b = int(hex_s[0:2], 16), int(hex_s[2:4], 16), int(hex_s[4:6], 16)
        w = widgets[int(wid_s)]
        if w["wtype"] != 5:
            print(f"warning: widget [{w['id']}] is not TEXT (type {w['wtype']}), skipping color")
            continue
        struct.pack_into("<BBBB", buf, w["off"] + 0x24, r, g, b, 0xFF)
        print(f"recolored widget [{w['id']}] -> #{hex_s.upper()}")
    open(outp, "wb").write(buf)
    print(f"wrote {outp} ({len(buf)} bytes)")

def main():
    ap = argparse.ArgumentParser(description="Inspect and edit native Galaxy Fit3 styleN.bin watchfaces")
    sub = ap.add_subparsers(dest="cmd", required=True)
    p1 = sub.add_parser("inspect"); p1.add_argument("file")
    p2 = sub.add_parser("edit"); p2.add_argument("src"); p2.add_argument("dst")
    p2.add_argument("--move", action="append", help="wid:x,y (e.g. 2:40,80)")
    p2.add_argument("--color", action="append", help="wid:RRGGBB (e.g. 7:2D82FF)")
    a = ap.parse_args()
    if a.cmd == "inspect": cmd_inspect(a.file)
    else: cmd_edit(a.src, a.dst, a.move, a.color)

if __name__ == "__main__":
    main()
