/* Pure C99 Mandarin text-to-phoneme frontend (zero malloc, < 3 KB stack). */
#include "g2p_zh.h"
#include "g2p_zh_data.h"
#include <string.h>

#define MAX_CP  512
#define MAX_TOK 512

typedef struct {
    uint16_t cp;     /* 0 if punctuation/space */
    uint8_t  init;   /* 0 = zero initial, else 9..29 */
    uint8_t  fin;    /* 30..224 if Han, else 0..8 punct/space */
    uint8_t  tone;   /* 1..5 if Han, else 0 */
    uint8_t  lock;   /* 1 = skip tone sandhi (e.g. digit-by-digit year) */
} zh_tok;

static inline uint16_t zh_char_lookup(uint32_t cp) {
    uint32_t idx = cp - 0x4E00u;
    uint32_t bit = idx * ZH_CHAR_BITS;
    uint32_t byte = bit >> 3;
    uint32_t shift = bit & 7u;
    uint32_t v = (uint32_t)zh_char_packed[byte] >> shift;
    if (shift + ZH_CHAR_BITS > 8u)  v |= (uint32_t)zh_char_packed[byte + 1] << (8u - shift);
    if (shift + ZH_CHAR_BITS > 16u) v |= (uint32_t)zh_char_packed[byte + 2] << (16u - shift);
    return (uint16_t)(v & ((1u << ZH_CHAR_BITS) - 1u));
}

static inline uint8_t zh_fin_set_tone(uint8_t fin, int new_tone) {
    int base = ((int)fin - 30) / 5;
    return (uint8_t)(30 + base * 5 + (new_tone - 1));
}

static int utf8_decode(const char *s, uint32_t *out, int max_n) {
    int n = 0;
    const unsigned char *p = (const unsigned char *)s;
    while (*p && n < max_n) {
        uint32_t c;
        if (*p < 0x80) { c = *p++; }
        else if ((*p & 0xE0) == 0xC0 && (p[1] & 0xC0) == 0x80) {
            c = ((uint32_t)(p[0] & 0x1F) << 6) | (p[1] & 0x3F); p += 2;
        } else if ((*p & 0xF0) == 0xE0 && (p[1] & 0xC0) == 0x80 && (p[2] & 0xC0) == 0x80) {
            c = ((uint32_t)(p[0] & 0x0F) << 12) | ((uint32_t)(p[1] & 0x3F) << 6) | (p[2] & 0x3F); p += 3;
        } else if ((*p & 0xF8) == 0xF0 && (p[1] & 0xC0) == 0x80 && (p[2] & 0xC0) == 0x80 && (p[3] & 0xC0) == 0x80) {
            c = ((uint32_t)(p[0] & 0x07) << 18) | ((uint32_t)(p[1] & 0x3F) << 12) | ((uint32_t)(p[2] & 0x3F) << 6) | (p[3] & 0x3F); p += 4;
        } else { p++; continue; }
        out[n++] = c;
    }
    return n;
}

static void push_syl(zh_tok *toks, int *nt, int max_t, uint16_t cp, uint16_t sid, uint8_t lock) {
    if (*nt >= max_t) return;
    uint8_t init = zh_syls[sid][0];
    uint8_t fin  = zh_syls[sid][1];
    toks[*nt].cp   = (uint16_t)cp;
    toks[*nt].init = init;
    toks[*nt].fin  = fin;
    toks[*nt].tone = (uint8_t)(((int)fin - 30) % 5 + 1);
    toks[*nt].lock = lock;
    (*nt)++;
}

static void push_punct(zh_tok *toks, int *nt, int max_t, uint8_t id) {
    if (*nt >= max_t) return;
    if (*nt > 0 && toks[*nt - 1].cp == 0 && id == ZH_PH_SPACE) return; /* collapse spaces */
    if (*nt > 0 && toks[*nt - 1].cp == 0 && toks[*nt - 1].fin == ZH_PH_SPACE && id != ZH_PH_SPACE) {
        toks[*nt - 1].fin = id;
        return;
    }
    toks[*nt].cp = 0; toks[*nt].init = 0; toks[*nt].fin = id; toks[*nt].tone = 0; toks[*nt].lock = 1;
    (*nt)++;
}

/* Read integer 0..99999999 in natural Mandarin words */
static void push_int(zh_tok *toks, int *nt, int max_t, unsigned long v) {
    if (v == 0) { push_syl(toks, nt, max_t, 0x96F6, zh_num_syl[0], 1); return; }
    if (v >= 10000ul) {
        unsigned long hi = v / 10000ul, lo = v % 10000ul;
        push_int(toks, nt, max_t, hi);
        push_syl(toks, nt, max_t, 0x4E07, zh_num_syl[13], 1); /* 万 */
        if (lo > 0) {
            if (lo < 1000ul) push_syl(toks, nt, max_t, 0x96F6, zh_num_syl[0], 1);
            push_int(toks, nt, max_t, lo);
        }
        return;
    }
    int need_zero = 0;
    unsigned long units[4] = {1000ul, 100ul, 10ul, 1ul};
    int unit_idx[4] = {12, 11, 10, -1}; /* 千 百 十 */
    uint16_t unit_cp[4] = {0x5343, 0x767E, 0x5341, 0};
    int started = 0;
    for (int i = 0; i < 4; i++) {
        unsigned long d = (v / units[i]) % 10ul;
        if (d > 0) {
            if (need_zero) { push_syl(toks, nt, max_t, 0x96F6, zh_num_syl[0], 1); need_zero = 0; }
            if (!(i == 2 && d == 1 && !started)) { /* 10 -> 十, 15 -> 十五 */
                push_syl(toks, nt, max_t, (uint16_t)('0' + d), zh_num_syl[d], 1);
            }
            if (unit_idx[i] >= 0) push_syl(toks, nt, max_t, unit_cp[i], zh_num_syl[unit_idx[i]], 1);
            started = 1;
        } else if (started) {
            need_zero = 1;
        }
    }
}

static void push_digits(zh_tok *toks, int *nt, int max_t, const uint32_t *cps, int a, int b) {
    for (int i = a; i < b; i++) {
        int d = (int)(cps[i] - '0');
        push_syl(toks, nt, max_t, (uint16_t)('0' + d), zh_num_syl[d], 1);
    }
}

static int bsearch_phrase(const uint32_t *cps, int k, const uint16_t *table_cp, int count) {
    int lo = 0, hi = count - 1;
    while (lo <= hi) {
        int mid = (lo + hi) >> 1;
        const uint16_t *row = table_cp + mid * k;
        int cmp = 0;
        for (int i = 0; i < k; i++) {
            if (cps[i] != row[i]) { cmp = cps[i] < row[i] ? -1 : 1; break; }
        }
        if (cmp == 0) return mid;
        if (cmp < 0) hi = mid - 1; else lo = mid + 1;
    }
    return -1;
}

static int match_phrase(const uint32_t *cps, int rem, uint16_t *out_sids) {
#if ZH_P4_COUNT > 0
    if (rem >= 4) {
        int idx = bsearch_phrase(cps, 4, &zh_p4_cp[0][0], ZH_P4_COUNT);
        if (idx >= 0) { for (int i = 0; i < 4; i++) out_sids[i] = zh_p4_syl[idx][i]; return 4; }
    }
#endif
#if ZH_P3_COUNT > 0
    if (rem >= 3) {
        int idx = bsearch_phrase(cps, 3, &zh_p3_cp[0][0], ZH_P3_COUNT);
        if (idx >= 0) { for (int i = 0; i < 3; i++) out_sids[i] = zh_p3_syl[idx][i]; return 3; }
    }
#endif
#if ZH_P2_COUNT > 0
    if (rem >= 2) {
        int idx = bsearch_phrase(cps, 2, &zh_p2_cp[0][0], ZH_P2_COUNT);
        if (idx >= 0) { for (int i = 0; i < 2; i++) out_sids[i] = zh_p2_syl[idx][i]; return 2; }
    }
#endif
    return 0;
}

static int is_digit(uint32_t c) { return c >= '0' && c <= '9'; }
static int is_han(uint32_t c) { return c >= 0x4E00u && c < 0xA000u; }
static int is_ascii_alpha(uint32_t c) { return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z'); }

static void push_raw_syl(zh_tok *toks, int *nt, int max_t, uint8_t init, uint8_t fin) {
    if (*nt >= max_t) return;
    toks[*nt].cp   = 1;
    toks[*nt].init = init;
    toks[*nt].fin  = fin;
    toks[*nt].tone = (uint8_t)(((int)fin - 30) % 5 + 1);
    toks[*nt].lock = 1;
    (*nt)++;
}

/* Standard Mandarin tone sandhi: 不(4->2), 一(4->2, 1/2/3->4), 3+3 -> 2+3 */
static void apply_sandhi(zh_tok *toks, int n) {
    for (int i = 0; i < n; i++) {
        if (toks[i].cp == 0 || toks[i].lock) continue;
        if (i + 1 < n && toks[i + 1].cp != 0) {
            int nxt = toks[i + 1].tone;
            if (toks[i].cp == 0x4E0D && toks[i].tone == 4 && nxt == 4) { /* 不 */
                toks[i].tone = 2; toks[i].fin = zh_fin_set_tone(toks[i].fin, 2);
            } else if (toks[i].cp == 0x4E00 && toks[i].tone == 1 &&
                       !(i > 0 && toks[i - 1].cp == 0x7B2C)) { /* 一 (not after 第) */
                if (nxt == 4) { toks[i].tone = 2; toks[i].fin = zh_fin_set_tone(toks[i].fin, 2); }
                else if (nxt >= 1 && nxt <= 3) { toks[i].tone = 4; toks[i].fin = zh_fin_set_tone(toks[i].fin, 4); }
            }
        }
    }
    /* Tone 3 sandhi over contiguous phrase runs */
    int i = 0;
    while (i < n) {
        if (toks[i].cp == 0 || toks[i].tone != 3 || toks[i].lock) { i++; continue; }
        int j = i;
        while (j < n && toks[j].cp != 0 && toks[j].tone == 3 && !toks[j].lock) j++;
        if (j - i >= 2) {
            for (int k = i; k < j - 1; k++) {
                toks[k].tone = 2;
                toks[k].fin = zh_fin_set_tone(toks[k].fin, 2);
            }
        }
        i = j;
    }
}

int zh_g2p_text_to_ids(const char *text, uint8_t *out_ids, int max_ids) {
    if (!text || !out_ids || max_ids < 3) return -1;
    uint32_t cps[MAX_CP];
    zh_tok toks[MAX_TOK];
    int nc = utf8_decode(text, cps, MAX_CP);
    int nt = 0;

    for (int i = 0; i < nc; ) {
        uint32_t c = cps[i];
        /* Numbers / percentages / years / decimals */
        if (is_digit(c) || (c == '-' && i + 1 < nc && is_digit(cps[i + 1]))) {
            int neg = 0;
            if (c == '-') { neg = 1; i++; }
            int a = i;
            while (i < nc && is_digit(cps[i])) i++;
            int b = i;
            int has_dec = 0, da = 0, db = 0;
            if (i + 1 < nc && cps[i] == '.' && is_digit(cps[i + 1])) {
                has_dec = 1; i++; da = i;
                while (i < nc && is_digit(cps[i])) i++;
                db = i;
            }
            int is_pct = (i < nc && cps[i] == '%');
            if (is_pct) {
                i++;
                push_syl(toks, &nt, MAX_TOK, 0x767E, ZH_SYL_BAI, 1); /* 百 */
                push_syl(toks, &nt, MAX_TOK, 0x5206, ZH_SYL_FEN, 1); /* 分 */
                push_syl(toks, &nt, MAX_TOK, 0x4E4B, ZH_SYL_ZHI, 1); /* 之 */
            }
            if (neg) push_syl(toks, &nt, MAX_TOK, 0x8D1F, ZH_SYL_FU, 1); /* 负 */
            if (!has_dec && !is_pct && (b - a) == 4 && i < nc && cps[i] == 0x5E74) {
                push_digits(toks, &nt, MAX_TOK, cps, a, b); /* 2026年 -> 二零二六 */
            } else if ((b - a) <= 8) {
                unsigned long val = 0;
                for (int k = a; k < b; k++) val = val * 10ul + (unsigned long)(cps[k] - '0');
                push_int(toks, &nt, MAX_TOK, val);
            } else {
                push_digits(toks, &nt, MAX_TOK, cps, a, b);
            }
            if (has_dec) {
                push_syl(toks, &nt, MAX_TOK, 0x70B9, zh_num_syl[15], 1); /* 点 */
                push_digits(toks, &nt, MAX_TOK, cps, da, db);
            }
            if (!is_pct) {
                int j = i;
                if (j < nc && cps[j] == ' ') j++;
                if (j < nc) {
                    uint32_t u = cps[j];
                    int ul = (u == 'T' || u == 't') ? 1 : (u == 'G' || u == 'g') ? 2 :
                             (u == 'M' || u == 'm') ? 3 : (u == 'K' || u == 'k') ? 4 : 0;
                    if (ul) {
                        int k = j + 1;
                        if (k < nc && (cps[k] == 'i' || cps[k] == 'I')) k++;
                        if (k < nc && (cps[k] == 'B' || cps[k] == 'b')) k++;
                        if (k >= nc || !is_ascii_alpha(cps[k])) {
                            if (ul == 1)      push_raw_syl(toks, &nt, MAX_TOK, 14, 83); /* T -> t i4 */
                            else if (ul == 2) push_raw_syl(toks, &nt, MAX_TOK, 20, 83); /* G -> j i4 */
                            else if (ul == 3) push_raw_syl(toks, &nt, MAX_TOK, 23, 53); /* M -> 兆 zh ao4 */
                            else              push_raw_syl(toks, &nt, MAX_TOK, 18, 60); /* K -> k ei1 */
                            i = k;
                        }
                    }
                }
            }
            continue;
        }
        /* Han characters (greedy polyphone match + O(1) fallback) */
        if (is_han(c)) {
            uint16_t sids[4];
            int m = match_phrase(cps + i, nc - i, sids);
            if (m > 0) {
                for (int k = 0; k < m; k++) push_syl(toks, &nt, MAX_TOK, cps[i + k], sids[k], 0);
                i += m;
            } else {
                push_syl(toks, &nt, MAX_TOK, c, zh_char_lookup(c), 0);
                i++;
            }
            continue;
        }
        /* Punctuation & whitespace */
        i++;
        switch (c) {
            case ',': case 0xFF0C: case 0x3001: push_punct(toks, &nt, MAX_TOK, ZH_PH_COMMA); break;
            case '.': case 0x3002:              push_punct(toks, &nt, MAX_TOK, ZH_PH_DOT);   break;
            case '?': case 0xFF1F:              push_punct(toks, &nt, MAX_TOK, ZH_PH_QUEST); break;
            case '!': case 0xFF01:              push_punct(toks, &nt, MAX_TOK, ZH_PH_EXCL);  break;
            case ':': case 0xFF1A:              push_punct(toks, &nt, MAX_TOK, ZH_PH_COLON); break;
            case ';': case 0xFF1B:              push_punct(toks, &nt, MAX_TOK, ZH_PH_SEMI);  break;
            case '"': case 0x201C: case 0x201D: case 0x2018: case 0x2019:
                break; /* Skip quote chars: id 3 is absent from training corpora */
            case ' ': case '\t': case '\r': case '\n':
                push_punct(toks, &nt, MAX_TOK, ZH_PH_SPACE); break;
            default: break;
        }
    }

    while (nt > 0 && toks[nt - 1].cp == 0 && toks[nt - 1].fin == ZH_PH_SPACE) nt--;
    if (nt == 0) return -1;
    apply_sandhi(toks, nt);

    /* Emit [0, ..., end_punct, 0] */
    int out_n = 0;
    out_ids[out_n++] = ZH_PH_PAD;
    for (int i = 0; i < nt; i++) {
        if (toks[i].cp == 0) {
            if (out_n + 2 >= max_ids) break;
            out_ids[out_n++] = toks[i].fin;
        } else {
            if (toks[i].init) {
                if (out_n + 3 >= max_ids) break;
                out_ids[out_n++] = toks[i].init;
            }
            if (out_n + 2 >= max_ids) break;
            out_ids[out_n++] = toks[i].fin;
        }
    }
    /* Ensure trailing sentence-end punctuation for KT_CTX=3 */
    if (out_n > 1) {
        uint8_t last = out_ids[out_n - 1];
        if (last != ZH_PH_DOT && last != ZH_PH_QUEST && last != ZH_PH_EXCL) {
            if (out_n + 2 <= max_ids) out_ids[out_n++] = ZH_PH_DOT;
        }
    }
    out_ids[out_n++] = ZH_PH_PAD;
    return out_n;
}

size_t zh_g2p_flash_bytes(void) {
    return (size_t)ZH_DATA_TOTAL_BYTES;
}
