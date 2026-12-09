/* SPDX-License-Identifier: Apache-2.0 */
/* apps/map.c: Flagship Icon-First Live Map for Samsung Galaxy Fit3 (SM-R390).
 *
 * Features:
 *  - Dynamic turn-proximity banner color: Blue (>300m) -> Green (80..300m) -> Amber (<=80m)
 *  - 3px proximity progress bar along the bottom of the top banner
 *  - Large 256x296 live map viewport (74% of screen) with 350ms fluid polling
 *  - Minimal icon-only bottom dock: [GPS dot + ETA/dist] [Screen-On sun] [Sync ring]
 *  - Automatic haptic pulse on new maneuver or close turn alert
 */
#include "ui.h"
#ifndef F3X_BUILD
#include "icons.h"
#endif

#define lv_obj_invalidate(o)          F(0x2c2782a8, void, (lv_obj_t *))(o)
#define lv_label_set_long_mode(o, m)  F(0x2c28eb48, void, (lv_obj_t *, u32))(o, m)
#define lv_timer_set_period(t, ms)    F(0x2c28a630, void, (lv_timer_t *, u32))(t, ms)
#define lv_mem_alloc(n)               F(0x2c28a658, void *, (u32))(n)
#define lv_mem_free(p)                F(0x2c28a668, void, (void *))(p)
#define wm_set_screen_off_disabled(v) F(0x2c224d60, void, (u32))(v)

#define LV_LABEL_LONG_CLIP            4u
#define LV_LABEL_LONG_DOT             2u
#define FT_TINY                       ROBOTO_MEDIUM(10)   /* 20 px */

#define MAP_DIR       "/user/map"
#define MAP_PATH      "/user/map/live.f3m"
#define F3M_MAGIC     0x314d3346u                         /* "F3M1" */
#define F3M_VER       1u
#define MAP_W         256u
#define MAP_H         296u
#define MAP_IMG_SIZE  (64u + (MAP_W * MAP_H) / 2u)        /* 37,952 bytes */
#define MAP_TXT_MAX   44

#define F3M_FLAG_NAV     (1u << 0)
#define F3M_FLAG_GPS     (1u << 1)
#define F3M_FLAG_BUZZ    (1u << 2)
#define F3M_FLAG_KEEP_ON (1u << 3)

/* Dynamic proximity banner colors (RGB565) */
#define C_NAV_BLUE    0x1272                              /* > 300 m */
#define C_NAV_GREEN   0x1326                              /* 81..300 m */
#define C_NAV_AMBER   0xb340                              /* <= 80 m (turn imminent!) */
#define C_PROG_BG     0x18e3
#define C_PROG_FILL   0x37e8                              /* bright cyan-green bar */
#define C_BADGE_BG    0x18e3
#define C_ON_GREEN    0x2529
#define C_GPS_OK      0x3666
#define C_GPS_WAIT    0xfbe0

typedef struct {
    u32 magic;            /* 0  */
    u16 version;          /* 4  */
    u16 flags;            /* 6  */
    u32 seq;              /* 8  */
    u32 crc;              /* 12 */
    u16 width;            /* 16: 256 */
    u16 height;           /* 18: 296 */
    u8  turn_code;        /* 20: 0..8 */
    u8  zoom;             /* 21 */
    u16 heading;          /* 22 */
    u16 speed_kmh;        /* 24 */
    u16 eta_min;          /* 26 */
    u32 dist_turn_m;      /* 28 */
    u32 dist_total_m;     /* 32 */
    char turn_text[44];   /* 36 */
    char info_text[48];   /* 80 */
} F3mHeader;

typedef struct {
    u8 *img_buf;
    u8  buf_from_lv;
    u8  dsc_idx;
    u8  has_frame;
    u8  keep_on;
    u8  manual_keep;
    u8  force_reload;
    u8  cur_turn;
    u8  eco_poll;
    u8  pad;
    Icon dsc[2];

    u32 last_seq;
    u32 last_buzz_seq;
    u32 last_rx_tick;

    /* Compact top navigation bar with proximity progress strip */
    lv_obj_t *banner;
    lv_obj_t *turn_box;
    lv_obj_t *turn_g[5];
    lv_obj_t *l_dist;
    lv_obj_t *l_street;
    lv_obj_t *prog_bg;
    lv_obj_t *prog_fill;

    /* Large map viewport */
    lv_obj_t *map_wrap;
    lv_obj_t *map_img;
    lv_obj_t *wait_card;

    /* Minimal floating icon dock */
    lv_obj_t *status_box;
    lv_obj_t *gps_dot;
    lv_obj_t *l_status;
    lv_obj_t *b_keep;
    lv_obj_t *keep_core;
    lv_obj_t *b_sync;

    lv_timer_t *timer;

    char c_dist[TXT_MAX];
    char c_street[MAP_TXT_MAX];
    char c_status[TXT_MAX];
} MapState;

static void set_txt_n(lv_obj_t *lab, char *cache, int maxn, const char *t) {
    int i = 0;
    while (i < maxn - 1 && t[i] && cache[i] == t[i]) i++;
    if (cache[i] == t[i] && (i == maxn - 1 || !t[i])) return;
    for (i = 0; i < maxn - 1 && t[i]; i++) cache[i] = t[i];
    cache[i] = 0;
    lv_label_set_text(lab, cache);
}

static char *fmt_dist_short(char *b, u32 meters) {
    if (meters < 1000u) {
        b = putn(b, meters, 1);
        return put(b, "m");
    }
    u32 km = meters / 1000u;
    u32 tenths = (meters % 1000u) / 100u;
    b = putn(b, km, 1);
    if (km < 100u) {
        b = put(b, ".");
        b = putn(b, tenths, 1);
    }
    return put(b, "k");
}

static void set_part(lv_obj_t *o, i32 x, i32 y, i32 w, i32 h, i32 rad, u16 col) {
    lv_obj_clear_flag(o, FL_HIDDEN);
    lv_obj_set_pos(o, x, y);
    lv_obj_set_size(o, w, h);
    set_radius(o, rad);
    set_bg_color(o, col);
}

/* Crisp geometric turn icon inside 46x46 turn_box */
static void draw_turn_icon(MapState *s, u8 code) {
    if (code == s->cur_turn) return;
    s->cur_turn = code;
    for (int i = 0; i < 5; i++) lv_obj_add_flag(s->turn_g[i], FL_HIDDEN);

    switch (code) {
        case 2: /* Left turn */
            set_part(s->turn_g[0], 25, 17, 6, 20, 3, C_WHITE);
            set_part(s->turn_g[1], 13, 17, 18, 6, 3, C_WHITE);
            set_part(s->turn_g[2], 9, 13, 7, 14, 3, C_WHITE);
            set_part(s->turn_g[3], 6, 17, 6, 6, 3, C_WHITE);
            break;
        case 3: /* Right turn */
            set_part(s->turn_g[0], 15, 17, 6, 20, 3, C_WHITE);
            set_part(s->turn_g[1], 15, 17, 18, 6, 3, C_WHITE);
            set_part(s->turn_g[2], 30, 13, 7, 14, 3, C_WHITE);
            set_part(s->turn_g[3], 34, 17, 6, 6, 3, C_WHITE);
            break;
        case 4: /* Slight left */
            set_part(s->turn_g[0], 24, 22, 6, 15, 3, C_WHITE);
            set_part(s->turn_g[1], 18, 16, 10, 8, 3, C_WHITE);
            set_part(s->turn_g[2], 12, 10, 10, 10, 4, C_WHITE);
            break;
        case 5: /* Slight right */
            set_part(s->turn_g[0], 16, 22, 6, 15, 3, C_WHITE);
            set_part(s->turn_g[1], 18, 16, 10, 8, 3, C_WHITE);
            set_part(s->turn_g[2], 24, 10, 10, 10, 4, C_WHITE);
            break;
        case 6: /* U-turn */
            set_part(s->turn_g[0], 27, 13, 6, 24, 3, C_WHITE);
            set_part(s->turn_g[1], 13, 11, 20, 6, 3, C_WHITE);
            set_part(s->turn_g[2], 13, 13, 6, 14, 3, C_WHITE);
            set_part(s->turn_g[3], 9, 23, 14, 7, 3, C_WHITE);
            break;
        case 7: /* Destination pin */
            set_part(s->turn_g[0], 13, 7, 20, 20, 10, C_WARN);
            set_part(s->turn_g[1], 19, 13, 8, 8, 4, C_WHITE);
            set_part(s->turn_g[2], 20, 25, 6, 12, 3, C_WARN);
            break;
        case 8: /* Roundabout */
            set_part(s->turn_g[0], 11, 12, 24, 24, 12, C_WHITE);
            set_part(s->turn_g[1], 17, 18, 12, 12, 6, C_NAV_BLUE);
            set_part(s->turn_g[2], 20, 4, 6, 10, 3, C_WHITE);
            break;
        case 1: /* Straight */
            set_part(s->turn_g[0], 20, 14, 6, 23, 3, C_WHITE);
            set_part(s->turn_g[1], 14, 12, 18, 6, 3, C_WHITE);
            set_part(s->turn_g[2], 18, 7, 10, 6, 3, C_WHITE);
            break;
        default: /* Live GPS dot */
            set_part(s->turn_g[0], 13, 13, 20, 20, 10, C_GPS_OK);
            set_part(s->turn_g[1], 19, 19, 8, 8, 4, C_WHITE);
            break;
    }
}

static int read_exact(i32 fd, void *buf, u32 len) {
    u32 got = 0;
    while (got < len) {
        u32 chunk = len - got;
        if (chunk > 4096u) chunk = 4096u;
        i32 r = f_read(fd, (u8 *)buf + got, chunk);
        if (r <= 0) return 0;
        got += (u32)r;
    }
    return 1;
}

static void apply_frame(MapState *s, const F3mHeader *h) {
    char b[MAP_TXT_MAX];
    int nav = (h->flags & F3M_FLAG_NAV) != 0;
    int gps = (h->flags & F3M_FLAG_GPS) != 0;

    s->dsc_idx ^= 1;
    Icon *ic = &s->dsc[s->dsc_idx];
    ic->hdr = ICON_HDR_I4(MAP_W, MAP_H);
    ic->data_size = MAP_IMG_SIZE;
    ic->data = s->img_buf;
    ic->pad = 0;
    lv_img_set_src(s->map_img, ic);
    lv_obj_invalidate(s->map_img);

    if (!s->has_frame) {
        s->has_frame = 1;
        lv_obj_add_flag(s->wait_card, FL_HIDDEN);
        lv_obj_clear_flag(s->map_img, FL_HIDDEN);
    }

    /* Dynamic proximity banner color & 3px progress bar */
    if (nav) {
        u16 bg = h->dist_turn_m <= 80u ? C_NAV_AMBER : (h->dist_turn_m <= 300u ? C_NAV_GREEN : C_NAV_BLUE);
        set_bg_color(s->banner, bg);
        set_bg_color(s->turn_box, C_BADGE_BG);
        draw_turn_icon(s, h->turn_code);

        /* Progress bar fills from 0..246px as distance shrinks from 500m -> 0m */
        u32 d = h->dist_turn_m > 500u ? 500u : h->dist_turn_m;
        i32 w = (i32)(((500u - d) * 246u) / 500u);
        if (w < 8) w = 8;
        lv_obj_clear_flag(s->prog_bg, FL_HIDDEN);
        lv_obj_set_width(s->prog_fill, w);
        set_bg_color(s->prog_fill, h->dist_turn_m <= 80u ? C_SERVE : C_PROG_FILL);

        fmt_dist_short(b, h->dist_turn_m);
        set_txt_n(s->l_dist, s->c_dist, TXT_MAX, b);
    } else {
        set_bg_color(s->banner, C_CARD);
        set_bg_color(s->turn_box, C_BADGE_BG);
        draw_turn_icon(s, 0);
        lv_obj_add_flag(s->prog_bg, FL_HIDDEN);

        char *p = putn(b, h->speed_kmh, 1);
        put(p, " km/h");
        set_txt_n(s->l_dist, s->c_dist, TXT_MAX, b);
    }

    if (h->turn_text[0]) {
        int i = 0;
        for (; i < 43 && h->turn_text[i]; i++) b[i] = h->turn_text[i];
        b[i] = 0;
        set_txt_n(s->l_street, s->c_street, MAP_TXT_MAX, b);
    } else {
        set_txt_n(s->l_street, s->c_street, MAP_TXT_MAX, gps ? "GPS" : "--");
    }

    set_bg_color(s->gps_dot, gps ? C_GPS_OK : C_GPS_WAIT);
    if (nav && (h->eta_min || h->dist_total_m)) {
        char *p = b;
        if (h->eta_min >= 60u) {
            p = putn(p, h->eta_min / 60u, 1);
            p = put(p, "h");
            p = putn(p, h->eta_min % 60u, 2);
        } else {
            p = putn(p, h->eta_min, 1);
            p = put(p, "m");
        }
        p = put(p, " ");
        fmt_dist_short(p, h->dist_total_m);
        set_txt_n(s->l_status, s->c_status, TXT_MAX, b);
    } else if (nav) {
        set_txt_n(s->l_status, s->c_status, TXT_MAX, "Em rota");
    } else {
        set_txt_n(s->l_status, s->c_status, TXT_MAX, gps ? "GPS OK" : "Sem GPS");
    }

    if ((h->flags & F3M_FLAG_BUZZ) && h->seq != s->last_buzz_seq) {
        s->last_buzz_seq = h->seq;
        motor_once(h->dist_turn_m <= 80u ? 4 : 1, 1);
    }

    /* Auto Keep-Screen-On controlled by phone during active navigation (unless manually locked) */
    if (!s->manual_keep) {
        u8 want = (h->flags & F3M_FLAG_KEEP_ON) ? 1 : 0;
        if (want != s->keep_on) {
            s->keep_on = want;
            wm_set_screen_off_disabled(s->keep_on);
        }
    }
}

static void poll_map_file(MapState *s) {
    F3mHeader h;
    i32 fd = f_open(MAP_PATH, "r");
    if (fd < 0) return;

    if (!read_exact(fd, &h, sizeof h)) { f_close(fd); return; }
    if (h.magic != F3M_MAGIC || h.version != F3M_VER || h.width != MAP_W || h.height != MAP_H) {
        f_close(fd);
        return;
    }
    if (s->has_frame && h.seq == s->last_seq && !s->force_reload) {
        f_close(fd);
        return;
    }
    if (!read_exact(fd, s->img_buf, MAP_IMG_SIZE)) { f_close(fd); return; }
    f_close(fd);

    if (crc32_update(0, s->img_buf, MAP_IMG_SIZE) != h.crc) return;

    s->force_reload = 0;
    s->last_seq = h.seq;
    s->last_rx_tick = lv_tick_get();
    if (s->eco_poll && s->timer) {
        s->eco_poll = 0;
        lv_timer_set_period(s->timer, 150);
    }
    apply_frame(s, &h);
}

static void update_controls(MapState *s) {
    set_bg_color(s->b_keep, s->keep_on ? C_ON_GREEN : C_BTN_OFF);
    set_bg_color(s->keep_core, s->keep_on ? C_SERVE : C_MUTED);
}

static void map_click(lv_event_t *e) {
    MapState *s = (MapState *)lv_event_get_user_data(e);
    lv_obj_t *t = lv_event_get_target(e);
    if (lv_event_get_code(e) != EV_CLICKED) return;

    if (t == s->b_keep) {
        s->manual_keep = 1;
        s->keep_on ^= 1;
        wm_set_screen_off_disabled(s->keep_on);
        motor_once(1, 1);
        update_controls(s);
    } else if (t == s->b_sync || t == s->status_box) {
        s->force_reload = 1;
        motor_once(1, 1);
        poll_map_file(s);
        update_controls(s);
    }
}

static void map_tick(lv_timer_t *t) {
    MapState *s = (MapState *)timer_user_data(t);
    poll_map_file(s);
    update_controls(s);
    /* Battery saver on watch: slow down polling to 2000ms after 10s without new frames */
    if (!s->eco_poll && (lv_tick_get() - s->last_rx_tick) > 10000u) {
        s->eco_poll = 1;
        lv_timer_set_period(t, 2000);
    }
}

static void *map_create(lv_obj_t *root) {
    MapState *s = (MapState *)app_malloc(sizeof(MapState));
    if (!s) return 0;
    fill8(s, 0, sizeof(MapState));

    s->img_buf = (u8 *)app_malloc(MAP_IMG_SIZE);
    if (!s->img_buf) {
        s->img_buf = (u8 *)lv_mem_alloc(MAP_IMG_SIZE);
        s->buf_from_lv = 1;
    }
    if (!s->img_buf) { app_free(s); return 0; }
    fill8(s->img_buf, 0, MAP_IMG_SIZE);

    mkdir_p(MAP_DIR);
    s->cur_turn = 0xff;

    /* 1. Compact Top Bar with Dynamic Color & Progress Strip (y 0..58) */
    s->banner = mk_box(root, 1, 1, 254, 57, 16, C_CARD);
    s->turn_box = mk_box(s->banner, 4, 4, 46, 46, 12, C_BADGE_BG);
    for (int i = 0; i < 5; i++) {
        s->turn_g[i] = mk_box(s->turn_box, 0, 0, 4, 4, 2, C_WHITE);
        lv_obj_add_flag(s->turn_g[i], FL_HIDDEN);
    }
    draw_turn_icon(s, 0);

    s->l_dist = mk_text(s->banner, 56, 2, 192, FT_BTN, C_WHITE, ALIGN_LEFT, "--");
    lv_label_set_long_mode(s->l_dist, LV_LABEL_LONG_CLIP);

    s->l_street = mk_text(s->banner, 56, 30, 192, FT_TINY, C_MUTED, ALIGN_LEFT, "BT");
    lv_label_set_long_mode(s->l_street, LV_LABEL_LONG_DOT);

    s->prog_bg = mk_box(s->banner, 4, 52, 246, 3, 2, C_PROG_BG);
    s->prog_fill = mk_box(s->prog_bg, 0, 0, 12, 3, 2, C_PROG_FILL);
    lv_obj_add_flag(s->prog_bg, FL_HIDDEN);

    /* 2. Large Map Viewport (y 59..355, 256 x 296) */
    s->map_wrap = mk_box(root, 0, 59, MAP_W, MAP_H, 0, C_BLACK);
    s->map_img = lv_img_create(s->map_wrap);
    lv_obj_set_pos(s->map_img, 0, 0);
    lv_obj_add_flag(s->map_img, FL_HIDDEN);

    s->wait_card = mk_box(s->map_wrap, 68, 92, 120, 112, 24, C_CARD);
    mk_box(s->wait_card, 40, 18, 40, 40, 20, C_BTN);
    mk_box(s->wait_card, 52, 30, 16, 16, 8, C_WHITE);
    mk_text(s->wait_card, 0, 72, 120, FT_TINY, C_MUTED, ALIGN_CENTER, "BT...");

    /* 3. Minimal Floating Icon Dock (y 358..400) */
    s->status_box = mk_box(root, 4, 359, 134, 39, 20, C_CARD);
    lv_obj_add_flag(s->status_box, FL_CLICKABLE);
    lv_obj_add_event_cb(s->status_box, map_click, 0, s);
    s->gps_dot = mk_box(s->status_box, 12, 14, 11, 11, 6, C_GPS_WAIT);
    s->l_status = mk_text(s->status_box, 28, 9, 100, FT_TINY, C_WHITE, ALIGN_LEFT, "--");
    lv_label_set_long_mode(s->l_status, LV_LABEL_LONG_CLIP);

    /* Circular Screen-On Sun Button */
    s->b_keep = mk_box(root, 146, 359, 48, 39, 20, C_BTN_OFF);
    lv_obj_add_flag(s->b_keep, FL_CLICKABLE);
    lv_obj_add_event_cb(s->b_keep, map_click, 0, s);
    lv_obj_t *kr = mk_box(s->b_keep, 14, 9, 20, 20, 10, C_WHITE);
    s->keep_core = mk_box(kr, 4, 4, 12, 12, 6, C_MUTED);

    /* Circular Sync Button */
    s->b_sync = mk_box(root, 202, 359, 48, 39, 20, C_BTN);
    lv_obj_add_flag(s->b_sync, FL_CLICKABLE);
    lv_obj_add_event_cb(s->b_sync, map_click, 0, s);
    lv_obj_t *sr = mk_box(s->b_sync, 14, 9, 20, 20, 10, C_WHITE);
    mk_box(sr, 4, 4, 12, 12, 6, C_BTN);
    mk_box(s->b_sync, 29, 8, 7, 7, 4, C_WHITE);

    s->last_rx_tick = lv_tick_get();
    poll_map_file(s);
    update_controls(s);
    s->timer = lv_timer_create(map_tick, 150, s);
    return s;
}

static int map_back(void *st) { (void)st; return 0; }

static void map_destroy(void *st) {
    MapState *s = (MapState *)st;
    if (!s) return;
    if (s->timer) { lv_timer_del(s->timer); s->timer = 0; }
    if (s->keep_on) { wm_set_screen_off_disabled(0); s->keep_on = 0; }
    if (s->img_buf) {
        if (s->buf_from_lv) lv_mem_free(s->img_buf);
        else app_free(s->img_buf);
        s->img_buf = 0;
    }
    app_free(s);
}

#ifndef F3X_BUILD
#define ICON_MAP ICON_HUB
#endif
APP_EXPORT(map, "Live Map", &ICON_MAP, map_create, map_back, map_destroy)
