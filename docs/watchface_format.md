# Samsung Galaxy Fit3 (SM-R390) — Native Watchface Format (`LQ_WF`)

Reverse-engineered from firmware **R390XXU0AZA3** and live files pulled read-only from `/user/wf/` and `/nand/system/wf/wf1/`.

---

## 1. Directory Layout on the Watch

- **Stock watchfaces:** `/nand/system/wf/wf1` .. `wf6`, `/nand/system/wf/album`, `/nand/system/wf/gif`
- **User-installed watchfaces:** `/user/wf/<folder>/` (also visible as `/nand/user/wf/<folder>/`)
- **Native selector index:** `/user/wf/wf_manager.cfg` (1,232 bytes = 32-byte header + 10 × 120-byte slots)

Each watchface directory contains:
1. `setting.bin` — 256-byte metadata header (`LQ_WF`)
2. `preview.bin` — 178 × 280 RGB565 style thumbnails shown in the watch's native watchface selector
3. `style0.bin`, `style1.bin`, ... — layout descriptor + embedded graphics for each selectable style
4. `aod.bin` — Always-On Display layout (same binary format as `styleN.bin`)
5. *(Optional)* `font_<n>.bin` / `album_bg2.bin` — custom fonts or photo background

---

## 2. `/user/wf/wf_manager.cfg` (1,232 bytes)

### Header (32 bytes, `0x00..0x1F`)
| Offset | Type | Meaning |
|---|---|---|
| `0x00` | `u32` | Number of active watchfaces in the selector (e.g. `7`) |
| `0x04` | `u32` | Currently active watchface `id` |
| `0x08` | `u32` | Previous watchface `id` |
| `0x0C` | `u8[3]` | Flags (`01 01 01`) |
| `0x0F` | `char[17]` | Firmware/manager version string (`"10400"`) |

### Slot Entry (120 bytes / `0x78` each, up to 10 slots starting at `0x20`)
| Offset | Type | Meaning |
|---|---|---|
| `+0x00` | `u32` | Watchface numeric `id` (e.g. `22` for `wf1`, `79` for `wf2`, `108` for `wf4`, `254` for `album`) |
| `+0x04` | `char[17]` | `unique_id` ASCII string (e.g. `"10004"`) |
| `+0x15` | `char[64]` | Directory path (e.g. `"/nand/system/wf/wf1"` or `"/nand/user/wf/custom1"`) |
| `+0x58` | `u8` | Number of styles (`style0.bin` .. `style{N-1}.bin`) |
| `+0x59` | `u8` | Currently selected style index (`0..N-1`) |

---

## 3. `setting.bin` (256 bytes)

| Offset | Type | Meaning |
|---|---|---|
| `0x00` | `char[12]` | Magic `"LQ_WF\0..."` (Longcheer WatchFace) |
| `0x0C` | `u32` | Endian marker `0x12345678` |
| `0x10` | `char[32]` | Watchface ID string (e.g. `"00022"`) |
| `0x30` | `u32` | `unique_id` (e.g. `10004` = `0x2714`) |
| `0x34` | `u16` | Number of styles (`3` for `wf1`, `6` for `wf2`) |
| `0x36` | `u16` | `0xFFFF` |
| `0x39` | `char[64]` | Main name (`"SM-R390_00022_256x402"`) |
| `0x79` | `char[64]` | Display/secondary name (`"SM-R390_00022_256x402"`) |

---

## 4. `styleN.bin` & `aod.bin` Format

### File Header (24 bytes, `0x00..0x17`)
| Offset | Type | Meaning |
|---|---|---|
| `0x00` | `u32` | Magic `0x12345678` |
| `0x04` | `u32` | `num_widgets` (e.g. `11`) |
| `0x08` | `u32` | `desc_size` (total byte length of all widget descriptors) |
| `0x0C` | `u32` | `data_size` (byte length of embedded image data section) |
| `0x10` | `u32` | Version/flags (`0x00000200`) |
| `0x14` | `u32` | `data_offset` (`24 + desc_size`) |

### Widget Descriptor Record (variable length, starting at `0x18`)
| Offset | Type | Meaning |
|---|---|---|
| `+0x00` | `u32` | `widget_type`: `1` = Static Image, `3` = Select Pic (digits/icons), `5` = Dynamic Text, `13` = Text Group (date/multi-field) |
| `+0x04` | `u32` | `data_type`: `0` = static, `2` = hour tens, `3` = hour ones, `10` = min tens, `11` = min ones, `29` = steps/metric, `37` = battery icon (11 frames), `41` = HR/metric |
| `+0x08` | `u32` | Reserved (`0`) |
| `+0x0C` | `u16` | `record_size` (bytes to next widget descriptor) |
| `+0x0E` | `u16` | `widget_id` (`0..num_widgets-1`) |
| `+0x18` | `i16, i16` | `(x, y)` position on the `256 × 402` screen |
| `+0x1C..` | varies | Type-specific payload: image offset (`type 1`), count + `u32 offsets[]` into `data_offset` (`type 3`), `w, h` + `RGBA` color (`type 5`, e.g. `35 b8 71 ff` = `#35B871`) + font/alignment flags |

### Embedded Image Block (in `data_offset` and `preview.bin`)
| Offset | Type | Meaning |
|---|---|---|
| `+0x00` | `u16` | `width` (e.g. `178` for `preview.bin`, `114` for clock digit) |
| `+0x02` | `u16` | `height` (e.g. `280` for `preview.bin`, `136` for clock digit) |
| `+0x04` | `u32` | Pixel format: `0x82` = RGB565 (2 BPP, opaque), `0x80` = RGB565 + Alpha8 (3 BPP) |
| `+0x08` | `u32` | `payload_size` (`width * height * bpp + 4`) |
| `+0x0C` | `u32` | Reserved (`0`) |
| `+0x10` | `u8[]` | Raw pixel data |
