/* SPDX-License-Identifier: Apache-2.0 */
/* apps/todo.c: Large, easy-to-read To-Do Checklist with Time Badges for Galaxy Fit3 (SM-R390).
 *
 * - Up to 16 tasks stored in /user/todo.dat (magic "TOD2", 584 bytes)
 * - Large 72px tall cards, 24px font + bright time badge (e.g. "08:00", "14:30")
 * - Tap any card to check/uncheck with haptic buzz (auto-saved 3s later & on exit)
 */
#include "ui.h"
#ifndef F3X_BUILD
#include "icons.h"
#endif

#define lv_label_set_long_mode(o, m)  F(0x2c28eb48, void, (lv_obj_t *, u32))(o, m)
#define LV_LABEL_LONG_DOT             2u
#define FT_TINY                       ROBOTO_MEDIUM(10)   /* 20 px */

#define TODO_PATH   "/user/todo.dat"
#define TODO_MAGIC  0x32444f54u                           /* "TOD2" */
#define TODO_MAX    16
#define TODO_LEN    28
#define TIME_LEN    8                                     /* e.g. "14:30\0" */

#define C_DONE_BG   0x1244
#define C_CHK_ON    0x2d68
#define C_CHK_OFF   0x4a49
#define C_TIME_BG   0x1a70                                /* sleek blue time pill */

typedef struct {
    u32 magic;
    u16 count;
    u16 done_mask;
    char times[TODO_MAX][TIME_LEN];                       /* 16 * 8  = 128 B */
    char items[TODO_MAX][TODO_LEN];                       /* 16 * 28 = 448 B -> total 584 B */
} TodoFile;

typedef struct {
    TodoFile data;
    u8 dirty, armed, pad[2];
    u32 dirty_t, armed_t;

    lv_obj_t *l_cnt;
    lv_obj_t *list;
    lv_obj_t *row[TODO_MAX];
    lv_obj_t *chk[TODO_MAX];
    lv_obj_t *chk_in[TODO_MAX];
    lv_obj_t *lab[TODO_MAX];
    lv_obj_t *tbox[TODO_MAX];

    lv_obj_t *b_reset, *l_reset;
    lv_obj_t *b_sync;
    lv_timer_t *timer;

    char c_cnt[16];
    char c_reset[16];
} TodoState;

static void todo_save(TodoState *s) {
    s->data.magic = TODO_MAGIC;
    blob_save(TODO_PATH, &s->data, sizeof(TodoFile));
}

static void todo_flush(TodoState *s) {
    if (s->dirty) { s->dirty = 0; todo_save(s); }
}

static void todo_seed_defaults(TodoState *s) {
    static const char *const defs[] = {
        "Beber agua",
        "Treino do dia",
        "Passar mercado",
        "Estudar 30 min",
        "Pagar contas"
    };
    static const char *const dtimes[] = {
        "08:00",
        "12:00",
        "17:30",
        "19:00",
        "20:00"
    };
    fill8(&s->data, 0, sizeof(TodoFile));
    s->data.magic = TODO_MAGIC;
    s->data.count = 5;
    for (int i = 0; i < 5; i++) {
        put(s->data.times[i], dtimes[i]);
        put(s->data.items[i], defs[i]);
    }
}

static void todo_load(TodoState *s) {
    TodoFile f;
    if (blob_load(TODO_PATH, &f, sizeof f) && f.magic == TODO_MAGIC && f.count >= 1 && f.count <= TODO_MAX) {
        mcopy(&s->data, &f, sizeof f);
    } else {
        todo_seed_defaults(s);
    }
}

static void todo_render(TodoState *s) {
    u32 done = 0;
    for (int i = 0; i < (int)s->data.count; i++) {
        int is_done = (s->data.done_mask & (1u << i)) != 0;
        if (is_done) done++;
        set_bg_color(s->row[i], is_done ? C_DONE_BG : C_CARD);
        set_bg_color(s->chk[i], is_done ? C_CHK_ON : C_CHK_OFF);
        set_bg_color(s->chk_in[i], is_done ? C_WHITE : C_CARD);
        set_text_color(s->lab[i], is_done ? C_MUTED : C_WHITE);
        if (s->tbox[i]) set_bg_color(s->tbox[i], is_done ? C_BTN_OFF : C_TIME_BG);
    }
    char b[16];
    char *p = putn(b, done, 1);
    p = put(p, "/");
    putn(p, s->data.count, 1);
    set_txt(s->l_cnt, s->c_cnt, b);
    set_text_color(s->l_cnt, done == s->data.count ? C_CHK_ON : C_MUTED);

    set_txt(s->l_reset, s->c_reset, s->armed ? "Sure?" : "Reset");
    set_bg_color(s->b_reset, s->armed ? C_WARN : C_BTN_OFF);
}

static void todo_click(lv_event_t *e);

static void todo_build_rows(TodoState *s) {
    lv_obj_clean(s->list);
    for (int i = 0; i < (int)s->data.count; i++) {
        i32 y = 4 + i * 78;
        lv_obj_t *r = mk_box(s->list, 2, y, 252, 72, 18, C_CARD);
        lv_obj_add_flag(r, FL_CLICKABLE);
        lv_obj_add_event_cb(r, todo_click, 0, s);

        lv_obj_t *ck = mk_box(r, 10, 21, 30, 30, 15, C_CHK_OFF);
        lv_obj_t *ci = mk_box(ck, 7, 7, 16, 16, 8, C_CARD);

        s->data.times[i][TIME_LEN - 1] = 0;
        s->data.items[i][TODO_LEN - 1] = 0;

        if (s->data.times[i][0]) {
            lv_obj_t *tb = mk_box(r, 48, 6, 74, 24, 10, C_TIME_BG);
            mk_text(tb, 0, 2, 74, FT_TINY, C_WHITE, ALIGN_CENTER, s->data.times[i]);
            s->tbox[i] = tb;
            lv_obj_t *lb = mk_text(r, 48, 34, 198, FT_SMALL, C_WHITE, ALIGN_LEFT, s->data.items[i]);
            lv_label_set_long_mode(lb, LV_LABEL_LONG_DOT);
            s->lab[i] = lb;
        } else {
            s->tbox[i] = 0;
            lv_obj_t *lb = mk_text(r, 48, 22, 198, FT_SMALL, C_WHITE, ALIGN_LEFT, s->data.items[i]);
            lv_label_set_long_mode(lb, LV_LABEL_LONG_DOT);
            s->lab[i] = lb;
        }

        s->row[i] = r;
        s->chk[i] = ck;
        s->chk_in[i] = ci;
    }
    lv_obj_scroll_to_y(s->list, 0, 0);
    todo_render(s);
}

static void todo_click(lv_event_t *e) {
    TodoState *s = (TodoState *)lv_event_get_user_data(e);
    lv_obj_t *t = lv_event_get_target(e);
    if (lv_event_get_code(e) != EV_CLICKED) return;

    if (t == s->b_reset) {
        if (s->armed) {
            s->armed = 0;
            s->data.done_mask = 0;
            s->dirty = 1;
            s->dirty_t = lv_tick_get();
            motor_once(4, 1);
        } else {
            s->armed = 1;
            s->armed_t = lv_tick_get();
            motor_once(1, 1);
        }
        todo_render(s);
        return;
    }

    if (t == s->b_sync) {
        s->dirty = 0;
        todo_load(s);
        todo_build_rows(s);
        motor_once(1, 1);
        return;
    }

    for (int i = 0; i < (int)s->data.count; i++) {
        if (t == s->row[i] || t == s->chk[i] || t == s->chk_in[i] || t == s->lab[i] || (s->tbox[i] && t == s->tbox[i])) {
            s->data.done_mask ^= (u16)(1u << i);
            s->dirty = 1;
            s->dirty_t = lv_tick_get();
            motor_once(1, 1);
            todo_render(s);
            return;
        }
    }
}

static void todo_tick(lv_timer_t *t) {
    TodoState *s = (TodoState *)timer_user_data(t);
    if (s->armed && lv_tick_get() - s->armed_t > 2500u) {
        s->armed = 0;
        todo_render(s);
    }
    if (s->dirty && lv_tick_get() - s->dirty_t > 3000u) {
        todo_flush(s);
    }
}

static void *todo_create(lv_obj_t *root) {
    TodoState *s = (TodoState *)app_malloc(sizeof(TodoState));
    if (!s) return 0;
    fill8(s, 0, sizeof(TodoState));

    todo_load(s);

    mk_text(root, 12, 8, 160, FT_BTN, C_WHITE, ALIGN_LEFT, "To-Do");
    s->l_cnt = mk_text(root, 176, 10, 68, FT_SMALL, C_MUTED, ALIGN_LEFT, "0/0");

    s->list = lv_obj_create(root);
    lv_obj_set_size(s->list, SCREEN_W, 304);
    lv_obj_set_pos(s->list, 0, 44);
    set_bg_opa(s->list, 0);
    set_border_width(s->list, 0);
    set_radius(s->list, 0);
    set_pad_all(s->list, 0);
    lv_obj_set_scrollbar_mode(s->list, 0);

    s->b_reset = mk_box(root, 6, 353, 118, 43, 18, C_BTN_OFF);
    lv_obj_add_flag(s->b_reset, FL_CLICKABLE);
    lv_obj_add_event_cb(s->b_reset, todo_click, 0, s);
    s->l_reset = mk_text(s->b_reset, 0, 11, 118, FT_TINY, C_WHITE, ALIGN_CENTER, "Reset");

    s->b_sync = mk_box(root, 132, 353, 118, 43, 18, C_BTN);
    lv_obj_add_flag(s->b_sync, FL_CLICKABLE);
    lv_obj_add_event_cb(s->b_sync, todo_click, 0, s);
    mk_text(s->b_sync, 0, 11, 118, FT_TINY, C_WHITE, ALIGN_CENTER, "Sync");

    todo_build_rows(s);
    s->timer = lv_timer_create(todo_tick, 500, s);
    return s;
}

static int todo_back(void *st) { (void)st; return 0; }

static void todo_destroy(void *st) {
    TodoState *s = (TodoState *)st;
    if (!s) return;
    if (s->timer) { lv_timer_del(s->timer); s->timer = 0; }
    todo_flush(s);
    app_free(s);
}

#ifndef F3X_BUILD
#define ICON_TODO ICON_HUB
#endif
APP_EXPORT(todo, "To-Do", &ICON_TODO, todo_create, todo_back, todo_destroy)
