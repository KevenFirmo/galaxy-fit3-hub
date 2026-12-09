/* SPDX-License-Identifier: Apache-2.0 */
/* kbd.c: Reply keyboard for Galaxy Fit3 with 4 switchable modes:
 *   0 = Q2  (Split QWERTY: 5 big 48x50 keys per row, swipe left/right or tap button to switch halves, live PT-BR autocomplete)
 *   1 = QWE (Full QWERTY: Tap + Swipe/Glide typing with PT-BR dictionary /user/pt_dict.bin)
 *   2 = T9  (3x4 multi-tap)
 *   3 = DES (Handwriting / drawing letters on screen)
 * Freestanding C: no libc, no libgcc, no static mutable data. */
#ifndef KB_ID
#define KB_ID 0x9c
#endif
#define KB_MAGIC 0x3159424bu
#define KB_MAX 100
#define KB_KEYS 44
#define KB_SAVE "/user/kbd.sav"
#define KB_DICT "/user/pt_dict.bin"
#define KB_DICT_MAGIC 0x31445450u                                /* "PTD1" */
#define KB_DICT_MAX 24576u

#define EV_PRESSING 2
#define EV_PRESS_LOST 3
#define EV_RELEASED 8
#define lv_indev_get_point(i, p) F(0x2c279310, void, (lv_indev_t *, i32 *))(i, p)
#define lv_timer_set_period(t, ms) F(0x2c28a630, void, (lv_timer_t *, u32))(t, ms)

#define notice_screen()     (*(lv_obj_t **)0x201160a0)
#define reply_count()       (*(u32 *)0x2011609c)
#define phone_linked()      F(0x2c0e6ef4, u32, (void))()
#define fetch_notice(buf, a, b, flag) F(0x2c0ed1f8, void, (void *, u32, u32, u32, void *))(buf, 1, a, b, flag)
#define send_reply(seq, text, n)  F(0x2c112f58, u32, (u32, const char *, u32))(seq, text, n)
#define stock_reply_page()  F(0x2c1d0b94, void, (void))()
#define stock_reply_main(a, b, c) F(0x2c1d09d0, void, (u32, u32, u32))(a, b, c)

#ifdef KB_FONT_HEADER
#include KB_FONT_HEADER
#define KB_FONT (&FONT_KB)
#else
#define KB_FONT FT_SMALL
#endif

#include "kblang.h"
#include "hw_tpl.h"
#define SYS_LANG (*(volatile u8 *)0x200fafe0)

static int kb_clen(const char *s) { u8 c = (u8)s[0]; return c < 0x80 ? 1 : (c >> 5) == 6 ? 2 : (c >> 4) == 14 ? 3 : 4; }
static void kb_upper(const KbLang *L, const char *s, char *out) {
    int n = kb_clen(s); for (int i = 0; i < n; i++) out[i] = s[i];
    out[n] = 0;
    if (n == 1) {
        if (s[0] == 'i' && L->turkish) put(out, "İ");
        else if (s[0] >= 'a' && s[0] <= 'z') out[0] = (char)(s[0] - 32);
    } else if (n == 2) for (int i = 0; i < KB_NPAIRS; i++) if (s[0] == KB_PAIRS[i].lo[0] && s[1] == KB_PAIRS[i].lo[1]) { put(out, KB_PAIRS[i].up); break; }
}
static void kb_cap(const KbLang *L, const char *s, char *out, int up) { if (up) kb_upper(L, s, out); else { int n = kb_clen(s); for (int i = 0; i < n; i++) out[i] = s[i]; out[n] = 0; } }
static const char *kb_take(const char *s, int maxn, char *out) {
    int i = 0; for (int n = 0; *s && n < maxn; n++) { int c = kb_clen(s); for (int j = 0; j < c; j++) out[i++] = *s++; }
    out[i] = 0; return s;
}
static int kb_count(const char *s) { int n = 0; while (*s) { s += kb_clen(s); n++; } return n; }
static i32 kb_abs(i32 v) { return v < 0 ? -v : v; }

/* Map a UTF-8 letter (including Portuguese accents) to lowercase ASCII a-z, or 0 */
static char kb_to_ascii_lo(const char *s, int *adv) {
    u8 c = (u8)s[0];
    if (c < 0x80) {
        *adv = 1;
        if (c >= 'A' && c <= 'Z') return (char)(c + 32);
        if (c >= 'a' && c <= 'z') return (char)c;
        return 0;
    }
    int n = kb_clen(s); *adv = n;
    if (n == 2 && c == 0xc3) {
        u8 b = (u8)s[1];
        if ((b >= 0x80 && b <= 0x85) || (b >= 0xa0 && b <= 0xa5)) return 'a';
        if (b == 0x87 || b == 0xa7) return 'c';
        if ((b >= 0x88 && b <= 0x8b) || (b >= 0xa8 && b <= 0xab)) return 'e';
        if ((b >= 0x8c && b <= 0x8f) || (b >= 0xac && b <= 0xaf)) return 'i';
        if ((b >= 0x92 && b <= 0x96) || (b >= 0xb2 && b <= 0xb6)) return 'o';
        if ((b >= 0x99 && b <= 0x9c) || (b >= 0xb9 && b <= 0xbc)) return 'u';
    }
    return 0;
}

enum { K_CHAR, K_SHIFT, K_SYM, K_EXTRA, K_ABC, K_DEL, K_SPACE, K_GROUP, K_HALF };
typedef struct {
    lv_obj_t *o, *lab;
    i32 x, y, w, h;
    u16 bg;
    u8 code, side;                                               /* side: 0=left/fixed, 1=right half in Q2 */
    char s[24];
} Key;

#define HW_MAX_PTS 64
#define HW_DOTS 32
#define SW_MAX_SEQ 32

typedef struct {
    lv_obj_t *scr, *field, *view, *txt, *pad, *b_mode, *l_mode, *b_lang, *l_lang, *b_send, *l_cnt, *over;
    lv_obj_t *b_sug[3], *l_sug[3];
    lv_obj_t *q2_clip, *q2_strip, *l_half;
    lv_obj_t *draw_box, *draw_hint, *dots[HW_DOTS];
    lv_timer_t *timer;
    u8 *dict_buf;
    u32 dict_size;
    u32 seq, tap_t, over_t, anim_t0;
    i32 strip_x, anim_from, anim_to;
    u8 anim_active, dragging_q2;
    i32 tap_key;
    u8 tap_i;
    u8 mode;                                                     /* 0=Q2(Split), 1=QWE+Swipe, 2=T9, 3=DES(Draw) */
    u8 half;                                                     /* 0=Left(Q-T), 1=Right(Y-P) for Q2 mode */
    u8 layer, shift, len, leaving, ok, pending, tap_up, lang, lang_set;
    u8 sug_mode, last_word_len;                                  /* sug_mode: 0=quick, 1=swipe, 2=hw, 3=autocomplete */
    char sug[3][28];

    /* Active touch tracking for Q2/QWE & DES */
    u8 touching, n_dots;
    i32 start_x, start_y, last_x, last_y, touch_dist;
    i32 hi_key, start_key;
    u8 sw_n;
    char sw_seq[SW_MAX_SEQ];
    i32 hw_n;
    i32 hw_x[HW_MAX_PTS], hw_y[HW_MAX_PTS];

    Key key[KB_KEYS];
    int nkeys;
    char buf[KB_MAX + 4], disp[KB_MAX + 8], t_cnt[TXT_MAX];
} Kb;

static const char *const ROW_SYM[3] = { "1234567890", "@#$%&-+()/", ".,*\"':;!?" };
static const char *const Q2_L[3] = { "qwert", "asdfg", "zxcv" };
static const char *const Q2_R[3] = { "yuiop", "hjkl\xc3\xa7", "bnm,." };
static const char *const Q2_SL[3] = { "12345", "@#$%&", ".,?!'" };
static const char *const Q2_SR[3] = { "67890", "-+()/", "\":;=_" };
#define KB_PUNCT1 ".,?!'-:;"
#define KB_PUNCT2 "()/+=_"
#define KB_PAD_Y 156

/* QWERTY key centers (0..255, 0..160) for a..z, used by Swipe scoring */
static const u8 QW_X[26] = {
     28, 140,  90,  78,  65, 103, 128, 153, 190, 178, 203, 228, 190,
    165, 215, 240,  15,  90,  53, 115, 165, 115,  40,  65, 140,  40
};
static const u8 QW_Y[26] = {
     81, 137, 137,  81,  25,  81,  81,  81,  25,  81,  81,  81, 137,
    137,  25,  25,  25,  25,  81,  25,  25, 137,  25, 137,  25, 137
};

static const char *const FALLBACK_WORDS[] = {
    "sim", "nao", "ola", "oi", "tudo", "bem", "bom", "boa", "dia", "tarde", "noite",
    "voce", "estou", "indo", "agora", "ja", "aqui", "chegando", "saindo", "espera",
    "obrigado", "valeu", "beleza", "tranquilo", "desculpa", "casa", "trabalho",
    "depois", "hoje", "amanha", "onde", "quando", "porque", "tambem", "muito",
    "pouco", "calma", "logo", "tchau", "beijo", "abraco", 0
};

static int kb_system_lang(void) {
    for (int i = 0; i < KB_NLANGS; i++) for (const u8 *p = KB_LANGS[i].ids; *p != 0xff; p++) if (*p == SYS_LANG) return i;
    return 0;
}
static void kb_load_mode(Kb *k) {
    u8 f[4] = { 0, 0, 0, 0 };
    if (blob_load(KB_SAVE, f, 4)) {
        if (f[0] < 4) k->mode = f[0];
        if (f[1] <= KB_NLANGS) k->lang_set = f[1];
    }
    k->lang = (u8)(k->lang_set ? k->lang_set - 1 : kb_system_lang());
}
static void kb_save_mode(Kb *k) { u8 f[4] = { k->mode, k->lang_set, 0, 0 }; blob_save(KB_SAVE, f, 4); }
#define KB_L(k) (&KB_LANGS[(k)->lang])

static i32 kb_lh(const void *font) { return *(const i32 *)((const u8 *)font + 8); }

static void kb_load_dict(Kb *k) {
    i32 fd = f_open(KB_DICT, "r");
    if (fd < 0) return;
    u8 hdr[8];
    if (f_read(fd, hdr, 8) != 8) { f_close(fd); return; }
    u32 magic = (u32)hdr[0] | ((u32)hdr[1] << 8) | ((u32)hdr[2] << 16) | ((u32)hdr[3] << 24);
    if (magic != KB_DICT_MAGIC) { f_close(fd); return; }
    u8 *buf = (u8 *)app_malloc(KB_DICT_MAX);
    if (!buf) { f_close(fd); return; }
    for (int i = 0; i < 8; i++) buf[i] = hdr[i];
    u32 got = 8;
    while (got < KB_DICT_MAX) {
        u32 want = KB_DICT_MAX - got; if (want > 2048u) want = 2048u;
        i32 r = f_read(fd, buf + got, want);
        if (r <= 0) break;
        got += (u32)r;
    }
    f_close(fd);
    k->dict_buf = buf;
    k->dict_size = got;
}

#define KB_VIEW_H 42
static void kb_show(Kb *k) {
    int n = 0; for (int i = 0; i < k->len; i++) k->disp[n++] = k->buf[i];
    k->disp[n++] = '_'; k->disp[n] = 0;
    lv_label_set_text(k->txt, k->disp);
    lv_obj_update_layout(k->txt);
    i32 *c = (i32 *)((u8 *)k->txt + 0x14); i32 h = c[3] - c[1] + 1;
    lv_obj_set_pos(k->txt, 0, h > KB_VIEW_H ? KB_VIEW_H - h : 0);
    char b[TXT_MAX], *p = putn(b, k->len, 1); p = put(p, "/"); putn(p, KB_MAX, 1); set_txt(k->l_cnt, k->t_cnt, b);
}
static int kb_insert(Kb *k, const char *s) {
    int n = kb_clen(s); if (k->len + n > KB_MAX) { motor_once(4, 1); return 0; }
    for (int i = 0; i < n; i++) k->buf[k->len++] = s[i];
    k->buf[k->len] = 0; return 1;
}
static int kb_insert_str(Kb *k, const char *s, int cap_first) {
    int start_len = k->len;
    int first = 1;
    while (*s) {
        char c[5]; int n = kb_clen(s);
        kb_cap(KB_L(k), s, c, first && cap_first);
        if (!kb_insert(k, c)) break;
        first = 0; s += n;
    }
    return k->len - start_len;
}
static void kb_erase(Kb *k) {
    if (!k->len) return;
    do k->len--; while (k->len && ((u8)k->buf[k->len] & 0xc0) == 0x80);
    k->buf[k->len] = 0;
}
static void kb_autocap(Kb *k) {
    if (!k->len || (k->len >= 2 && k->buf[k->len - 1] == ' ' && (k->buf[k->len - 2] == '.' || k->buf[k->len - 2] == '!' || k->buf[k->len - 2] == '?'))) k->shift = 1;
}

static void kb_set_sug(Kb *k, u8 mode, const char *s0, const char *s1, const char *s2) {
    k->sug_mode = mode;
    const char *src[3] = { s0, s1, s2 };
    for (int i = 0; i < 3; i++) {
        int j = 0;
        if (src[i]) while (src[i][j] && j < 26) { k->sug[i][j] = src[i][j]; j++; }
        k->sug[i][j] = 0;
        lv_label_set_text(k->l_sug[i], k->sug[i][0] ? k->sug[i] : "-");
        set_bg_color(k->b_sug[i], (mode != 0 && i == 0 && k->sug[i][0]) ? C_BTN : C_CARD);
    }
}
static void kb_reset_sug(Kb *k) { kb_set_sug(k, 0, "Ok", "Sim", "Ja vou"); }

/* ---- Live prefix autocomplete from /user/pt_dict.bin ---- */
static void kb_update_autocomplete(Kb *k) {
    /* Find start of current partial word after last space */
    int ws = k->len;
    while (ws > 0 && k->buf[ws - 1] != ' ') ws--;
    int raw_len = k->len - ws;
    if (raw_len <= 0) { kb_reset_sug(k); return; }

    char pref[20]; int plen = 0;
    for (int i = ws; i < k->len && plen < 18; ) {
        int adv = 1;
        char c = kb_to_ascii_lo(k->buf + i, &adv);
        if (!c) { kb_reset_sug(k); return; }
        pref[plen++] = c;
        i += adv;
    }
    if (plen == 0) { kb_reset_sug(k); return; }

    char best_w[3][28];
    int best_r[3] = { 0x3fffffff, 0x3fffffff, 0x3fffffff };
    for (int i = 0; i < 3; i++) best_w[i][0] = 0;

    if (k->dict_buf && k->dict_size > 8) {
        u32 count = (u32)k->dict_buf[4] | ((u32)k->dict_buf[5] << 8);
        u32 off = 8;
        for (u32 i = 0; i < count && off + 3 <= k->dict_size; i++) {
            u8 ulen = k->dict_buf[off], alen = k->dict_buf[off + 1], rank = k->dict_buf[off + 2];
            off += 3;
            if (off + ulen + alen > k->dict_size) break;
            const char *uw = (const char *)(k->dict_buf + off);
            const char *aw = (const char *)(k->dict_buf + off + ulen);
            off += (u32)ulen + (u32)alen;

            if (alen < plen) continue;
            int match = 1;
            for (int p = 0; p < plen; p++) if (aw[p] != pref[p]) { match = 0; break; }
            if (!match) continue;
            /* Prefer exact/short + high frequency */
            int sc = (int)rank * 2 + (alen - plen) * 3;
            if (sc < best_r[2]) {
                int slot = (sc < best_r[0]) ? 0 : (sc < best_r[1]) ? 1 : 2;
                for (int m = 2; m > slot; m--) {
                    best_r[m] = best_r[m - 1];
                    int j = 0; while (best_w[m - 1][j]) { best_w[m][j] = best_w[m - 1][j]; j++; } best_w[m][j] = 0;
                }
                best_r[slot] = sc;
                int j = 0; for (; j < ulen && j < 26; j++) best_w[slot][j] = uw[j]; best_w[slot][j] = 0;
            }
        }
    } else {
        for (int i = 0; FALLBACK_WORDS[i]; i++) {
            const char *w = FALLBACK_WORDS[i]; int wl = 0; while (w[wl]) wl++;
            if (wl < plen) continue;
            int match = 1;
            for (int p = 0; p < plen; p++) if (w[p] != pref[p]) { match = 0; break; }
            if (!match) continue;
            int sc = i * 4 + (wl - plen) * 3;
            if (sc < best_r[2]) {
                int slot = (sc < best_r[0]) ? 0 : (sc < best_r[1]) ? 1 : 2;
                for (int m = 2; m > slot; m--) {
                    best_r[m] = best_r[m - 1];
                    int j = 0; while (best_w[m - 1][j]) { best_w[m][j] = best_w[m - 1][j]; j++; } best_w[m][j] = 0;
                }
                best_r[slot] = sc;
                int j = 0; while (w[j] && j < 26) { best_w[slot][j] = w[j]; j++; } best_w[slot][j] = 0;
            }
        }
    }

    if (best_w[0][0]) {
        k->last_word_len = (u8)raw_len;
        kb_set_sug(k, 3, best_w[0], best_w[1], best_w[2]);
    } else {
        kb_reset_sug(k);
    }
}

/* ---- Swipe word matcher ---- */
static int kb_swipe_score(const char *seq, int seq_n, const char *word, int wlen, int rank) {
    if (wlen < 2 || seq_n < 2) return 0x3fffffff;
    int f0 = seq[0] - 'a', wf = word[0] - 'a';
    int l0 = seq[seq_n - 1] - 'a', wl = word[wlen - 1] - 'a';
    if (f0 < 0 || f0 >= 26 || wf < 0 || wf >= 26 || l0 < 0 || l0 >= 26 || wl < 0 || wl >= 26) return 0x3fffffff;

    i32 ds = kb_abs((i32)QW_X[f0] - (i32)QW_X[wf]) + kb_abs((i32)QW_Y[f0] - (i32)QW_Y[wf]);
    if (ds > 42) return 0x3fffffff;
    i32 de = kb_abs((i32)QW_X[l0] - (i32)QW_X[wl]) + kb_abs((i32)QW_Y[l0] - (i32)QW_Y[wl]);
    if (de > 42) return 0x3fffffff;

    int pos = 0;
    i32 pen = ds * 3 + de * 3;
    for (int wi = 0; wi < wlen; wi++) {
        int wc = word[wi] - 'a';
        if (wc < 0 || wc >= 26) return 0x3fffffff;
        if (wi > 0 && word[wi] == word[wi - 1]) continue;
        int best_j = -1; i32 best_d = 999;
        for (int j = pos; j < seq_n; j++) {
            int sc = seq[j] - 'a';
            i32 d = kb_abs((i32)QW_X[sc] - (i32)QW_X[wc]) + kb_abs((i32)QW_Y[sc] - (i32)QW_Y[wc]);
            if (d < best_d) { best_d = d; best_j = j; if (d == 0) break; }
        }
        if (best_j < 0 || best_d > 58) return 0x3fffffff;
        pen += best_d * 2;
        pos = best_j;
    }
    pen += kb_abs(seq_n - wlen) * 5 + (rank / 4);
    return (int)pen;
}

static void kb_run_swipe(Kb *k) {
    char best_w[3][28];
    int best_s[3] = { 0x3fffffff, 0x3fffffff, 0x3fffffff };
    for (int i = 0; i < 3; i++) best_w[i][0] = 0;

    if (k->dict_buf && k->dict_size > 8) {
        u32 count = (u32)k->dict_buf[4] | ((u32)k->dict_buf[5] << 8);
        u32 off = 8;
        for (u32 i = 0; i < count && off + 3 <= k->dict_size; i++) {
            u8 ulen = k->dict_buf[off], alen = k->dict_buf[off + 1], rank = k->dict_buf[off + 2];
            off += 3;
            if (off + ulen + alen > k->dict_size) break;
            const char *uw = (const char *)(k->dict_buf + off);
            const char *aw = (const char *)(k->dict_buf + off + ulen);
            off += (u32)ulen + (u32)alen;

            int sc = kb_swipe_score(k->sw_seq, k->sw_n, aw, alen, rank);
            if (sc < best_s[2]) {
                int slot = (sc < best_s[0]) ? 0 : (sc < best_s[1]) ? 1 : 2;
                for (int m = 2; m > slot; m--) {
                    best_s[m] = best_s[m - 1];
                    int j = 0; while (best_w[m - 1][j]) { best_w[m][j] = best_w[m - 1][j]; j++; } best_w[m][j] = 0;
                }
                best_s[slot] = sc;
                int j = 0; for (; j < ulen && j < 26; j++) best_w[slot][j] = uw[j]; best_w[slot][j] = 0;
            }
        }
    } else {
        for (int i = 0; FALLBACK_WORDS[i]; i++) {
            const char *w = FALLBACK_WORDS[i]; int wl = 0; while (w[wl]) wl++;
            int sc = kb_swipe_score(k->sw_seq, k->sw_n, w, wl, i * 4);
            if (sc < best_s[2]) {
                int slot = (sc < best_s[0]) ? 0 : (sc < best_s[1]) ? 1 : 2;
                for (int m = 2; m > slot; m--) {
                    best_s[m] = best_s[m - 1];
                    int j = 0; while (best_w[m - 1][j]) { best_w[m][j] = best_w[m - 1][j]; j++; } best_w[m][j] = 0;
                }
                best_s[slot] = sc;
                int j = 0; while (w[j] && j < 26) { best_w[slot][j] = w[j]; j++; } best_w[slot][j] = 0;
            }
        }
    }

    if (best_w[0][0]) {
        int added = 0;
        if (k->len > 0 && k->buf[k->len - 1] != ' ') added += kb_insert(k, " ");
        added += kb_insert_str(k, best_w[0], k->shift);
        added += kb_insert(k, " ");
        k->last_word_len = (u8)added;
        k->shift = 0; kb_autocap(k);
        kb_set_sug(k, 1, best_w[0], best_w[1], best_w[2]);
        motor_once(1, 1);
    }
}

/* ---- Handwriting 16-point Unistroke Recognizer ---- */
static void kb_run_handwriting(Kb *k) {
    if (k->hw_n < 2) return;
    i32 dx = k->hw_x[k->hw_n - 1] - k->hw_x[0];
    i32 dy = k->hw_y[k->hw_n - 1] - k->hw_y[0];

    i32 cum[HW_MAX_PTS];
    cum[0] = 0;
    for (int i = 1; i < k->hw_n; i++) {
        cum[i] = cum[i - 1] + kb_abs(k->hw_x[i] - k->hw_x[i - 1]) + kb_abs(k->hw_y[i] - k->hw_y[i - 1]);
    }
    i32 total = cum[k->hw_n - 1];

    if (total < 18) {
        kb_insert(k, "."); kb_autocap(k); kb_reset_sug(k); motor_once(1, 1); return;
    }
    if (dx < -45 && kb_abs(dy) < 34 && total < (-dx) * 15 / 10) {
        kb_erase(k); kb_autocap(k); kb_reset_sug(k); motor_once(1, 1); return;
    }
    if (dx > 45 && kb_abs(dy) < 34 && total < dx * 15 / 10) {
        kb_insert(k, " "); kb_autocap(k); kb_reset_sug(k); motor_once(1, 1); return;
    }

    i32 rx[16], ry[16];
    i32 minx = 9999, maxx = -9999, miny = 9999, maxy = -9999;
    for (int p = 0; p < 16; p++) {
        i32 target = (total * p) / 15;
        int j = 1;
        while (j < k->hw_n - 1 && cum[j] < target) j++;
        i32 seg = cum[j] - cum[j - 1];
        i32 x, y;
        if (seg > 0) {
            i32 t = target - cum[j - 1];
            x = k->hw_x[j - 1] + ((k->hw_x[j] - k->hw_x[j - 1]) * t) / seg;
            y = k->hw_y[j - 1] + ((k->hw_y[j] - k->hw_y[j - 1]) * t) / seg;
        } else {
            x = k->hw_x[j]; y = k->hw_y[j];
        }
        rx[p] = x; ry[p] = y;
        if (x < minx) minx = x;
        if (x > maxx) maxx = x;
        if (y < miny) miny = y;
        if (y > maxy) maxy = y;
    }

    i32 w = maxx - minx, h = maxy - miny;
    i32 s = w > h ? w : h;
    if (s < 1) s = 1;
    i32 ox = (s - w) / 2, oy = (s - h) / 2;
    u8 nx[16], ny[16];
    for (int p = 0; p < 16; p++) {
        nx[p] = (u8)(((rx[p] - minx + ox) * 100) / s);
        ny[p] = (u8)(((ry[p] - miny + oy) * 100) / s);
    }

    u8 best_c[3] = { 0, 0, 0 };
    i32 best_d[3] = { 0x3fffffff, 0x3fffffff, 0x3fffffff };
    int ntpl = (int)(sizeof(HW_TPL) / sizeof(HW_TPL[0]));
    for (int t = 0; t < ntpl; t++) {
        i32 d = 0;
        const u8 *xy = HW_TPL[t].xy;
        for (int p = 0; p < 16; p++) {
            d += kb_abs((i32)nx[p] - (i32)xy[p * 2]) + kb_abs((i32)ny[p] - (i32)xy[p * 2 + 1]);
        }
        u8 ch = HW_TPL[t].ch;
        int dup = -1;
        for (int m = 0; m < 3; m++) if (best_c[m] == ch) { dup = m; break; }
        if (dup >= 0) {
            if (d < best_d[dup]) {
                best_d[dup] = d;
                while (dup > 0 && best_d[dup] < best_d[dup - 1]) {
                    i32 td = best_d[dup - 1]; best_d[dup - 1] = best_d[dup]; best_d[dup] = td;
                    u8 tc = best_c[dup - 1]; best_c[dup - 1] = best_c[dup]; best_c[dup] = tc;
                    dup--;
                }
            }
            continue;
        }
        if (d < best_d[2]) {
            int slot = (d < best_d[0]) ? 0 : (d < best_d[1]) ? 1 : 2;
            for (int m = 2; m > slot; m--) { best_d[m] = best_d[m - 1]; best_c[m] = best_c[m - 1]; }
            best_d[slot] = d; best_c[slot] = ch;
        }
    }

    if (best_c[0]) {
        char c0[5], c1[5], c2[5], tmp[2] = { 0, 0 };
        tmp[0] = (char)best_c[0]; kb_cap(KB_L(k), tmp, c0, k->shift);
        if (best_c[1]) { tmp[0] = (char)best_c[1]; kb_cap(KB_L(k), tmp, c1, k->shift); } else c1[0] = 0;
        if (best_c[2]) { tmp[0] = (char)best_c[2]; kb_cap(KB_L(k), tmp, c2, k->shift); } else c2[0] = 0;
        kb_insert(k, c0);
        k->shift = 0; kb_autocap(k);
        kb_set_sug(k, 2, c0, c1, c2);
        motor_once(1, 1);
    }
}

/* ---- Key hit testing & builders ---- */
static void kb_click(lv_event_t *e);
static void kb_pad_touch(lv_event_t *e);
static void kb_draw_touch(lv_event_t *e);
static void kb_build(Kb *k);

#define KB_RADIUS 7
static lv_obj_t *kb_key_in(Kb *k, lv_obj_t *parent, i32 x, i32 y, i32 w, i32 h, const char *label, u8 code, const char *s, u16 color, int clickable, u8 side) {
    if (k->nkeys >= KB_KEYS) return 0;
    Key *K = &k->key[k->nkeys++]; K->code = code; K->side = side;
    K->x = x; K->y = y; K->w = w; K->h = h; K->bg = color;
    int i = 0; if (s) for (; s[i] && i < 23; i++) K->s[i] = s[i];
    K->s[i] = 0;
    K->o = mk_box(parent, x, y, w, h, KB_RADIUS, color);
    K->lab = mk_text(K->o, 0, (h - kb_lh(KB_FONT)) / 2, w, KB_FONT, C_WHITE, ALIGN_CENTER, label);
    if (clickable) lv_obj_add_event_cb(K->o, kb_click, 0, k);
    else lv_obj_clear_flag(K->o, FL_CLICKABLE);
    return K->o;
}
static lv_obj_t *kb_key(Kb *k, i32 x, i32 y, i32 w, i32 h, const char *label, u8 code, const char *s, u16 color, int clickable) {
    return kb_key_in(k, k->pad, x, y, w, h, label, code, s, color, clickable, 0);
}
static void kb_row(Kb *k, const char *row, i32 x_lo, i32 x_hi, i32 y, int up, int clickable) {
    int cnt = kb_count(row); i32 x0 = x_lo + ((x_hi - x_lo) - ((cnt - 1) * 25 + 24)) / 2;
    for (int i = 0; *row; i++) {
        int n = kb_clen(row); char one[5], lab[5]; for (int j = 0; j < n; j++) one[j] = row[j]; one[n] = 0;
        kb_cap(KB_L(k), one, lab, up); kb_key(k, x0 + i * 25, y, 24, 50, lab, K_CHAR, one, C_BTN_OFF, clickable); row += n;
    }
}
static void kb_q2_row(Kb *k, const char *row, i32 start_col, i32 y, int up, u8 side) {
    i32 base_x = side ? SCREEN_W : 0;
    for (int i = 0; *row; i++) {
        int n = kb_clen(row); char one[5], lab[5]; for (int j = 0; j < n; j++) one[j] = row[j]; one[n] = 0;
        kb_cap(KB_L(k), one, lab, up);
        kb_key_in(k, k->q2_strip, base_x + 3 + (start_col + i) * 50, y, 48, 50, lab, K_CHAR, one, C_BTN_OFF, 0, side);
        row += n;
    }
}
static void kb_q2_animate_to(Kb *k, u8 new_half) {
    k->half = new_half;
    if (k->l_half) lv_label_set_text(k->l_half, k->half ? "<< Q-T" : "Y-P >>");
    if (!k->q2_strip) return;
    k->anim_from = k->strip_x;
    k->anim_to = k->half ? -SCREEN_W : 0;
    if (k->anim_from == k->anim_to) { k->anim_active = 0; return; }
    k->anim_t0 = lv_tick_get();
    k->anim_active = 1;
    if (k->timer) lv_timer_set_period(k->timer, 16);
}

static void kb_exec_key(Kb *k, int i) {
    if (i < 0 || i >= k->nkeys) return;
    Key *K = &k->key[i]; int was = k->shift; motor_once(1, 1);
    switch (K->code) {
    case K_CHAR: {
        char c[5]; kb_cap(KB_L(k), K->s, c, k->shift && k->layer != 2);
        kb_insert(k, c); k->pending = 0; if (k->layer != 2) k->shift = 0; kb_autocap(k);
        kb_update_autocomplete(k);
        break;
    }
    case K_SPACE: kb_insert(k, " "); k->pending = 0; kb_autocap(k); kb_reset_sug(k); break;
    case K_SHIFT: k->shift = !k->shift; break;
    case K_HALF: kb_q2_animate_to(k, !k->half); return;
    case K_SYM: k->layer = 2; was = -1; break;
    case K_EXTRA: k->layer = 3; was = -1; break;
    case K_ABC: k->layer = 0; was = -1; break;
    case K_DEL: kb_erase(k); k->pending = 0; kb_autocap(k); kb_update_autocomplete(k); break;
    case K_GROUP: {
        u32 now = lv_tick_get(); const char *g = K->s; int n = 0; for (const char *p = g; *p; p += kb_clen(p)) n++;
        int again = k->pending && k->tap_key == i && now - k->tap_t < 900;
        if (again) { kb_erase(k); k->tap_i = (u8)((k->tap_i + 1) % n); } else { k->tap_i = 0; k->tap_up = k->shift; }
        const char *p = g; for (int j = 0; j < k->tap_i; j++) p += kb_clen(p);
        char c[5]; kb_cap(KB_L(k), p, c, k->tap_up); if (kb_insert(k, c)) { k->pending = 1; k->tap_key = i; k->tap_t = now; }
        if (!again) k->shift = 0;
        break; }
    }
    if (was != k->shift || was == -1) kb_build(k);
    kb_show(k);
}

static int kb_hit_key(Kb *k, i32 lx, i32 ly) {
    for (int i = 0; i < k->nkeys; i++) {
        Key *K = &k->key[i];
        i32 kx = K->x;
        if (k->mode == 0 && K->y < 166) {
            if (K->side != k->half) continue;
            if (K->side) kx -= SCREEN_W;
        }
        if (lx >= kx - 1 && lx <= kx + K->w + 1 && ly >= K->y - 2 && ly <= K->y + K->h + 2) return i;
    }
    return -1;
}
static void kb_set_hi(Kb *k, int idx) {
    if (k->hi_key == idx) return;
    if (k->hi_key >= 0 && k->hi_key < k->nkeys) set_bg_color(k->key[k->hi_key].o, k->key[k->hi_key].bg);
    k->hi_key = idx;
    if (idx >= 0 && idx < k->nkeys) set_bg_color(k->key[idx].o, C_BTN);
}

static void kb_pad_touch(lv_event_t *e) {
    Kb *k = (Kb *)lv_event_get_user_data(e);
    if (k->over || (k->mode != 0 && k->mode != 1)) return;
    u32 code = lv_event_get_code(e);
    if (code != EV_PRESSED && code != EV_PRESSING && code != EV_RELEASED && code != EV_PRESS_LOST) return;
    i32 pt[2] = { 0, 0 };
    lv_indev_get_point(lv_indev_get_act(), pt);
    i32 lx = pt[0], ly = pt[1] - KB_PAD_Y;
    int hit = kb_hit_key(k, lx, ly);

    if (code == EV_PRESSED) {
        k->touching = 1; k->dragging_q2 = 0; k->start_x = lx; k->start_y = ly; k->last_x = lx; k->last_y = ly; k->touch_dist = 0;
        k->start_key = hit; k->sw_n = 0;
        if (k->mode == 1 && hit >= 0 && k->key[hit].code == K_CHAR && k->key[hit].s[0] >= 'a' && k->key[hit].s[0] <= 'z') {
            k->sw_seq[k->sw_n++] = k->key[hit].s[0];
        }
        kb_set_hi(k, hit);
    } else if (code == EV_PRESSING && k->touching) {
        k->touch_dist += kb_abs(lx - k->last_x) + kb_abs(ly - k->last_y);
        k->last_x = lx; k->last_y = ly;
        if (k->mode == 0 && k->q2_strip && k->start_y < 166) {
            i32 dx = lx - k->start_x, dy = ly - k->start_y;
            if (!k->dragging_q2 && kb_abs(dx) >= 14 && kb_abs(dx) > kb_abs(dy)) {
                k->dragging_q2 = 1;
                k->anim_active = 0;
                kb_set_hi(k, -1);
            }
            if (k->dragging_q2) {
                i32 base = k->half ? -SCREEN_W : 0;
                i32 nx = base + dx;
                if (nx > 0) nx = 0;
                if (nx < -SCREEN_W) nx = -SCREEN_W;
                k->strip_x = nx;
                lv_obj_set_pos(k->q2_strip, nx, 0);
            } else {
                kb_set_hi(k, hit);
            }
        } else {
            kb_set_hi(k, hit);
            if (k->mode == 1 && k->layer == 0 && hit >= 0 && k->key[hit].code == K_CHAR && k->key[hit].s[0] >= 'a' && k->key[hit].s[0] <= 'z') {
                char ch = k->key[hit].s[0];
                if (k->sw_n == 0 || (k->sw_seq[k->sw_n - 1] != ch && k->sw_n < SW_MAX_SEQ)) {
                    k->sw_seq[k->sw_n++] = ch;
                }
            }
        }
    } else if ((code == EV_RELEASED || code == EV_PRESS_LOST) && k->touching) {
        k->touching = 0;
        kb_set_hi(k, -1);
        if (k->mode == 0) {
            i32 dx = lx - k->start_x, dy = ly - k->start_y;
            if (k->dragging_q2 || (kb_abs(dx) >= 34 && kb_abs(dx) * 10 > kb_abs(dy) * 14)) {
                u8 want = k->half;
                if (dx <= -32) want = 1;
                else if (dx >= 32) want = 0;
                if (want != k->half) motor_once(1, 1);
                kb_q2_animate_to(k, want);
                k->dragging_q2 = 0;
            } else {
                int target = hit >= 0 ? hit : k->start_key;
                kb_exec_key(k, target);
            }
        } else {
            /* QWE Full QWERTY: Swipe word or normal tap */
            int is_swipe = (k->layer == 0 && k->start_key >= 0 && k->key[k->start_key].code == K_CHAR && k->sw_n >= 2 && k->touch_dist >= 28);
            if (is_swipe) {
                int was = k->shift;
                kb_run_swipe(k);
                if (was != k->shift) kb_build(k);
                kb_show(k);
            } else {
                int target = hit >= 0 ? hit : k->start_key;
                kb_exec_key(k, target);
            }
        }
    }
}

static void kb_draw_touch(lv_event_t *e) {
    Kb *k = (Kb *)lv_event_get_user_data(e);
    if (k->over || k->mode != 3) return;
    u32 code = lv_event_get_code(e);
    if (code != EV_PRESSED && code != EV_PRESSING && code != EV_RELEASED && code != EV_PRESS_LOST) return;
    i32 pt[2] = { 0, 0 };
    lv_indev_get_point(lv_indev_get_act(), pt);
    i32 lx = pt[0] - 4, ly = pt[1] - KB_PAD_Y;

    if (code == EV_PRESSED) {
        k->touching = 1; k->hw_n = 0; k->n_dots = 0;
        for (int i = 0; i < HW_DOTS; i++) if (k->dots[i]) lv_obj_add_flag(k->dots[i], FL_HIDDEN);
        if (k->draw_hint) lv_obj_add_flag(k->draw_hint, FL_HIDDEN);
        k->hw_x[k->hw_n] = lx; k->hw_y[k->hw_n] = ly; k->hw_n++;
        if (k->dots[0]) { lv_obj_set_pos(k->dots[0], lx - 2, ly - 2); lv_obj_clear_flag(k->dots[0], FL_HIDDEN); k->n_dots = 1; }
    } else if (code == EV_PRESSING && k->touching) {
        i32 px = k->hw_x[k->hw_n - 1], py = k->hw_y[k->hw_n - 1];
        if (kb_abs(lx - px) + kb_abs(ly - py) >= 4) {
            if (k->hw_n < HW_MAX_PTS) { k->hw_x[k->hw_n] = lx; k->hw_y[k->hw_n] = ly; k->hw_n++; }
            if (k->n_dots < HW_DOTS && k->dots[k->n_dots] && lx >= 2 && lx <= 244 && ly >= 2 && ly <= 158) {
                lv_obj_set_pos(k->dots[k->n_dots], lx - 2, ly - 2);
                lv_obj_clear_flag(k->dots[k->n_dots], FL_HIDDEN);
                k->n_dots++;
            }
        }
    } else if ((code == EV_RELEASED || code == EV_PRESS_LOST) && k->touching) {
        k->touching = 0;
        for (int i = 0; i < HW_DOTS; i++) if (k->dots[i]) lv_obj_add_flag(k->dots[i], FL_HIDDEN);
        if (k->draw_hint) lv_obj_clear_flag(k->draw_hint, FL_HIDDEN);
        int was = k->shift;
        kb_run_handwriting(k);
        if (was != k->shift) kb_build(k);
        kb_show(k);
    }
}

static void kb_build(Kb *k) {
    lv_obj_clean(k->pad); fill8(k->key, 0, sizeof k->key); k->nkeys = 0;
    k->hi_key = -1; k->draw_box = 0; k->draw_hint = 0;
    k->q2_clip = 0; k->q2_strip = 0; k->l_half = 0; k->anim_active = 0; k->dragging_q2 = 0;
    if (k->timer) lv_timer_set_period(k->timer, 100);
    for (int i = 0; i < HW_DOTS; i++) k->dots[i] = 0;

    const KbLang *L = KB_L(k); int up = k->shift && k->layer != 2;
    if (k->mode == 0) {
        /* Mode 0: Q2 (Split QWERTY, both halves inside a 512px sliding strip for 60 FPS animation!) */
        lv_obj_add_flag(k->pad, FL_CLICKABLE);
        k->q2_clip = mk_box(k->pad, 0, 0, SCREEN_W, 166, 0, C_BLACK);
        set_bg_opa(k->q2_clip, 0); lv_obj_clear_flag(k->q2_clip, FL_CLICKABLE);
        k->strip_x = k->half ? -SCREEN_W : 0;
        k->q2_strip = mk_box(k->q2_clip, k->strip_x, 0, SCREEN_W * 2, 166, 0, C_BLACK);
        set_bg_opa(k->q2_strip, 0); lv_obj_clear_flag(k->q2_strip, FL_CLICKABLE);

        if (k->layer == 2) {
            kb_q2_row(k, Q2_SL[0], 0, 0, 0, 0);
            kb_q2_row(k, Q2_SL[1], 0, 56, 0, 0);
            kb_q2_row(k, Q2_SL[2], 0, 112, 0, 0);
            kb_q2_row(k, Q2_SR[0], 0, 0, 0, 1);
            kb_q2_row(k, Q2_SR[1], 0, 56, 0, 1);
            kb_q2_row(k, Q2_SR[2], 0, 112, 0, 1);
        } else {
            kb_q2_row(k, Q2_L[0], 0, 0, up, 0);
            kb_q2_row(k, Q2_L[1], 0, 56, up, 0);
            kb_key_in(k, k->q2_strip, 3, 112, 48, 50, k->shift ? "AB" : "ab", K_SHIFT, 0, k->shift ? C_BTN : C_LINE, 0, 0);
            kb_q2_row(k, Q2_L[2], 1, 112, up, 0);

            kb_q2_row(k, Q2_R[0], 0, 0, up, 1);
            kb_q2_row(k, Q2_R[1], 0, 56, up, 1);
            kb_q2_row(k, Q2_R[2], 0, 112, up, 1);
        }
        kb_key(k, 3, 168, 44, 50, k->layer == 2 ? "abc" : "123", k->layer == 2 ? K_ABC : K_SYM, 0, C_BTN_OFF, 0);
        kb_key(k, 50, 168, 78, 50, k->half ? "<< Q-T" : "Y-P >>", K_HALF, 0, C_BTN, 0);
        k->l_half = k->key[k->nkeys - 1].lab;
        kb_key(k, 131, 168, 74, 50, "Esp", K_SPACE, 0, C_BTN_OFF, 0);
        kb_key(k, 208, 168, 45, 50, "<", K_DEL, 0, C_WARN, 0);
    } else if (k->mode == 1) {
        /* Mode 1: QWE (Full QWERTY + Swipe) */
        lv_obj_add_flag(k->pad, FL_CLICKABLE);
        char r0[24], r1[24]; const char *r2;
        if (k->layer == 2) { kb_row(k, ROW_SYM[0], 3, 253, 0, 0, 0); kb_row(k, ROW_SYM[1], 3, 253, 56, 0, 0); r2 = ROW_SYM[2]; }
        else if (k->layer == 3) {
            const char *rest = kb_take(L->extra, 10, r0); kb_row(k, r0, 3, 253, 0, up, 0);
            if (*rest) { kb_take(rest, 10, r1); kb_row(k, r1, 3, 253, 56, up, 0); r2 = KB_PUNCT1; } else { kb_row(k, KB_PUNCT1, 3, 253, 56, 0, 0); r2 = KB_PUNCT2; }
        } else { kb_row(k, L->rows[0], 3, 253, 0, up, 0); kb_row(k, L->rows[1], 3, 253, 56, up, 0); r2 = L->rows[2]; }
        { char t[24]; int sym = k->layer == 2;
          kb_take(r2, sym ? 9 : 7, t); kb_row(k, t, sym ? 3 : 41, 253, 112, sym ? 0 : up, 0); }
        if (k->layer != 2) kb_key(k, 3, 112, 36, 50, k->shift ? "AB" : "ab", K_SHIFT, 0, k->shift ? C_BTN : C_BTN_OFF, 0);
        kb_key(k, 3, 168, 60, 50, k->layer == 2 ? "abc" : "123", k->layer == 2 ? K_ABC : K_SYM, 0, C_BTN_OFF, 0);
        if (L->extra[0]) {
            char cap[8]; kb_take(L->extra, 2, cap);
            kb_key(k, 66, 168, 60, 50, k->layer == 3 ? "abc" : cap, k->layer == 3 ? K_ABC : K_EXTRA, 0, C_BTN_OFF, 0);
            kb_key(k, 129, 168, 90, 50, " ", K_SPACE, 0, C_BTN_OFF, 0);
        } else kb_key(k, 66, 168, 153, 50, " ", K_SPACE, 0, C_BTN_OFF, 0);
        kb_key(k, 222, 168, 31, 50, "<", K_DEL, 0, C_BTN_OFF, 0);
    } else if (k->mode == 2) {
        /* Mode 2: T9 (3x4 multi-tap) */
        lv_obj_clear_flag(k->pad, FL_CLICKABLE);
        for (int d = 1; d <= 9; d++) {
            char lab[24]; int n = 0, glyphs = 0; const char *g = L->group[d];
            while (*g && glyphs < 6) { int c = kb_clen(g); if (c == 1 && *g >= '0' && *g <= '9') { g++; continue; } for (int j = 0; j < c; j++) lab[n++] = g[j]; g += c; glyphs++; }
            lab[n] = 0;
            kb_key(k, 3 + ((d - 1) % 3) * 86, ((d - 1) / 3) * 56, 82, 50, lab, K_GROUP, L->group[d], C_BTN_OFF, 1);
        }
        kb_key(k, 3, 168, 82, 50, k->shift ? "AB" : "ab", K_SHIFT, 0, k->shift ? C_BTN : C_BTN_OFF, 1);
        kb_key(k, 89, 168, 82, 50, "_", K_GROUP, L->group[0], C_BTN_OFF, 1);
        kb_key(k, 175, 168, 78, 50, "<", K_DEL, 0, C_BTN_OFF, 1);
    } else {
        /* Mode 3: DES (Handwriting canvas) */
        lv_obj_clear_flag(k->pad, FL_CLICKABLE);
        k->draw_box = mk_box(k->pad, 4, 0, 248, 162, 12, C_CARD);
        lv_obj_add_flag(k->draw_box, FL_CLICKABLE);
        lv_obj_add_event_cb(k->draw_box, kb_draw_touch, 0, k);
        k->draw_hint = mk_text(k->draw_box, 0, 68, 248, FT_SMALL, C_MUTED, ALIGN_CENTER, "Desenhe aqui");
        for (int i = 0; i < HW_DOTS; i++) {
            k->dots[i] = mk_box(k->draw_box, 0, 0, 6, 6, 3, C_A);
            lv_obj_clear_flag(k->dots[i], FL_CLICKABLE);
            lv_obj_add_flag(k->dots[i], FL_HIDDEN);
        }
        kb_key(k, 3, 168, 58, 50, k->shift ? "AB" : "ab", K_SHIFT, 0, k->shift ? C_BTN : C_BTN_OFF, 1);
        kb_key(k, 65, 168, 114, 50, "Espaco", K_SPACE, 0, C_BTN_OFF, 1);
        kb_key(k, 183, 168, 32, 50, ".", K_CHAR, ".", C_BTN_OFF, 1);
        kb_key(k, 219, 168, 34, 50, "<", K_DEL, 0, C_BTN_OFF, 1);
    }
}
static void kb_modetext(Kb *k) {
    static const char *const NM[4] = { "Q2", "QWE", "T9", "DES" };
    lv_label_set_text(k->l_mode, NM[k->mode & 3]);
}

static void kb_leave(Kb *k) {
    if (k->leaving) return;
    k->leaving = 1; wm_open(3, -1, 0, BACK_ANIM);
}
static void kb_sent(Kb *k, const char *msg) {
    if (k->over) return;
    k->over = mk_root(k->scr); mk_text(k->over, 0, 170, SCREEN_W, FT_NAME, C_WHITE, ALIGN_CENTER, msg); k->over_t = lv_tick_get();
}
static void kb_send(Kb *k) {
    if (!k->len || k->over) return;
    if (!phone_linked()) { motor_once(4, 1); kb_sent(k, "Sem celular"); return; }
    send_reply(k->seq, k->buf, k->len); motor_once(1, 1); kb_sent(k, "Enviado"); k->ok = 1;
}

static void kb_click(lv_event_t *e) {
    Kb *k = (Kb *)lv_event_get_user_data(e); lv_obj_t *t = lv_event_get_target(e);
    if (lv_event_get_code(e) != EV_CLICKED || k->over) return;
    int i = 0; while (i < k->nkeys && k->key[i].o != t) i++;
    kb_exec_key(k, i);
}

static void kb_sug_click(lv_event_t *e) {
    Kb *k = (Kb *)lv_event_get_user_data(e); lv_obj_t *t = lv_event_get_target(e);
    if (lv_event_get_code(e) != EV_CLICKED || k->over) return;
    int idx = -1;
    for (int i = 0; i < 3; i++) if (k->b_sug[i] == t) { idx = i; break; }
    if (idx < 0 || !k->sug[idx][0]) return;
    motor_once(1, 1);
    int was = k->shift;
    if (k->sug_mode == 0) {
        if (k->len > 0 && k->buf[k->len - 1] != ' ') kb_insert(k, " ");
        kb_insert_str(k, k->sug[idx], k->shift);
        kb_insert(k, " ");
        k->shift = 0; kb_autocap(k);
    } else if (k->sug_mode == 1) {
        if (idx > 0 && k->last_word_len <= k->len) {
            k->len = (u8)(k->len - k->last_word_len);
            k->buf[k->len] = 0;
            int added = 0;
            if (k->len > 0 && k->buf[k->len - 1] != ' ') added += kb_insert(k, " ");
            added += kb_insert_str(k, k->sug[idx], k->len == 0);
            added += kb_insert(k, " ");
            k->last_word_len = (u8)added;
            for (int i = 0; i < 3; i++) set_bg_color(k->b_sug[i], i == idx ? C_BTN : C_CARD);
        }
    } else if (k->sug_mode == 2) {
        if (idx > 0) {
            kb_erase(k);
            kb_insert(k, k->sug[idx]);
            for (int i = 0; i < 3; i++) set_bg_color(k->b_sug[i], i == idx ? C_BTN : C_CARD);
        }
    } else if (k->sug_mode == 3) {
        /* Prefix autocomplete: replace partial word with full accented word + space */
        if (k->last_word_len <= k->len) {
            int ws = k->len - k->last_word_len;
            int cap = (ws < k->len && k->buf[ws] >= 'A' && k->buf[ws] <= 'Z');
            k->len = (u8)ws;
            k->buf[k->len] = 0;
            kb_insert_str(k, k->sug[idx], cap);
            kb_insert(k, " ");
            k->shift = 0; kb_autocap(k);
            kb_reset_sug(k);
        }
    }
    if (was != k->shift) kb_build(k);
    kb_show(k);
}

static void kb_head(lv_event_t *e) {
    Kb *k = (Kb *)lv_event_get_user_data(e); lv_obj_t *t = lv_event_get_target(e);
    if (lv_event_get_code(e) != EV_CLICKED || k->over) return;
    motor_once(1, 1);
    if (t == k->b_mode) {
        k->mode = (u8)((k->mode + 1) % 4);
        k->layer = 0; k->half = 0; k->pending = 0; kb_save_mode(k); kb_modetext(k); kb_autocap(k); kb_build(k); kb_show(k);
    } else if (t == k->b_lang) {
        if (KB_NLANGS < 2) return;
        k->lang = (u8)((k->lang + 1) % KB_NLANGS); k->lang_set = (u8)(k->lang + 1);
        lv_label_set_text(k->l_lang, KB_L(k)->name); k->layer = 0; k->pending = 0; kb_save_mode(k); kb_autocap(k); kb_build(k); kb_show(k);
    } else if (t == k->b_send) kb_send(k);
}

static void kb_tick(lv_timer_t *t) {
    Kb *k = (Kb *)timer_user_data(t); u32 now = lv_tick_get();
    if (k->anim_active && k->q2_strip) {
        const u32 DUR = 180u;
        u32 dt = now - k->anim_t0;
        if (dt >= DUR) {
            k->strip_x = k->anim_to;
            lv_obj_set_pos(k->q2_strip, k->strip_x, 0);
            k->anim_active = 0;
            lv_timer_set_period(t, 100);
        } else {
            i32 rem = (i32)(DUR - dt);
            i32 cur = k->anim_to - ((k->anim_to - k->anim_from) * rem * rem) / (i32)(DUR * DUR);
            if (cur != k->strip_x) {
                k->strip_x = cur;
                lv_obj_set_pos(k->q2_strip, cur, 0);
            }
        }
    }
    if (k->pending && now - k->tap_t > 900) { k->pending = 0; int was = k->shift; kb_autocap(k); if (was != k->shift) kb_build(k); }
    if (k->over && now - k->over_t > (k->ok ? 700u : 1500u)) { if (k->ok) kb_leave(k); else { lv_obj_del(k->over); k->over = 0; } }
}

static void kb_screen(lv_event_t *e) {
    Kb *k = (Kb *)lv_event_get_user_data(e); u32 code = lv_event_get_code(e);
    if (code == EV_DELETE) {
        if (k->timer) lv_timer_del(k->timer);
        if (k->dict_buf) { app_free(k->dict_buf); k->dict_buf = 0; }
        app_free(k); return;
    }
    if (code == EV_GESTURE && lv_indev_get_gesture_dir(lv_indev_get_act()) == 2) {
        i32 pt[2] = { 0, 0 }; lv_indev_get_point(lv_indev_get_act(), pt);
        if (pt[1] < KB_PAD_Y) { kb_leave(k); ui_gesture_consume(); }
    }
}

static lv_obj_t *kb_create(u32 param) {
    lv_obj_t *scr = lv_obj_create(0);
    Kb *k = (Kb *)app_malloc(sizeof(Kb)); if (!k) return scr;
    fill8(k, 0, sizeof(Kb)); k->scr = scr; *(void **)((u8 *)scr + 0x10) = k; k->hi_key = -1;
    lv_obj_clear_flag(scr, FL_SCROLLABLE); set_bg_color(scr, C_BLACK); set_bg_opa(scr, 255);
    u32 *blk = (u32 *)param;
    if (param >= 0x20000000u && param < 0x40000000u && (param & 3) == 0 && blk[0] == KB_MAGIC) { k->seq = blk[1]; blk[0] = 0; app_free(blk); k->ok = 0; }
    else {
        char b[TXT_MAX], *p = put(b, "0x"); for (int i = 28; i >= 0; i -= 4) *p++ = "0123456789abcdef"[(param >> i) & 15]; *p = 0;
        mk_text(scr, 14, 130, 228, FT_BTN, C_WHITE, ALIGN_CENTER, "Abra por uma mensagem"); mk_text(scr, 14, 230, 228, FT_SMALL, C_MUTED, ALIGN_CENTER, b);
        lv_obj_add_event_cb(scr, kb_screen, 0, k); return scr;
    }
    kb_load_mode(k);
    kb_load_dict(k);

    /* Header: Mode (Q2/QWE/T9/DES), Language, Enviar */
    k->b_mode = mk_box(scr, 3, 4, 76, 40, KB_RADIUS + 3, C_BTN_OFF);
    k->l_mode = mk_text(k->b_mode, 0, (40 - kb_lh(FT_SMALL)) / 2, 76, FT_SMALL, C_WHITE, ALIGN_CENTER, "");
    lv_obj_add_event_cb(k->b_mode, kb_head, 0, k);
    if (KB_NLANGS > 1) {
        k->b_lang = mk_box(scr, 86, 4, 76, 40, KB_RADIUS + 3, C_BTN_OFF);
        k->l_lang = mk_text(k->b_lang, 0, (40 - kb_lh(FT_SMALL)) / 2, 76, FT_SMALL, C_WHITE, ALIGN_CENTER, KB_L(k)->name);
        lv_obj_add_event_cb(k->b_lang, kb_head, 0, k);
    }
    k->b_send = mk_box(scr, 169, 4, 84, 40, KB_RADIUS + 3, C_BTN);
    mk_text(k->b_send, 0, (40 - kb_lh(FT_SMALL)) / 2, 84, FT_SMALL, C_WHITE, ALIGN_CENTER, "Enviar");
    lv_obj_add_event_cb(k->b_send, kb_head, 0, k);

    /* Text field (y 48..114) */
    k->field = mk_box(scr, 3, 48, 250, 66, KB_RADIUS + 3, C_CARD);
    k->view = mk_box(k->field, 8, 4, 234, KB_VIEW_H, 0, C_CARD);
    k->txt = mk_text(k->view, 0, 0, 234, KB_FONT, C_WHITE, ALIGN_LEFT, "_");
    k->l_cnt = mk_text(k->field, 146, 66 - 2 - kb_lh(FT_SMALL), 96, FT_SMALL, C_MUTED, 3, "0/100");

    /* Suggestion bar (y 118..152) */
    for (int i = 0; i < 3; i++) {
        k->b_sug[i] = mk_box(scr, 3 + i * 84, 118, 81, 32, 10, C_CARD);
        k->l_sug[i] = mk_text(k->b_sug[i], 0, (32 - kb_lh(KB_FONT)) / 2, 81, KB_FONT, C_WHITE, ALIGN_CENTER, "");
        lv_obj_add_event_cb(k->b_sug[i], kb_sug_click, 0, k);
    }
    kb_reset_sug(k);

    /* Pad (y 156..380) */
    k->pad = mk_box(scr, 0, KB_PAD_Y, SCREEN_W, 224, 0, C_BLACK); set_bg_opa(k->pad, 0);
    lv_obj_add_event_cb(k->pad, kb_pad_touch, 0, k);

    kb_modetext(k); kb_autocap(k); kb_build(k); kb_show(k);
    k->timer = lv_timer_create(kb_tick, 100, k);
    lv_obj_add_event_cb(scr, kb_screen, 0, k);
    return scr;
}

static u32 kb_event(u32 cls, u32 kind, void *data) {
    (void)data; cls &= 0xff; kind &= 0xff;
    if (cls == 0 && kind == 0) { wm_set_current(KB_ID); return 0; }
    if (cls == 0 && kind == 8) return 0x2c4;
    return 0;
}
static void kb_nop(void) { }
static void kb_register(void) {
    u32 *r = (u32 *)(0x200fb4e4u + KB_ID * 0x30u);
    if (r[7] == (u32)kb_create) return;
    r[2] = 0x0a; r[3] = 2; r[7] = (u32)kb_create; r[8] = 0; r[9] = (u32)kb_event; r[10] = (u32)kb_nop; r[11] = (u32)kb_nop;
    r[0] = 0x01d30000u | KB_ID;
}

static lv_obj_t *kid(lv_obj_t *o, u32 i) {
    u8 *spec = *(u8 **)((u8 *)o + 8); if (!spec || i >= *(u32 *)(spec + 4)) return 0;
    return (*(lv_obj_t ***)spec)[i];
}
static u32 nkids(lv_obj_t *o) { u8 *spec = *(u8 **)((u8 *)o + 8); return spec ? *(u32 *)(spec + 4) : 0; }
static void kb_row_click(lv_event_t *e) {
    if (lv_event_get_code(e) != EV_CLICKED) return;
    u8 *rec = (u8 *)app_malloc(0x600); u32 *blk = (u32 *)app_malloc(8); u8 flag = 0;
    if (!rec || !blk) { if (rec) app_free(rec); if (blk) app_free(blk); return; }
    fill8(rec, 0, 0x600);
    fetch_notice(rec, *(u32 *)0x201160a8, *(u32 *)0x201160a4, &flag);
    blk[0] = KB_MAGIC; blk[1] = *(u32 *)(rec + 0x124); app_free(rec);
    kb_register(); motor_once(1, 1);
    wm_open(2, KB_ID, (i32)(u32)blk, 0xf);
}
static void kb_add_row(void) {
    lv_obj_t *scr = notice_screen(); if (!scr) return;
    lv_obj_t *cont = kid(scr, 0); if (!cont) return;
    lv_obj_update_layout(cont);
    const void *font = F(0x2c213a90, const void *, (u32))(0);
    const i32 GAP = 10, TOP = 20;
    i32 *cc = (i32 *)((u8 *)cont + 0x14), *f0 = nkids(cont) ? (i32 *)((u8 *)kid(cont, 0) + 0x14) : 0;
    i32 RH = reply_count() > 0 && f0 ? f0[3] - f0[1] + 1 : kb_lh(font) + 24;
    lv_obj_t *row = mk_box(cont, 0, TOP, 254, RH, 26, C_BTN);
    mk_text(row, 0, (RH - kb_lh(font)) / 2, 254, font, C_WHITE, ALIGN_CENTER, "Responder");
    lv_obj_add_event_cb(row, kb_row_click, 0, 0);
    u32 n = nkids(cont) - 1;
    if (reply_count() > 0) {
        for (u32 i = 0; i < n; i++) { lv_obj_t *c = kid(cont, i); i32 *b = (i32 *)((u8 *)c + 0x14); lv_obj_set_pos(c, b[0] - cc[0], b[1] - cc[1] + RH + GAP); }
    } else if (n) {
        lv_obj_set_pos(row, 0, f0[3] - cc[1] + 24);
    }
}
__attribute__((section(".text.entry.reply"))) void reply_page(u32 screen, u32 index, u32 id) {
    stock_reply_main(screen, index, id);
    kb_add_row();
}
__attribute__((section(".text.entry.reply2"))) void reply_refresh(void) {
    stock_reply_page();
    kb_add_row();
}
