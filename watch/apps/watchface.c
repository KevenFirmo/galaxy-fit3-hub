/* SPDX-License-Identifier: Apache-2.0 */
/* apps/watchface.c: Custom Watchface renderer for Samsung Galaxy Fit3 (SM-R390).
 *
 * Reads /user/wf/custom.f3w sent from the Fit3 Hub Android app:
 *  - Clock layout: 0=Stacked Big (HH / MM in 86px Samsung Roboto), 1=Horizontal (HH:MM), 2=Minimal
 *  - Background color (RGB565) + Accent color (RGB565)
 *  - Live ticking clock synced from phone timestamp + lv_tick_get()
 *  - Native-style complications: Date, Weather, Phone Battery, Custom Tag
 *  - Tap screen: toggle Keep-Screen-On (subtle dot indicator)
 */
#include "ui.h"
#ifndef F3X_BUILD
#include "icons.h"
#endif

#define lv_label_set_long_mode(o, m)  F(0x2c28eb48, void, (lv_obj_t *, u32))(o, m)
#define wm_set_screen_off_disabled(v) F(0x2c224d60, void, (u32))(v)
#define LV_LABEL_LONG_CLIP            4u
#define FT_TINY                       ROBOTO_MEDIUM(10)   /* 20 px */

#define WF_DIR      "/user/wf"
#define WF_PATH     "/user/wf/custom.f3w"
#define WF_MAGIC    0x31465746u                           /* "FWF1" */
#define WF_VER      1u

#define WF_FLAG_DATE    (1u << 0)
#define WF_FLAG_WEATHER (1u << 1)
#define WF_FLAG_BATT    (1u << 2)
#define WF_FLAG_TAG     (1u << 3)
#define WF_FLAG_SECONDS (1u << 4)

typedef struct {
    u32 magic;            /* 0:  "FWF1" */
    u16 version;          /* 4:  1 */
    u16 flags;            /* 6:  WF_FLAG_* */
    u32 seq;              /* 8:  config version counter */
    u8  layout;           /* 12: 0=stacked, 1=horizontal, 2=minimal */
    u8  hour;             /* 13: 0..23 at sync time */
    u8  minute;           /* 14: 0..59 at sync time */
    u8  second;           /* 15: 0..59 at sync time */
    u16 bg_color;         /* 16: RGB565 */
    u16 card_color;       /* 18: RGB565 */
    u16 accent_color;     /* 20: RGB565 */
    u16 text_color;       /* 22: RGB565 */
    char date_txt[20];    /* 24: e.g. "SEG, 07 DEZ" */
    char weather_txt[20]; /* 44: e.g. "24C Limpo" */
    char batt_txt[16];    /* 64: e.g. "Cel 85%" */
    char tag_txt[28];     /* 80: custom caption */
} WfFile;                 /* 108 bytes */

typedef struct {
    WfFile cfg;
    u32 sync_tick;
    u32 last_seq;
    u8  keep_on;
    u8  pad[3];

    lv_obj_t *bg;
    lv_obj_t *bar_top;
    lv_obj_t *l_date;
    lv_obj_t *l_hh;
    lv_obj_t *l_mm;
    lv_obj_t *l_sec;
    lv_obj_t *accent_line;

    lv_obj_t *c_weather;
    lv_obj_t *l_weather;
    lv_obj_t *c_batt;
    lv_obj_t *l_batt;
    lv_obj_t *l_tag;
    lv_obj_t *keep_dot;

    lv_timer_t *timer;

    char c_hh[12];
    char c_mm[12];
    char c_sec[12];
    char c_date[24];
    char c_wth[24];
    char c_bat[20];
    char c_tag[32];
} WfState;

static void wf_seed_default(WfState *s) {
    fill8(&s->cfg, 0, sizeof(WfFile));
    s->cfg.magic = WF_MAGIC;
    s->cfg.version = WF_VER;
    s->cfg.flags = WF_FLAG_DATE | WF_FLAG_WEATHER | WF_FLAG_BATT | WF_FLAG_TAG | WF_FLAG_SECONDS;
    s->cfg.layout = 0;
    s->cfg.hour = 12;
    s->cfg.minute = 0;
    s->cfg.second = 0;
    s->cfg.bg_color = C_BLACK;
    s->cfg.card_color = C_CARD;
    s->cfg.accent_color = C_BTN;
    s->cfg.text_color = C_WHITE;
    put(s->cfg.date_txt, "Fit3 Watchface");
    put(s->cfg.weather_txt, "24C");
    put(s->cfg.batt_txt, "BT Sync");
    put(s->cfg.tag_txt, "Fit3 Hub");
}

static void wf_apply_style(WfState *s) {
    const WfFile *c = &s->cfg;
    set_bg_color(s->bg, c->bg_color);
    set_bg_color(s->accent_line, c->accent_color);
    set_text_color(s->l_date, c->accent_color);
    set_text_color(s->l_hh, c->text_color);
    set_text_color(s->l_mm, c->layout == 0 ? c->accent_color : c->text_color);
    set_text_color(s->l_sec, C_MUTED);
    set_bg_color(s->c_weather, c->card_color);
    set_bg_color(s->c_batt, c->card_color);
    set_text_color(s->l_weather, c->text_color);
    set_text_color(s->l_batt, c->text_color);
    set_text_color(s->l_tag, C_MUTED);

    if (c->layout == 0) {
        /* Stacked Big: HH on top, MM below in 86px Samsung Roboto */
        lv_obj_set_pos(s->l_date, 0, 18);
        lv_obj_set_pos(s->l_hh, 0, 52);
        lv_obj_set_pos(s->l_mm, 0, 136);
        lv_obj_clear_flag(s->l_mm, FL_HIDDEN);
        lv_obj_set_pos(s->l_sec, 182, 194);
        lv_obj_set_pos(s->accent_line, 78, 232);
    } else if (c->layout == 1) {
        /* Horizontal HH:MM centered */
        lv_obj_set_pos(s->l_date, 0, 48);
        lv_obj_set_pos(s->l_hh, 0, 108);
        lv_obj_add_flag(s->l_mm, FL_HIDDEN);
        lv_obj_set_pos(s->l_sec, 0, 200);
        lv_obj_set_pos(s->accent_line, 78, 236);
    } else {
        /* Minimal centered */
        lv_obj_set_pos(s->l_date, 0, 74);
        lv_obj_set_pos(s->l_hh, 0, 120);
        lv_obj_add_flag(s->l_mm, FL_HIDDEN);
        lv_obj_add_flag(s->l_sec, FL_HIDDEN);
        lv_obj_set_pos(s->accent_line, 96, 224);
    }

    if (c->flags & WF_FLAG_DATE) lv_obj_clear_flag(s->l_date, FL_HIDDEN);
    else lv_obj_add_flag(s->l_date, FL_HIDDEN);

    if ((c->flags & WF_FLAG_SECONDS) && c->layout != 2) lv_obj_clear_flag(s->l_sec, FL_HIDDEN);
    else lv_obj_add_flag(s->l_sec, FL_HIDDEN);

    if (c->flags & WF_FLAG_WEATHER) lv_obj_clear_flag(s->c_weather, FL_HIDDEN);
    else lv_obj_add_flag(s->c_weather, FL_HIDDEN);

    if (c->flags & WF_FLAG_BATT) lv_obj_clear_flag(s->c_batt, FL_HIDDEN);
    else lv_obj_add_flag(s->c_batt, FL_HIDDEN);

    if (c->flags & WF_FLAG_TAG) lv_obj_clear_flag(s->l_tag, FL_HIDDEN);
    else lv_obj_add_flag(s->l_tag, FL_HIDDEN);

    set_txt(s->l_date, s->c_date, c->date_txt);
    set_txt(s->l_weather, s->c_wth, c->weather_txt);
    set_txt(s->l_batt, s->c_bat, c->batt_txt);
    set_txt(s->l_tag, s->c_tag, c->tag_txt);
}

static void wf_update_clock(WfState *s) {
    u32 elapsed_s = (lv_tick_get() - s->sync_tick) / 1000u;
    u32 total = (u32)s->cfg.hour * 3600u + (u32)s->cfg.minute * 60u + (u32)s->cfg.second + elapsed_s;
    u32 hh = (total / 3600u) % 24u;
    u32 mm = (total / 60u) % 60u;
    u32 ss = total % 60u;

    char b[16];
    if (s->cfg.layout == 0) {
        putn(b, hh, 2);
        set_txt(s->l_hh, s->c_hh, b);
        putn(b, mm, 2);
        set_txt(s->l_mm, s->c_mm, b);
    } else {
        char *p = putn(b, hh, 2);
        p = put(p, ":");
        putn(p, mm, 2);
        set_txt(s->l_hh, s->c_hh, b);
    }
    putn(b, ss, 2);
    set_txt(s->l_sec, s->c_sec, b);
}

static void wf_poll_file(WfState *s) {
    WfFile f;
    if (!blob_load(WF_PATH, &f, sizeof f)) return;
    if (f.magic != WF_MAGIC || f.version != WF_VER) return;
    if (f.seq == s->last_seq && s->last_seq != 0) return;
    f.date_txt[19] = 0; f.weather_txt[19] = 0; f.batt_txt[15] = 0; f.tag_txt[27] = 0;
    mcopy(&s->cfg, &f, sizeof f);
    s->last_seq = f.seq;
    s->sync_tick = lv_tick_get();
    wf_apply_style(s);
    wf_update_clock(s);
}

static void wf_click(lv_event_t *e) {
    WfState *s = (WfState *)lv_event_get_user_data(e);
    if (lv_event_get_code(e) != EV_CLICKED) return;
    s->keep_on ^= 1;
    wm_set_screen_off_disabled(s->keep_on);
    set_bg_color(s->keep_dot, s->keep_on ? C_SERVE : s->cfg.bg_color);
    motor_once(1, 1);
}

static void wf_tick(lv_timer_t *t) {
    WfState *s = (WfState *)timer_user_data(t);
    wf_poll_file(s);
    wf_update_clock(s);
}

static void *wf_create(lv_obj_t *root) {
    WfState *s = (WfState *)app_malloc(sizeof(WfState));
    if (!s) return 0;
    fill8(s, 0, sizeof(WfState));
    mkdir_p(WF_DIR);
    wf_seed_default(s);
    s->sync_tick = lv_tick_get();

    s->bg = mk_box(root, 0, 0, SCREEN_W, SCREEN_H, 0, C_BLACK);
    lv_obj_add_flag(s->bg, FL_CLICKABLE);
    lv_obj_add_event_cb(s->bg, wf_click, 0, s);

    s->keep_dot = mk_box(s->bg, 240, 10, 8, 8, 4, C_BLACK);
    s->l_date = mk_text(s->bg, 0, 18, SCREEN_W, FT_SMALL, C_BTN, ALIGN_CENTER, "");

    /* FT_HUGE accepts only digits and ":-/" (docs/details.md) */
    s->l_hh = mk_text(s->bg, 0, 52, SCREEN_W, FT_HUGE, C_WHITE, ALIGN_CENTER, "12");
    s->l_mm = mk_text(s->bg, 0, 136, SCREEN_W, FT_HUGE, C_BTN, ALIGN_CENTER, "00");
    s->l_sec = mk_text(s->bg, 182, 194, 60, FT_SMALL, C_MUTED, ALIGN_CENTER, "00");

    s->accent_line = mk_box(s->bg, 78, 232, 100, 4, 2, C_BTN);

    /* Complications row (252..330) */
    s->c_weather = mk_box(s->bg, 10, 254, 114, 68, 18, C_CARD);
    s->l_weather = mk_text(s->c_weather, 4, 22, 106, FT_TINY, C_WHITE, ALIGN_CENTER, "24C");
    lv_label_set_long_mode(s->l_weather, LV_LABEL_LONG_CLIP);

    s->c_batt = mk_box(s->bg, 132, 254, 114, 68, 18, C_CARD);
    s->l_batt = mk_text(s->c_batt, 4, 22, 106, FT_TINY, C_WHITE, ALIGN_CENTER, "Cel");
    lv_label_set_long_mode(s->l_batt, LV_LABEL_LONG_CLIP);

    s->l_tag = mk_text(s->bg, 8, 344, 240, FT_TINY, C_MUTED, ALIGN_CENTER, "");
    lv_label_set_long_mode(s->l_tag, LV_LABEL_LONG_CLIP);

    wf_apply_style(s);
    wf_poll_file(s);
    wf_update_clock(s);
    s->timer = lv_timer_create(wf_tick, 1000, s);
    return s;
}

static int wf_back(void *st) { (void)st; return 0; }

static void wf_destroy(void *st) {
    WfState *s = (WfState *)st;
    if (!s) return;
    if (s->timer) { lv_timer_del(s->timer); s->timer = 0; }
    if (s->keep_on) { wm_set_screen_off_disabled(0); s->keep_on = 0; }
    app_free(s);
}

#ifndef F3X_BUILD
#define ICON_WATCHFACE ICON_HUB
#endif
APP_EXPORT(watchface, "Watchface", &ICON_WATCHFACE, wf_create, wf_back, wf_destroy)
