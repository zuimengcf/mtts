/* anytts-zh — unified pure-C99 zero-malloc Mandarin TTS engine (24 kHz PCM16).
 * Derived from the architecture of kantiai/kanti-tts (Apache-2.0).
 *
 * Build modes (auto-detected unless -DKT_NO_AUTO or -DKT_LOWRAM is specified):
 *   Default (desktop / mobile / browser): pre-unpacks 3b/4b weights once at kt_init(),
 *     enables bit-exact ARM64 I8MM (M2+), SDOT (M1), or WASM SIMD128 microkernels.
 *   -DKT_LOWRAM : MCU / ~500 KB SRAM mode (no weight pre-unpack, fast C99 unpack, KT_F=8).
 *   -DKT_BIG    : 32-bit offsets for scaled models > 64 KB (s_q3, m_q4, etc.).
 *   -DKT_F=N    : override tile size (even, default 32 / 16 on WASM / 8 in LOWRAM).
 *
 * All modes are bit-exact across ARM64, x86-64, and WASM when compiled with -ffp-contract=off.
 */
#ifndef KT_ZH
#define KT_ZH
#endif

#ifndef KT_NO_AUTO
#  ifndef OPT_SCALE_LUT
#    define OPT_SCALE_LUT
#  endif
#  ifndef OPT_BATCH_SYNTH
#    define OPT_BATCH_SYNTH
#  endif
#  ifndef OPT_DWCONV_T
#    define OPT_DWCONV_T
#  endif
#  ifndef OPT_FFTN_OPT
#    define OPT_FFTN_OPT
#  endif
#  ifdef KT_LOWRAM
#    ifndef OPT_FAST_UNPACK
#      define OPT_FAST_UNPACK
#    endif
#    ifndef KT_F
#      define KT_F 8
#    endif
#  else
#    ifndef OPT_PREUNPACK
#      define OPT_PREUNPACK
#    endif
#    ifndef OPT_CACHE_SB
#      define OPT_CACHE_SB
#    endif
#    if defined(__aarch64__) && defined(__ARM_FEATURE_MATMUL_INT8)
#      ifndef OPT_I8MM
#        define OPT_I8MM
#      endif
#      ifndef OPT_NEON_EXACT_DSP
#        define OPT_NEON_EXACT_DSP
#      endif
#      ifndef KT_F
#        define KT_F 32
#      endif
#    elif defined(__aarch64__) && defined(__ARM_FEATURE_DOTPROD)
#      ifndef OPT_SDOT
#        define OPT_SDOT
#      endif
#      ifndef OPT_NEON_EXACT_DSP
#        define OPT_NEON_EXACT_DSP
#      endif
#      ifndef KT_F
#        define KT_F 32
#      endif
#    elif defined(__wasm_simd128__)
#      ifndef OPT_WASM_SIMD
#        define OPT_WASM_SIMD
#      endif
#      ifndef KT_F
#        define KT_F 16
#      endif
#    else
#      ifndef KT_F
#        define KT_F 32
#      endif
#    endif
#  endif
#endif

#ifndef __wasm__
#include <stdio.h>
#include <stdlib.h>
#define KT_FATAL(...) do { fprintf(stderr, __VA_ARGS__); abort(); } while (0)
#else
#define KT_FATAL(...) __builtin_trap()
#endif
#include <string.h>
#include "kt.h"
#ifdef KT_ZH
#include "g2p_zh.h"
#define ESP_PH_PAD   ZH_PH_PAD
#define ESP_PH_SPACE ZH_PH_SPACE
#define ESP_PH_EXCL  ZH_PH_EXCL
#define ESP_PH_QUOTE ZH_PH_QUOTE
#define ESP_PH_COMMA ZH_PH_COMMA
#define ESP_PH_DOT   ZH_PH_DOT
#define ESP_PH_COLON ZH_PH_COLON
#define ESP_PH_SEMI  ZH_PH_SEMI
#define ESP_PH_QUEST ZH_PH_QUEST
#else
#include "g2p.h"
#endif

#if defined(OPT_SDOT) || defined(OPT_I8MM) || defined(OPT_NEON_EXACT_DSP)
#include <arm_neon.h>
#endif
#ifdef OPT_WASM_SIMD
#include <wasm_simd128.h>
static inline int32_t wasm_hsum_i32x4(v128_t v) {
    return wasm_i32x4_extract_lane(v, 0) + wasm_i32x4_extract_lane(v, 1)
         + wasm_i32x4_extract_lane(v, 2) + wasm_i32x4_extract_lane(v, 3);
}
#endif

#define NFFT 1024
#define NB 513
#define HOP 192
#define WIN 768
#include "kt_math.inc"

#ifdef KT_BIG
typedef uint32_t kt_off;
#define KT_NO_SCALE 0xFFFFFFFFu
#else
typedef uint16_t kt_off;
#define KT_NO_SCALE 0xFFFFu
#endif
typedef struct { uint32_t w; kt_off s, b; float ss, bs; uint16_t in, out; uint8_t bits; } kt_lin;
typedef struct { kt_off t; float dss, gs, bs, rs; uint8_t k, d, u; } kt_pass;
typedef struct { const kt_lin *up, *dn; const kt_pass *p; kt_off g; float gs; uint8_t n, pad; } kt_stack;
#include KT_WEIGHTS

#ifndef KT_EMB_BITS
#define KT_EMB_BITS 3
#endif
#ifndef KT_F
#define KT_F 8
#endif
#define KW (KT_F + 1)
#define P16(n) (((n) + 15) & ~15)
#define MX(a, b) ((a) > (b) ? (a) : (b))
#define KT_NC (KT_RH + KT_RN + KT_RP)
#define NF (KT_DA + 2 + KT_NW)
#define EMAX P16(MX(KT_EP, MX(KT_EA, KT_ED)))
#define DMAX P16(MX(KT_DP + 4, MX(NF, KT_DD)))
#define PASS_MAX_K 7
#define PASS_MAX_D P16(MX(KT_DP, MX(KT_DA, KT_DD)))

#if KT_F >= 48
#define LR_SZ 256
#else
#define LR_SZ 64
#endif
#if KT_F >= 120
#define HZ_SZ 512
#else
#define HZ_SZ 256
#endif

/* Parametric buffer sizing (works for EN tiny, ZH tiny_3bit, ZH s_q3) */
#ifdef KT_BIG
#define KT_META_CAP 262144
#define KT_WBUF_CAP (8192 * 1024)
#define KT_WMAP_CAP 64
#define KT_DW_MAX_PASSES 24
#define KT_WS_CAP 1024
#else
#define KT_META_CAP 32768
#define KT_WBUF_CAP (600 * 1024)
#define KT_WMAP_CAP 24
#define KT_DW_MAX_PASSES 16
#define KT_WS_CAP 704
#endif

#ifdef OPT_PREUNPACK
static uint8_t kt_ram[KT_META_CAP] __attribute__((aligned(16)));
static int8_t  kt_wbuf[KT_WBUF_CAP] __attribute__((aligned(16)));
#ifdef OPT_CACHE_SB
#ifdef KT_BIG
#define KT_SB_CAP 40000
#else
#define KT_SB_CAP 6000
#endif
static float g_ws_pool[KT_SB_CAP] __attribute__((aligned(16)));
static float g_bs_pool[KT_SB_CAP] __attribute__((aligned(16)));
static uint32_t g_sb_used = 0;
#endif
typedef struct { uint32_t orig_at; uint32_t off; uint32_t sb_off; uint16_t out, st; uint8_t bits; } kt_wmap;
static kt_wmap g_wmap[KT_WMAP_CAP];
static int g_nwmap = 0;

static inline const kt_wmap *find_wmap(uint32_t at) {
    for (int i = 0; i < g_nwmap; i++) {
        if (g_wmap[i].orig_at == at) return &g_wmap[i];
    }
    return &g_wmap[0];
}
static inline const int8_t *find_w(uint32_t at) {
    return kt_wbuf + find_wmap(at)->off;
}
#else
static uint8_t kt_ram[KT_RAM + 32] __attribute__((aligned(16)));
#endif

#if defined(OPT_DWCONV_T) || defined(OPT_NEON_EXACT_DSP)
#ifdef OPT_NEON_EXACT_DSP
typedef struct {
    kt_off t_key;
    uint16_t D;
    uint8_t k;
    float wt[PASS_MAX_K * PASS_MAX_D] __attribute__((aligned(16)));
    float ts[PASS_MAX_D] __attribute__((aligned(16)));
    float gs[PASS_MAX_D] __attribute__((aligned(16)));
    float bs[PASS_MAX_D] __attribute__((aligned(16)));
    float rs[PASS_MAX_D] __attribute__((aligned(16)));
} kt_pass_cache;
static kt_pass_cache g_pcache[KT_DW_MAX_PASSES];
static int g_npcache = 0;
static inline const kt_pass_cache *find_pcache(kt_off t) {
    for (int i = 0; i < g_npcache; i++) if (g_pcache[i].t_key == t) return &g_pcache[i];
    return &g_pcache[0];
}
#else
#define KT_DW_CAP (KT_DW_MAX_PASSES * PASS_MAX_K * PASS_MAX_D)
static int8_t g_dw_t[KT_DW_CAP] __attribute__((aligned(16)));
typedef struct { kt_off t; uint32_t off; } kt_dwmap;
static kt_dwmap g_dwmap[KT_DW_MAX_PASSES];
static int g_ndwmap = 0;
static inline const int8_t *find_dw_t(kt_off t) {
    for (int i = 0; i < g_ndwmap; i++) if (g_dwmap[i].t == t) return g_dw_t + g_dwmap[i].off;
    return g_dw_t;
}
#endif
#endif

static struct { const uint8_t *p; uint32_t r, c; } Z;
static int zsym(int bits, uint16_t *t) {
    int n = 1;
    for (int i = 0; i < bits; i++) {
        uint16_t *q = t + 2 * n; const uint32_t x = (Z.r >> 16) * (((uint32_t)q[0] + q[1]) >> 1);
        if (Z.c < x) { Z.r = x; n *= 2; q[0] += (65535 - q[0]) >> 5; q[1] += (65535 - q[1]) >> 7; }
        else { Z.c -= x; Z.r -= x; n = 2 * n + 1; q[0] -= q[0] >> 5; q[1] -= q[1] >> 7; }
        while (Z.r < 1u << 24) { Z.r <<= 8; Z.c = Z.c << 8 | *Z.p++; }
    }
    return n - (1 << bits);
}

#ifdef OPT_PREUNPACK
static int is_w_seg(const kt_seg *s) {
    if (s->bits == 3 || s->bits == 4) return 1;
    if (s->at == kt_dur.w || s->at == kt_pit.w || s->at == kt_emb_w) return 1;
    return 0;
}

static void unpack_all(void) {
    uint16_t *t = (uint16_t *)(void *)g_fr;
    Z.p = kt_z; Z.r = 0xFFFFFFFFu; Z.c = 0; for (int i = 0; i < 4; i++) Z.c = Z.c << 8 | *Z.p++;
    memset(kt_ram, 0, sizeof kt_ram);
    memset(kt_wbuf, 0, sizeof kt_wbuf);
    g_nwmap = 0;
    uint32_t woff = 0;
    for (const kt_seg *s = kt_segs; s->bits; s++) {
        if (s->fresh) for (int i = 0; i < 1024; i++) t[i] = 32768;
        const int st = P16(s->in);
        if (is_w_seg(s)) {
            woff = (woff + 15u) & ~15u;
            const int is_emb = (s->at == kt_emb_w); (void)is_emb;
            const uint32_t need =
#ifdef OPT_I8MM
                is_emb ? (uint32_t)(s->out * st) : (uint32_t)(((s->out + 1) >> 1) * 2 * st);
#else
                (uint32_t)(s->out * st);
#endif
            if (woff + need > KT_WBUF_CAP || g_nwmap >= KT_WMAP_CAP) {
                KT_FATAL("FATAL: KT_WBUF_CAP overflow (%u + %u > %u, nwmap=%d)\n", woff, need, (unsigned)KT_WBUF_CAP, g_nwmap);
            }
            int8_t *dst = kt_wbuf + woff;
            g_wmap[g_nwmap].orig_at = s->at;
            g_wmap[g_nwmap].off = woff;
            g_wmap[g_nwmap].out = s->out;
            g_wmap[g_nwmap].st = (uint16_t)st;
            g_wmap[g_nwmap].bits = s->bits;
            g_nwmap++;
            const int bias = 1 << (s->bits - 1);
#ifdef OPT_I8MM
            if (!is_emb) {
                for (int r = 0; r < s->out; r++) {
                    const int rp = r >> 1, rl = r & 1;
                    for (int i = 0; i < st; i++) {
                        int v = 0;
                        if (i < s->in) v = zsym(s->bits, t) - bias;
                        else if (s->bits <= 4) v = 0;
                        else continue;
                        const int kb = i >> 3, ki = i & 7;
                        dst[(rp * (st >> 3) + kb) * 16 + rl * 8 + ki] = (int8_t)v;
                    }
                }
                woff += need;
            } else {
                for (int r = 0; r < s->out; r++) for (int i = 0; i < st; i++) {
                    if (s->bits > 4 && i >= s->in) { dst[r * st + i] = 0; continue; }
                    const int v = i < s->in ? zsym(s->bits, t) - bias : 0;
                    dst[r * st + i] = (int8_t)v;
                }
                woff += need;
            }
#else
            for (int r = 0; r < s->out; r++) for (int i = 0; i < st; i++) {
                if (s->bits > 4 && i >= s->in) { dst[r * st + i] = 0; continue; }
                const int v = i < s->in ? zsym(s->bits, t) - bias : 0;
                dst[r * st + i] = (int8_t)v;
            }
            woff += need;
#endif
        } else {
            if (s->at + (uint32_t)(s->out * s->in) > KT_META_CAP) {
                KT_FATAL("FATAL: KT_META_CAP overflow at=%u\n", s->at);
            }
            uint8_t *o = kt_ram + s->at;
            const int bias = 1 << (s->bits - 1);
            for (int r = 0; r < s->out; r++) for (int i = 0; i < st; i++) {
                if (s->bits > 4 && i >= s->in) break;
                const int v = i < s->in ? zsym(s->bits, t) : bias;
                o[r * s->in + i] = (uint8_t)(v - bias);
            }
        }
    }
}
#else
static void unpack_all(void) {
    uint16_t *t = (uint16_t *)(void *)g_fr;
    Z.p = kt_z; Z.r = 0xFFFFFFFFu; Z.c = 0; for (int i = 0; i < 4; i++) Z.c = Z.c << 8 | *Z.p++;
    memset(kt_ram, 0, sizeof kt_ram);
    for (const kt_seg *s = kt_segs; s->bits; s++) {
        uint8_t *o = kt_ram + s->at; if (s->fresh) for (int i = 0; i < 1024; i++) t[i] = 32768;
        const int st = P16(s->in);
        for (int r = 0; r < s->out; r++) for (int i = 0; i < st; i++) {
            if (s->bits > 4 && i >= s->in) break;
            const int v = i < s->in ? zsym(s->bits, t) : 1 << (s->bits - 1);
            if (s->bits == 3) { const int k = r * st + i, a = k & 15, g = k >> 4 & 7; uint8_t *b = o + (k >> 7) * 48; b[(g >> 2) * 16 + a] |= (uint8_t)((v & 3) << (2 * (g & 3))); b[32 + a] |= (uint8_t)((v >> 2) << g); }
            else if (s->bits == 4) { const int k = r * st + i; o[(k >> 5) * 16 + (k & 15)] |= (uint8_t)(v << (k >> 2 & 4)); }
            else if (s->bits == 8) o[r * st + i] = (uint8_t)(v - 128);
            else o[r * s->in + i] = (uint8_t)(v - (1 << (s->bits - 1)));
        }
    }
}
#endif

/* ---- matrix scratch */
typedef struct {
    int8_t xq[KW * EMAX] __attribute__((aligned(16)));
    int8_t row[8 * EMAX + 128] __attribute__((aligned(16)));
    float sx[KW] __attribute__((aligned(16)));
} kt_wk __attribute__((aligned(16)));
static kt_wk g_wk;
#define g_wk2 g_wk

#if defined(OPT_FAST_UNPACK) && !defined(OPT_PREUNPACK)
static void planes(const uint8_t * __restrict b, int8_t * __restrict o, int n) {
    for (; n--; b += 48, o += 128) {
        const uint8_t * __restrict lo0 = b, * __restrict lo1 = b + 16, * __restrict hi = b + 32;
        for (int a = 0; a < 16; a++) {
            const uint32_t l0 = lo0[a], l1 = lo1[a], h = hi[a];
            o[  0 + a] = (int8_t)(((l0      & 3u) | ((h      & 1u) << 2)) - 4);
            o[ 16 + a] = (int8_t)((((l0>>2) & 3u) | (((h>>1) & 1u) << 2)) - 4);
            o[ 32 + a] = (int8_t)((((l0>>4) & 3u) | (((h>>2) & 1u) << 2)) - 4);
            o[ 48 + a] = (int8_t)((((l0>>6) & 3u) | (((h>>3) & 1u) << 2)) - 4);
            o[ 64 + a] = (int8_t)(((l1      & 3u) | (((h>>4) & 1u) << 2)) - 4);
            o[ 80 + a] = (int8_t)((((l1>>2) & 3u) | (((h>>5) & 1u) << 2)) - 4);
            o[ 96 + a] = (int8_t)((((l1>>4) & 3u) | (((h>>6) & 1u) << 2)) - 4);
            o[112 + a] = (int8_t)((((l1>>6) & 3u) | (((h>>7) & 1u) << 2)) - 4);
        }
    }
}
static void nibbles(const uint8_t * __restrict b, int8_t * __restrict o, int n) {
    for (; n--; b += 16, o += 32) {
        for (int a = 0; a < 16; a++) {
            const uint32_t v = b[a];
            o[     a] = (int8_t)((v & 15u) - 8);
            o[16 + a] = (int8_t)((v >> 4) - 8);
        }
    }
}
#elif !defined(OPT_PREUNPACK)
static void planes(const uint8_t *b, int8_t *o, int n) { for (; n--; b += 48) for (int g = 0; g < 8; g++) for (int a = 0; a < 16; a++) *o++ = (int8_t)(((b[(g >> 2) * 16 + a] >> (2 * (g & 3)) & 3) | (b[32 + a] >> g & 1) << 2) - 4); }
static void nibbles(const uint8_t *b, int8_t *o, int n) { for (; n--; b += 16) for (int g = 0; g < 8; g += 4) for (int a = 0; a < 16; a++) *o++ = (int8_t)((b[a] >> g & 15) - 8); }
#endif

#if !defined(OPT_PREUNPACK) || (!defined(OPT_I8MM) && !defined(OPT_SDOT) && !defined(OPT_WASM_SIMD))
static inline int32_t dot8(const int8_t *w, const int8_t *x, int c) {
    int32_t a = 0; for (int i = 0; i < 16 * c; i++) a += (int32_t)w[i] * x[i]; return a;
}
#endif

static inline float scale(uint32_t at, int i) {
#ifdef OPT_SCALE_LUT
    return g_scale_lut[kt_ram[at + i]];
#else
    return f_exp((float)(kt_ram[at + i] ^ 128) * -0.0288811325f);
#endif
}

static void quant(kt_wk *K, const float * __restrict X, int J, int n, int xs) {
    const int st = P16(n);
#if defined(OPT_NEON_EXACT_DSP)
    const float32x4_t vmagic = vdupq_n_f32(12582912.0f);
    for (int j = 0; j < J; j++) {
        const float * __restrict x = X + j * xs;
        int8_t * __restrict q = K->xq + j * st;
        float32x4_t vm = vdupq_n_f32(1e-20f);
        int i = 0;
        for (; i + 4 <= n; i += 4) vm = vmaxq_f32(vm, vabsq_f32(vld1q_f32(x + i)));
        float m = vmaxvq_f32(vm);
        for (; i < n; i++) { const float a = f_abs(x[i]); if (a > m) m = a; }
        const float inv = 127.0f * f_recip(m);
        const float32x4_t vinv = vdupq_n_f32(inv);
        for (i = 0; i + 16 <= n; i += 16) {
            /* Exact IEEE-754 match to (int8_t)union{float f; int32_t i}(x*inv + 12582912.0f) */
            int32x4_t a0 = vreinterpretq_s32_f32(vaddq_f32(vmulq_f32(vld1q_f32(x + i +  0), vinv), vmagic));
            int32x4_t a1 = vreinterpretq_s32_f32(vaddq_f32(vmulq_f32(vld1q_f32(x + i +  4), vinv), vmagic));
            int32x4_t a2 = vreinterpretq_s32_f32(vaddq_f32(vmulq_f32(vld1q_f32(x + i +  8), vinv), vmagic));
            int32x4_t a3 = vreinterpretq_s32_f32(vaddq_f32(vmulq_f32(vld1q_f32(x + i + 12), vinv), vmagic));
            int16x8_t h0 = vuzp1q_s16(vreinterpretq_s16_s32(a0), vreinterpretq_s16_s32(a1));
            int16x8_t h1 = vuzp1q_s16(vreinterpretq_s16_s32(a2), vreinterpretq_s16_s32(a3));
            vst1q_s8(q + i, vuzp1q_s8(vreinterpretq_s8_s16(h0), vreinterpretq_s8_s16(h1)));
        }
        for (; i < n; i++) {
            union { float f; int32_t i; } v;
            v.f = x[i] * inv + 12582912.0f;
            q[i] = (int8_t)v.i;
        }
        for (; i < st; i++) q[i] = 0;
        K->sx[j] = m * (1.0f / 127.0f);
    }
#elif defined(OPT_LIN_BLOCK) || defined(OPT_SDOT) || defined(OPT_I8MM) || defined(OPT_WASM_SIMD)
    for (int j = 0; j < J; j++) {
        const float * __restrict x = X + j * xs;
        int8_t * __restrict q = K->xq + j * st;
        float m = 1e-20f;
        for (int i = 0; i < n; i++) {
            const float a = x[i] < 0.0f ? -x[i] : x[i];
            m = a > m ? a : m;
        }
        const float inv = 127.0f * f_recip(m);
        for (int i = 0; i < n; i++) {
            union { float f; int32_t i; } v;
            v.f = x[i] * inv + 12582912.0f;
            q[i] = (int8_t)v.i;
        }
        for (int i = n; i < st; i++) q[i] = 0;
        K->sx[j] = m * (1.0f / 127.0f);
    }
#else
    for (int j = 0; j < J; j++) {
        const float *x = X + j * xs; int8_t *q = K->xq + j * st; float m = 1e-20f; int i = 0;
        for (i = 0; i < n; i++) { const float a = f_abs(x[i]); if (a > m) m = a; }
        const float inv = 127.0f * f_recip(m);
        for (i = 0; i < n; i++) { union { float f; int32_t i; } v; v.f = x[i] * inv + 12582912.0f; q[i] = (int8_t)v.i; }
        for (; i < st; i++) q[i] = 0;
        K->sx[j] = m * (1.0f / 127.0f);
    }
#endif
}

#ifdef OPT_I8MM
static int8_t g_xq_pk[KW * EMAX] __attribute__((aligned(16)));
static void pack_xq_i8mm(kt_wk *K, int J, int st) {
    const int k8 = st >> 3;
    const int jp_tot = (J + 1) >> 1;
    for (int jp = 0; jp < jp_tot; jp++) {
        const int j0 = jp * 2;
        const int8_t * __restrict x0 = K->xq + j0 * st;
        const int8_t * __restrict x1 = (j0 + 1 < J) ? (x0 + st) : NULL;
        int8_t * __restrict dst = g_xq_pk + jp * st * 2;
        if (x1) {
            for (int kb = 0; kb < k8; kb += 2) {
                /* Pack 16 bytes at a time using zip1/zip2 on 64-bit lanes */
                int8x16_t v0 = vld1q_s8(x0 + kb * 8);
                int8x16_t v1 = vld1q_s8(x1 + kb * 8);
                int64x2_t d0 = vzip1q_s64(vreinterpretq_s64_s8(v0), vreinterpretq_s64_s8(v1));
                int64x2_t d1 = vzip2q_s64(vreinterpretq_s64_s8(v0), vreinterpretq_s64_s8(v1));
                vst1q_s8(dst + kb * 16,      vreinterpretq_s8_s64(d0));
                vst1q_s8(dst + kb * 16 + 16, vreinterpretq_s8_s64(d1));
            }
        } else {
            int8x8_t vz = vdup_n_s8(0);
            for (int kb = 0; kb < k8; kb++) {
                vst1_s8(dst + kb * 16,     vld1_s8(x0 + kb * 8));
                vst1_s8(dst + kb * 16 + 8, vz);
            }
        }
    }
}
#endif

static void lin(kt_wk *K, const kt_lin *l, const float *X, int J, int xs, float *Y, int ys) {
    const int st = P16(l->in);
    quant(K, X, J, l->in, xs);
#ifdef OPT_PREUNPACK
    const int8_t * __restrict W = find_w(l->w);
    const int has_s = (l->s != KT_NO_SCALE); (void)has_s;
    const int has_b = (l->bs != 0.0f); (void)has_b;
    const int8_t * __restrict bp = has_b ? (const int8_t *)kt_ram + l->b : NULL; (void)bp;
    const float ss = l->ss, bs = l->bs; (void)ss; (void)bs;
#if defined(OPT_I8MM)
    pack_xq_i8mm(K, J, st);
    const int k8 = st >> 3;
    const int out = l->out;
#ifdef OPT_CACHE_SB
    const uint32_t sboff = find_wmap(l->w)->sb_off;
    const float *ws_arr = g_ws_pool + sboff;
    const float *bs_arr = g_bs_pool + sboff;
#else
    float ws_arr[KT_WS_CAP] __attribute__((aligned(16)));
    float bs_arr[KT_WS_CAP] __attribute__((aligned(16)));
    for (int o = 0; o < out; o++) {
        ws_arr[o] = has_s ? scale(l->s, o) * ss : ss;
        bs_arr[o] = has_b ? (float)bp[o] * bs : 0.0f;
    }
#endif
    /* 8 output rows (4 pairs) x 8 batch rows (4 pairs) = 16 SMMLA accumulators (0.5 loads/smmla!) */
    int o = 0;
    for (; o + 7 < out; o += 8) {
        const int8_t * __restrict w0 = W + ((o >> 1) + 0) * k8 * 16;
        const int8_t * __restrict w1 = W + ((o >> 1) + 1) * k8 * 16;
        const int8_t * __restrict w2 = W + ((o >> 1) + 2) * k8 * 16;
        const int8_t * __restrict w3 = W + ((o >> 1) + 3) * k8 * 16;
        const float32x4_t vs0 = vld1q_f32(ws_arr + o),     vs1 = vld1q_f32(ws_arr + o + 4);
        const float32x4_t vb0 = vld1q_f32(bs_arr + o),     vb1 = vld1q_f32(bs_arr + o + 4);
        int j = 0;
        for (; j + 7 < J; j += 8) {
            const int8_t * __restrict x0 = g_xq_pk + ((j >> 1) + 0) * k8 * 16;
            const int8_t * __restrict x1 = g_xq_pk + ((j >> 1) + 1) * k8 * 16;
            const int8_t * __restrict x2 = g_xq_pk + ((j >> 1) + 2) * k8 * 16;
            const int8_t * __restrict x3 = g_xq_pk + ((j >> 1) + 3) * k8 * 16;
            int32x4_t c00 = vdupq_n_s32(0), c01 = vdupq_n_s32(0), c02 = vdupq_n_s32(0), c03 = vdupq_n_s32(0);
            int32x4_t c10 = vdupq_n_s32(0), c11 = vdupq_n_s32(0), c12 = vdupq_n_s32(0), c13 = vdupq_n_s32(0);
            int32x4_t c20 = vdupq_n_s32(0), c21 = vdupq_n_s32(0), c22 = vdupq_n_s32(0), c23 = vdupq_n_s32(0);
            int32x4_t c30 = vdupq_n_s32(0), c31 = vdupq_n_s32(0), c32 = vdupq_n_s32(0), c33 = vdupq_n_s32(0);
            for (int kb = 0; kb < k8; kb++) {
                const int off = kb * 16;
                int8x16_t wv0 = vld1q_s8(w0 + off), wv1 = vld1q_s8(w1 + off), wv2 = vld1q_s8(w2 + off), wv3 = vld1q_s8(w3 + off);
                int8x16_t xv0 = vld1q_s8(x0 + off), xv1 = vld1q_s8(x1 + off), xv2 = vld1q_s8(x2 + off), xv3 = vld1q_s8(x3 + off);
                c00 = vmmlaq_s32(c00, wv0, xv0); c01 = vmmlaq_s32(c01, wv0, xv1); c02 = vmmlaq_s32(c02, wv0, xv2); c03 = vmmlaq_s32(c03, wv0, xv3);
                c10 = vmmlaq_s32(c10, wv1, xv0); c11 = vmmlaq_s32(c11, wv1, xv1); c12 = vmmlaq_s32(c12, wv1, xv2); c13 = vmmlaq_s32(c13, wv1, xv3);
                c20 = vmmlaq_s32(c20, wv2, xv0); c21 = vmmlaq_s32(c21, wv2, xv1); c22 = vmmlaq_s32(c22, wv2, xv2); c23 = vmmlaq_s32(c23, wv2, xv3);
                c30 = vmmlaq_s32(c30, wv3, xv0); c31 = vmmlaq_s32(c31, wv3, xv1); c32 = vmmlaq_s32(c32, wv3, xv2); c33 = vmmlaq_s32(c33, wv3, xv3);
            }
            /* Unzip 2x2 tiles into contiguous output-major 4-element rows (bit-exact under -ffp-contract=off) */
            #define ST8_PAIR(JP, C0, C1, C2, C3) do { \
                const int jj0 = j + (JP) * 2, jj1 = jj0 + 1; \
                const float32x4_t sx0 = vdupq_n_f32(K->sx[jj0]), sx1 = vdupq_n_f32(K->sx[jj1]); \
                int32x4_t r0a = vuzp1q_s32(C0, C1), r0b = vuzp2q_s32(C0, C1); \
                int32x4_t r1a = vuzp1q_s32(C2, C3), r1b = vuzp2q_s32(C2, C3); \
                vst1q_f32(Y + jj0*ys + o + 0, vaddq_f32(vmulq_f32(vcvtq_f32_s32(r0a), vmulq_f32(sx0, vs0)), vb0)); \
                vst1q_f32(Y + jj0*ys + o + 4, vaddq_f32(vmulq_f32(vcvtq_f32_s32(r1a), vmulq_f32(sx0, vs1)), vb1)); \
                vst1q_f32(Y + jj1*ys + o + 0, vaddq_f32(vmulq_f32(vcvtq_f32_s32(r0b), vmulq_f32(sx1, vs0)), vb0)); \
                vst1q_f32(Y + jj1*ys + o + 4, vaddq_f32(vmulq_f32(vcvtq_f32_s32(r1b), vmulq_f32(sx1, vs1)), vb1)); \
            } while (0)
            ST8_PAIR(0, c00, c10, c20, c30);
            ST8_PAIR(1, c01, c11, c21, c31);
            ST8_PAIR(2, c02, c12, c22, c32);
            ST8_PAIR(3, c03, c13, c23, c33);
            #undef ST8_PAIR
        }
        for (; j + 3 < J; j += 4) {
            const int8_t * __restrict x0 = g_xq_pk + ((j >> 1) + 0) * k8 * 16;
            const int8_t * __restrict x1 = g_xq_pk + ((j >> 1) + 1) * k8 * 16;
            int32x4_t c00 = vdupq_n_s32(0), c01 = vdupq_n_s32(0);
            int32x4_t c10 = vdupq_n_s32(0), c11 = vdupq_n_s32(0);
            int32x4_t c20 = vdupq_n_s32(0), c21 = vdupq_n_s32(0);
            int32x4_t c30 = vdupq_n_s32(0), c31 = vdupq_n_s32(0);
            for (int kb = 0; kb < k8; kb++) {
                const int off = kb * 16;
                int8x16_t xv0 = vld1q_s8(x0 + off), xv1 = vld1q_s8(x1 + off);
                int8x16_t wv0 = vld1q_s8(w0 + off), wv1 = vld1q_s8(w1 + off), wv2 = vld1q_s8(w2 + off), wv3 = vld1q_s8(w3 + off);
                c00 = vmmlaq_s32(c00, wv0, xv0); c01 = vmmlaq_s32(c01, wv0, xv1);
                c10 = vmmlaq_s32(c10, wv1, xv0); c11 = vmmlaq_s32(c11, wv1, xv1);
                c20 = vmmlaq_s32(c20, wv2, xv0); c21 = vmmlaq_s32(c21, wv2, xv1);
                c30 = vmmlaq_s32(c30, wv3, xv0); c31 = vmmlaq_s32(c31, wv3, xv1);
            }
            #define ST4_PAIR(JP, C0, C1, C2, C3) do { \
                const int jj0 = j + (JP) * 2, jj1 = jj0 + 1; \
                const float32x4_t sx0 = vdupq_n_f32(K->sx[jj0]), sx1 = vdupq_n_f32(K->sx[jj1]); \
                int32x4_t r0a = vuzp1q_s32(C0, C1), r0b = vuzp2q_s32(C0, C1); \
                int32x4_t r1a = vuzp1q_s32(C2, C3), r1b = vuzp2q_s32(C2, C3); \
                vst1q_f32(Y + jj0*ys + o + 0, vaddq_f32(vmulq_f32(vcvtq_f32_s32(r0a), vmulq_f32(sx0, vs0)), vb0)); \
                vst1q_f32(Y + jj0*ys + o + 4, vaddq_f32(vmulq_f32(vcvtq_f32_s32(r1a), vmulq_f32(sx0, vs1)), vb1)); \
                vst1q_f32(Y + jj1*ys + o + 0, vaddq_f32(vmulq_f32(vcvtq_f32_s32(r0b), vmulq_f32(sx1, vs0)), vb0)); \
                vst1q_f32(Y + jj1*ys + o + 4, vaddq_f32(vmulq_f32(vcvtq_f32_s32(r1b), vmulq_f32(sx1, vs1)), vb1)); \
            } while (0)
            ST4_PAIR(0, c00, c10, c20, c30);
            ST4_PAIR(1, c01, c11, c21, c31);
            #undef ST4_PAIR
        }
        for (; j < J; j += 2) {
            const int8_t * __restrict x0 = g_xq_pk + (j >> 1) * k8 * 16;
            int32x4_t c0 = vdupq_n_s32(0), c1 = vdupq_n_s32(0), c2 = vdupq_n_s32(0), c3 = vdupq_n_s32(0);
            for (int kb = 0; kb < k8; kb++) {
                const int off = kb * 16;
                int8x16_t xv = vld1q_s8(x0 + off);
                c0 = vmmlaq_s32(c0, vld1q_s8(w0 + off), xv);
                c1 = vmmlaq_s32(c1, vld1q_s8(w1 + off), xv);
                c2 = vmmlaq_s32(c2, vld1q_s8(w2 + off), xv);
                c3 = vmmlaq_s32(c3, vld1q_s8(w3 + off), xv);
            }
            const float32x4_t sx0 = vdupq_n_f32(K->sx[j]);
            int32x4_t r0a = vuzp1q_s32(c0, c1), r1a = vuzp1q_s32(c2, c3);
            vst1q_f32(Y + j*ys + o + 0, vaddq_f32(vmulq_f32(vcvtq_f32_s32(r0a), vmulq_f32(sx0, vs0)), vb0));
            vst1q_f32(Y + j*ys + o + 4, vaddq_f32(vmulq_f32(vcvtq_f32_s32(r1a), vmulq_f32(sx0, vs1)), vb1));
            if (j + 1 < J) {
                const float32x4_t sx1 = vdupq_n_f32(K->sx[j + 1]);
                int32x4_t r0b = vuzp2q_s32(c0, c1), r1b = vuzp2q_s32(c2, c3);
                vst1q_f32(Y + (j+1)*ys + o + 0, vaddq_f32(vmulq_f32(vcvtq_f32_s32(r0b), vmulq_f32(sx1, vs0)), vb0));
                vst1q_f32(Y + (j+1)*ys + o + 4, vaddq_f32(vmulq_f32(vcvtq_f32_s32(r1b), vmulq_f32(sx1, vs1)), vb1));
            }
        }
    }
    for (; o < out; o += 2) {
        const int8_t * __restrict w0 = W + (o >> 1) * k8 * 16;
        const float s0 = ws_arr[o], b0 = bs_arr[o];
        const float s1 = (o + 1 < out) ? ws_arr[o + 1] : 0.0f;
        const float b1 = (o + 1 < out) ? bs_arr[o + 1] : 0.0f;
        for (int j = 0; j < J; j += 2) {
            const int8_t * __restrict x0 = g_xq_pk + (j >> 1) * k8 * 16;
            int32x4_t c0 = vdupq_n_s32(0);
            for (int kb = 0; kb < k8; kb++) c0 = vmmlaq_s32(c0, vld1q_s8(w0 + kb * 16), vld1q_s8(x0 + kb * 16));
            int32_t tmp[4]; vst1q_s32(tmp, c0);
            Y[(j+0)*ys + o] = (float)tmp[0] * (K->sx[j+0] * s0) + b0;
            if (j + 1 < J) Y[(j+1)*ys + o] = (float)tmp[1] * (K->sx[j+1] * s0) + b0;
            if (o + 1 < out) {
                Y[(j+0)*ys + o + 1] = (float)tmp[2] * (K->sx[j+0] * s1) + b1;
                if (j + 1 < J) Y[(j+1)*ys + o + 1] = (float)tmp[3] * (K->sx[j+1] * s1) + b1;
            }
        }
    }
#elif defined(OPT_SDOT)
    const int out = l->out;
    int o = 0;
    for (; o + 3 < out; o += 4) {
        const int8_t * __restrict w0 = W + (o + 0) * st;
        const int8_t * __restrict w1 = W + (o + 1) * st;
        const int8_t * __restrict w2 = W + (o + 2) * st;
        const int8_t * __restrict w3 = W + (o + 3) * st;
        const float s0 = has_s ? scale(l->s, o + 0) * ss : ss;
        const float s1 = has_s ? scale(l->s, o + 1) * ss : ss;
        const float s2 = has_s ? scale(l->s, o + 2) * ss : ss;
        const float s3 = has_s ? scale(l->s, o + 3) * ss : ss;
        const float b0 = has_b ? (float)bp[o + 0] * bs : 0.0f;
        const float b1 = has_b ? (float)bp[o + 1] * bs : 0.0f;
        const float b2 = has_b ? (float)bp[o + 2] * bs : 0.0f;
        const float b3 = has_b ? (float)bp[o + 3] * bs : 0.0f;
        const float32x4_t vs = {s0, s1, s2, s3};
        const float32x4_t vb = {b0, b1, b2, b3};
        int j = 0;
        for (; j + 3 < J; j += 4) {
            const int8_t * __restrict x0 = K->xq + (j + 0) * st;
            const int8_t * __restrict x1 = K->xq + (j + 1) * st;
            const int8_t * __restrict x2 = K->xq + (j + 2) * st;
            const int8_t * __restrict x3 = K->xq + (j + 3) * st;
            int32x4_t a00 = vdupq_n_s32(0), a01 = vdupq_n_s32(0), a02 = vdupq_n_s32(0), a03 = vdupq_n_s32(0);
            int32x4_t a10 = vdupq_n_s32(0), a11 = vdupq_n_s32(0), a12 = vdupq_n_s32(0), a13 = vdupq_n_s32(0);
            int32x4_t a20 = vdupq_n_s32(0), a21 = vdupq_n_s32(0), a22 = vdupq_n_s32(0), a23 = vdupq_n_s32(0);
            int32x4_t a30 = vdupq_n_s32(0), a31 = vdupq_n_s32(0), a32 = vdupq_n_s32(0), a33 = vdupq_n_s32(0);
            for (int k = 0; k < st; k += 16) {
                int8x16_t wv0 = vld1q_s8(w0 + k), wv1 = vld1q_s8(w1 + k), wv2 = vld1q_s8(w2 + k), wv3 = vld1q_s8(w3 + k);
                int8x16_t xv0 = vld1q_s8(x0 + k), xv1 = vld1q_s8(x1 + k), xv2 = vld1q_s8(x2 + k), xv3 = vld1q_s8(x3 + k);
                a00 = vdotq_s32(a00, wv0, xv0); a01 = vdotq_s32(a01, wv0, xv1); a02 = vdotq_s32(a02, wv0, xv2); a03 = vdotq_s32(a03, wv0, xv3);
                a10 = vdotq_s32(a10, wv1, xv0); a11 = vdotq_s32(a11, wv1, xv1); a12 = vdotq_s32(a12, wv1, xv2); a13 = vdotq_s32(a13, wv1, xv3);
                a20 = vdotq_s32(a20, wv2, xv0); a21 = vdotq_s32(a21, wv2, xv1); a22 = vdotq_s32(a22, wv2, xv2); a23 = vdotq_s32(a23, wv2, xv3);
                a30 = vdotq_s32(a30, wv3, xv0); a31 = vdotq_s32(a31, wv3, xv1); a32 = vdotq_s32(a32, wv3, xv2); a33 = vdotq_s32(a33, wv3, xv3);
            }
            #define ST_R4(JJ, A0, A1, A2, A3) do { \
                int32x4_t p01 = vpaddq_s32(A0, A1), p23 = vpaddq_s32(A2, A3); \
                int32x4_t s4 = vpaddq_s32(p01, p23); \
                float32x4_t vsx = vdupq_n_f32(K->sx[j + (JJ)]); \
                vst1q_f32(Y + (j + (JJ)) * ys + o, vaddq_f32(vmulq_f32(vcvtq_f32_s32(s4), vmulq_f32(vsx, vs)), vb)); \
            } while (0)
            ST_R4(0, a00, a10, a20, a30);
            ST_R4(1, a01, a11, a21, a31);
            ST_R4(2, a02, a12, a22, a32);
            ST_R4(3, a03, a13, a23, a33);
            #undef ST_R4
        }
        for (; j < J; j++) {
            const int8_t * __restrict x0 = K->xq + j * st;
            int32x4_t a0 = vdupq_n_s32(0), a1 = vdupq_n_s32(0), a2 = vdupq_n_s32(0), a3 = vdupq_n_s32(0);
            for (int k = 0; k < st; k += 16) {
                int8x16_t xv = vld1q_s8(x0 + k);
                a0 = vdotq_s32(a0, vld1q_s8(w0 + k), xv);
                a1 = vdotq_s32(a1, vld1q_s8(w1 + k), xv);
                a2 = vdotq_s32(a2, vld1q_s8(w2 + k), xv);
                a3 = vdotq_s32(a3, vld1q_s8(w3 + k), xv);
            }
            int32x4_t p01 = vpaddq_s32(a0, a1), p23 = vpaddq_s32(a2, a3);
            int32x4_t s4 = vpaddq_s32(p01, p23);
            vst1q_f32(Y + j * ys + o, vaddq_f32(vmulq_f32(vcvtq_f32_s32(s4), vmulq_f32(vdupq_n_f32(K->sx[j]), vs)), vb));
        }
    }
    for (; o < out; o++) {
        const int8_t * __restrict w0 = W + o * st;
        const float s0 = has_s ? scale(l->s, o) * ss : ss;
        const float b0 = has_b ? (float)bp[o] * bs : 0.0f;
        for (int j = 0; j < J; j++) {
            const int8_t * __restrict x0 = K->xq + j * st;
            int32x4_t a0 = vdupq_n_s32(0);
            for (int k = 0; k < st; k += 16) a0 = vdotq_s32(a0, vld1q_s8(w0 + k), vld1q_s8(x0 + k));
            Y[j * ys + o] = (float)vaddvq_s32(a0) * (K->sx[j] * s0) + b0;
        }
    }
#elif defined(OPT_WASM_SIMD)
    const int out = l->out;
#ifdef OPT_CACHE_SB
    const uint32_t sboff = find_wmap(l->w)->sb_off;
    const float *ws_arr = g_ws_pool + sboff;
    const float *bs_arr = g_bs_pool + sboff;
#endif
    int o = 0;
    for (; o + 3 < out; o += 4) {
        const int8_t * __restrict w0 = W + (o + 0) * st;
        const int8_t * __restrict w1 = W + (o + 1) * st;
        const int8_t * __restrict w2 = W + (o + 2) * st;
        const int8_t * __restrict w3 = W + (o + 3) * st;
#ifdef OPT_CACHE_SB
        const float s0 = ws_arr[o + 0], s1 = ws_arr[o + 1], s2 = ws_arr[o + 2], s3 = ws_arr[o + 3];
        const float b0 = bs_arr[o + 0], b1 = bs_arr[o + 1], b2 = bs_arr[o + 2], b3 = bs_arr[o + 3];
#else
        const float s0 = has_s ? scale(l->s, o + 0) * ss : ss;
        const float s1 = has_s ? scale(l->s, o + 1) * ss : ss;
        const float s2 = has_s ? scale(l->s, o + 2) * ss : ss;
        const float s3 = has_s ? scale(l->s, o + 3) * ss : ss;
        const float b0 = has_b ? (float)bp[o + 0] * bs : 0.0f;
        const float b1 = has_b ? (float)bp[o + 1] * bs : 0.0f;
        const float b2 = has_b ? (float)bp[o + 2] * bs : 0.0f;
        const float b3 = has_b ? (float)bp[o + 3] * bs : 0.0f;
#endif
        int j = 0;
        for (; j + 3 < J; j += 4) {
            const int8_t * __restrict x0 = K->xq + (j + 0) * st;
            const int8_t * __restrict x1 = K->xq + (j + 1) * st;
            const int8_t * __restrict x2 = K->xq + (j + 2) * st;
            const int8_t * __restrict x3 = K->xq + (j + 3) * st;
            v128_t a00 = wasm_i32x4_splat(0), a01 = wasm_i32x4_splat(0), a02 = wasm_i32x4_splat(0), a03 = wasm_i32x4_splat(0);
            v128_t a10 = wasm_i32x4_splat(0), a11 = wasm_i32x4_splat(0), a12 = wasm_i32x4_splat(0), a13 = wasm_i32x4_splat(0);
            v128_t a20 = wasm_i32x4_splat(0), a21 = wasm_i32x4_splat(0), a22 = wasm_i32x4_splat(0), a23 = wasm_i32x4_splat(0);
            v128_t a30 = wasm_i32x4_splat(0), a31 = wasm_i32x4_splat(0), a32 = wasm_i32x4_splat(0), a33 = wasm_i32x4_splat(0);
            for (int k = 0; k < st; k += 16) {
                v128_t wv0 = wasm_v128_load(w0 + k), wv1 = wasm_v128_load(w1 + k);
                v128_t wv2 = wasm_v128_load(w2 + k), wv3 = wasm_v128_load(w3 + k);
                v128_t w0l = wasm_i16x8_extend_low_i8x16(wv0), w0h = wasm_i16x8_extend_high_i8x16(wv0);
                v128_t w1l = wasm_i16x8_extend_low_i8x16(wv1), w1h = wasm_i16x8_extend_high_i8x16(wv1);
                v128_t w2l = wasm_i16x8_extend_low_i8x16(wv2), w2h = wasm_i16x8_extend_high_i8x16(wv2);
                v128_t w3l = wasm_i16x8_extend_low_i8x16(wv3), w3h = wasm_i16x8_extend_high_i8x16(wv3);
                v128_t xv0 = wasm_v128_load(x0 + k), xv1 = wasm_v128_load(x1 + k);
                v128_t xv2 = wasm_v128_load(x2 + k), xv3 = wasm_v128_load(x3 + k);
                v128_t x0l = wasm_i16x8_extend_low_i8x16(xv0), x0h = wasm_i16x8_extend_high_i8x16(xv0);
                v128_t x1l = wasm_i16x8_extend_low_i8x16(xv1), x1h = wasm_i16x8_extend_high_i8x16(xv1);
                v128_t x2l = wasm_i16x8_extend_low_i8x16(xv2), x2h = wasm_i16x8_extend_high_i8x16(xv2);
                v128_t x3l = wasm_i16x8_extend_low_i8x16(xv3), x3h = wasm_i16x8_extend_high_i8x16(xv3);
                #define WDOT(A, WL, WH, XL, XH) A = wasm_i32x4_add(A, wasm_i32x4_add(wasm_i32x4_dot_i16x8(WL, XL), wasm_i32x4_dot_i16x8(WH, XH)))
                WDOT(a00, w0l, w0h, x0l, x0h); WDOT(a01, w0l, w0h, x1l, x1h); WDOT(a02, w0l, w0h, x2l, x2h); WDOT(a03, w0l, w0h, x3l, x3h);
                WDOT(a10, w1l, w1h, x0l, x0h); WDOT(a11, w1l, w1h, x1l, x1h); WDOT(a12, w1l, w1h, x2l, x2h); WDOT(a13, w1l, w1h, x3l, x3h);
                WDOT(a20, w2l, w2h, x0l, x0h); WDOT(a21, w2l, w2h, x1l, x1h); WDOT(a22, w2l, w2h, x2l, x2h); WDOT(a23, w2l, w2h, x3l, x3h);
                WDOT(a30, w3l, w3h, x0l, x0h); WDOT(a31, w3l, w3h, x1l, x1h); WDOT(a32, w3l, w3h, x2l, x2h); WDOT(a33, w3l, w3h, x3l, x3h);
                #undef WDOT
            }
            const float sx0 = K->sx[j + 0], sx1 = K->sx[j + 1], sx2 = K->sx[j + 2], sx3 = K->sx[j + 3];
            Y[(j+0)*ys + o+0] = (float)wasm_hsum_i32x4(a00) * (sx0 * s0) + b0;
            Y[(j+0)*ys + o+1] = (float)wasm_hsum_i32x4(a10) * (sx0 * s1) + b1;
            Y[(j+0)*ys + o+2] = (float)wasm_hsum_i32x4(a20) * (sx0 * s2) + b2;
            Y[(j+0)*ys + o+3] = (float)wasm_hsum_i32x4(a30) * (sx0 * s3) + b3;
            Y[(j+1)*ys + o+0] = (float)wasm_hsum_i32x4(a01) * (sx1 * s0) + b0;
            Y[(j+1)*ys + o+1] = (float)wasm_hsum_i32x4(a11) * (sx1 * s1) + b1;
            Y[(j+1)*ys + o+2] = (float)wasm_hsum_i32x4(a21) * (sx1 * s2) + b2;
            Y[(j+1)*ys + o+3] = (float)wasm_hsum_i32x4(a31) * (sx1 * s3) + b3;
            Y[(j+2)*ys + o+0] = (float)wasm_hsum_i32x4(a02) * (sx2 * s0) + b0;
            Y[(j+2)*ys + o+1] = (float)wasm_hsum_i32x4(a12) * (sx2 * s1) + b1;
            Y[(j+2)*ys + o+2] = (float)wasm_hsum_i32x4(a22) * (sx2 * s2) + b2;
            Y[(j+2)*ys + o+3] = (float)wasm_hsum_i32x4(a32) * (sx2 * s3) + b3;
            Y[(j+3)*ys + o+0] = (float)wasm_hsum_i32x4(a03) * (sx3 * s0) + b0;
            Y[(j+3)*ys + o+1] = (float)wasm_hsum_i32x4(a13) * (sx3 * s1) + b1;
            Y[(j+3)*ys + o+2] = (float)wasm_hsum_i32x4(a23) * (sx3 * s2) + b2;
            Y[(j+3)*ys + o+3] = (float)wasm_hsum_i32x4(a33) * (sx3 * s3) + b3;
        }
        for (; j < J; j++) {
            const int8_t * __restrict x0 = K->xq + j * st;
            v128_t a0 = wasm_i32x4_splat(0), a1 = wasm_i32x4_splat(0), a2 = wasm_i32x4_splat(0), a3 = wasm_i32x4_splat(0);
            for (int k = 0; k < st; k += 16) {
                v128_t xv = wasm_v128_load(x0 + k);
                v128_t xl = wasm_i16x8_extend_low_i8x16(xv), xh = wasm_i16x8_extend_high_i8x16(xv);
                v128_t wv0 = wasm_v128_load(w0 + k), wv1 = wasm_v128_load(w1 + k);
                v128_t wv2 = wasm_v128_load(w2 + k), wv3 = wasm_v128_load(w3 + k);
                a0 = wasm_i32x4_add(a0, wasm_i32x4_add(wasm_i32x4_dot_i16x8(wasm_i16x8_extend_low_i8x16(wv0), xl), wasm_i32x4_dot_i16x8(wasm_i16x8_extend_high_i8x16(wv0), xh)));
                a1 = wasm_i32x4_add(a1, wasm_i32x4_add(wasm_i32x4_dot_i16x8(wasm_i16x8_extend_low_i8x16(wv1), xl), wasm_i32x4_dot_i16x8(wasm_i16x8_extend_high_i8x16(wv1), xh)));
                a2 = wasm_i32x4_add(a2, wasm_i32x4_add(wasm_i32x4_dot_i16x8(wasm_i16x8_extend_low_i8x16(wv2), xl), wasm_i32x4_dot_i16x8(wasm_i16x8_extend_high_i8x16(wv2), xh)));
                a3 = wasm_i32x4_add(a3, wasm_i32x4_add(wasm_i32x4_dot_i16x8(wasm_i16x8_extend_low_i8x16(wv3), xl), wasm_i32x4_dot_i16x8(wasm_i16x8_extend_high_i8x16(wv3), xh)));
            }
            const float sx = K->sx[j];
            Y[j*ys + o+0] = (float)wasm_hsum_i32x4(a0) * (sx * s0) + b0;
            Y[j*ys + o+1] = (float)wasm_hsum_i32x4(a1) * (sx * s1) + b1;
            Y[j*ys + o+2] = (float)wasm_hsum_i32x4(a2) * (sx * s2) + b2;
            Y[j*ys + o+3] = (float)wasm_hsum_i32x4(a3) * (sx * s3) + b3;
        }
    }
    for (; o < out; o++) {
        const int8_t * __restrict w0 = W + o * st;
#ifdef OPT_CACHE_SB
        const float s0 = ws_arr[o], b0 = bs_arr[o];
#else
        const float s0 = has_s ? scale(l->s, o) * ss : ss;
        const float b0 = has_b ? (float)bp[o] * bs : 0.0f;
#endif
        for (int j = 0; j < J; j++) {
            const int8_t * __restrict x0 = K->xq + j * st;
            v128_t a0 = wasm_i32x4_splat(0);
            for (int k = 0; k < st; k += 16) {
                v128_t wv = wasm_v128_load(w0 + k), xv = wasm_v128_load(x0 + k);
                a0 = wasm_i32x4_add(a0, wasm_i32x4_add(wasm_i32x4_dot_i16x8(wasm_i16x8_extend_low_i8x16(wv), wasm_i16x8_extend_low_i8x16(xv)),
                                                       wasm_i32x4_dot_i16x8(wasm_i16x8_extend_high_i8x16(wv), wasm_i16x8_extend_high_i8x16(xv))));
            }
            Y[j*ys + o] = (float)wasm_hsum_i32x4(a0) * (K->sx[j] * s0) + b0;
        }
    }
#elif defined(OPT_LIN_BLOCK)
    const int out = l->out;
    int o = 0;
    for (; o + 3 < out; o += 4) {
        const int8_t * __restrict w0 = W + (o + 0) * st, * __restrict w1 = W + (o + 1) * st;
        const int8_t * __restrict w2 = W + (o + 2) * st, * __restrict w3 = W + (o + 3) * st;
        const float s0 = has_s ? scale(l->s, o + 0) * ss : ss, s1 = has_s ? scale(l->s, o + 1) * ss : ss;
        const float s2 = has_s ? scale(l->s, o + 2) * ss : ss, s3 = has_s ? scale(l->s, o + 3) * ss : ss;
        const float b0 = has_b ? (float)bp[o + 0] * bs : 0.0f, b1 = has_b ? (float)bp[o + 1] * bs : 0.0f;
        const float b2 = has_b ? (float)bp[o + 2] * bs : 0.0f, b3 = has_b ? (float)bp[o + 3] * bs : 0.0f;
        int j = 0;
        for (; j + 3 < J; j += 4) {
            const int8_t * __restrict x0 = K->xq + (j + 0) * st, * __restrict x1 = K->xq + (j + 1) * st;
            const int8_t * __restrict x2 = K->xq + (j + 2) * st, * __restrict x3 = K->xq + (j + 3) * st;
            int32_t a00=0,a01=0,a02=0,a03=0, a10=0,a11=0,a12=0,a13=0, a20=0,a21=0,a22=0,a23=0, a30=0,a31=0,a32=0,a33=0;
            for (int k = 0; k < st; k++) {
                const int32_t W0=w0[k], W1=w1[k], W2=w2[k], W3=w3[k];
                const int32_t X0=x0[k], X1=x1[k], X2=x2[k], X3=x3[k];
                a00+=W0*X0; a01+=W0*X1; a02+=W0*X2; a03+=W0*X3;
                a10+=W1*X0; a11+=W1*X1; a12+=W1*X2; a13+=W1*X3;
                a20+=W2*X0; a21+=W2*X1; a22+=W2*X2; a23+=W2*X3;
                a30+=W3*X0; a31+=W3*X1; a32+=W3*X2; a33+=W3*X3;
            }
            const float sx0=K->sx[j+0], sx1=K->sx[j+1], sx2=K->sx[j+2], sx3=K->sx[j+3];
            Y[(j+0)*ys+o+0]=(float)a00*(sx0*s0)+b0; Y[(j+0)*ys+o+1]=(float)a10*(sx0*s1)+b1; Y[(j+0)*ys+o+2]=(float)a20*(sx0*s2)+b2; Y[(j+0)*ys+o+3]=(float)a30*(sx0*s3)+b3;
            Y[(j+1)*ys+o+0]=(float)a01*(sx1*s0)+b0; Y[(j+1)*ys+o+1]=(float)a11*(sx1*s1)+b1; Y[(j+1)*ys+o+2]=(float)a21*(sx1*s2)+b2; Y[(j+1)*ys+o+3]=(float)a31*(sx1*s3)+b3;
            Y[(j+2)*ys+o+0]=(float)a02*(sx2*s0)+b0; Y[(j+2)*ys+o+1]=(float)a12*(sx2*s1)+b1; Y[(j+2)*ys+o+2]=(float)a22*(sx2*s2)+b2; Y[(j+2)*ys+o+3]=(float)a32*(sx2*s3)+b3;
            Y[(j+3)*ys+o+0]=(float)a03*(sx3*s0)+b0; Y[(j+3)*ys+o+1]=(float)a13*(sx3*s1)+b1; Y[(j+3)*ys+o+2]=(float)a23*(sx3*s2)+b2; Y[(j+3)*ys+o+3]=(float)a33*(sx3*s3)+b3;
        }
        for (; j < J; j++) {
            const int8_t * __restrict x0 = K->xq + j * st; const float sx = K->sx[j];
            Y[j*ys+o+0]=(float)dot8(w0,x0,st>>4)*(sx*s0)+b0; Y[j*ys+o+1]=(float)dot8(w1,x0,st>>4)*(sx*s1)+b1;
            Y[j*ys+o+2]=(float)dot8(w2,x0,st>>4)*(sx*s2)+b2; Y[j*ys+o+3]=(float)dot8(w3,x0,st>>4)*(sx*s3)+b3;
        }
    }
    for (; o < out; o++) {
        const int8_t * __restrict row = W + o * st;
        const float s = has_s ? scale(l->s, o) * ss : ss;
        const float b = has_b ? (float)bp[o] * bs : 0.0f;
        for (int j = 0; j < J; j++) Y[j*ys + o] = (float)dot8(row, K->xq + j*st, st >> 4) * (K->sx[j] * s) + b;
    }
#else
    for (int o = 0; o < l->out; o++) {
        const int8_t *row = W + o * st;
        const float s = has_s ? scale(l->s, o) * ss : ss;
        const float b = has_b ? (float)bp[o] * bs : 0.0f;
        float *y = Y + o; const int8_t *x = K->xq;
        for (int j = 0; j < J; j++, y += ys, x += st) *y = (float)dot8(row, x, st >> 4) * (K->sx[j] * s) + b;
    }
#endif
#else /* !OPT_PREUNPACK */
    const int blk = l->bits == 3 ? 128 : 32; int g = 1; while (g * st & (blk - 1)) g *= 2;
    const uint8_t *w = kt_ram + l->w; const int8_t *row = K->row;
    const int c = st >> 4;
#ifdef OPT_LIN_BLOCK
    for (int o = 0; o < l->out; ) {
        int chunk = 1;
        if (l->bits == 8) { row = (const int8_t *)w + o * st; chunk = l->out - o; }
        else {
            const int n = g * st / blk;
            if (l->bits == 3) planes(w, K->row, n); else nibbles(w, K->row, n);
            w += n * (l->bits == 3 ? 48 : 16);
            row = K->row;
            chunk = (o + g <= l->out) ? g : (l->out - o);
        }
        int co = 0;
        for (; co + 3 < chunk; co += 4) {
            const int oo = o + co;
            const int8_t * __restrict w0 = row + (co + 0) * st, * __restrict w1 = row + (co + 1) * st;
            const int8_t * __restrict w2 = row + (co + 2) * st, * __restrict w3 = row + (co + 3) * st;
            const float s0 = l->s == KT_NO_SCALE ? l->ss : scale(l->s, oo + 0) * l->ss;
            const float s1 = l->s == KT_NO_SCALE ? l->ss : scale(l->s, oo + 1) * l->ss;
            const float s2 = l->s == KT_NO_SCALE ? l->ss : scale(l->s, oo + 2) * l->ss;
            const float s3 = l->s == KT_NO_SCALE ? l->ss : scale(l->s, oo + 3) * l->ss;
            const float b0 = l->bs != 0.0f ? (float)(int8_t)kt_ram[l->b + oo + 0] * l->bs : 0.0f;
            const float b1 = l->bs != 0.0f ? (float)(int8_t)kt_ram[l->b + oo + 1] * l->bs : 0.0f;
            const float b2 = l->bs != 0.0f ? (float)(int8_t)kt_ram[l->b + oo + 2] * l->bs : 0.0f;
            const float b3 = l->bs != 0.0f ? (float)(int8_t)kt_ram[l->b + oo + 3] * l->bs : 0.0f;
            int j = 0;
            for (; j + 3 < J; j += 4) {
                const int8_t * __restrict x0 = K->xq + (j + 0) * st, * __restrict x1 = K->xq + (j + 1) * st;
                const int8_t * __restrict x2 = K->xq + (j + 2) * st, * __restrict x3 = K->xq + (j + 3) * st;
                int32_t a00=0,a01=0,a02=0,a03=0, a10=0,a11=0,a12=0,a13=0, a20=0,a21=0,a22=0,a23=0, a30=0,a31=0,a32=0,a33=0;
                for (int k = 0; k < st; k++) {
                    const int32_t W0=w0[k], W1=w1[k], W2=w2[k], W3=w3[k];
                    const int32_t X0=x0[k], X1=x1[k], X2=x2[k], X3=x3[k];
                    a00+=W0*X0; a01+=W0*X1; a02+=W0*X2; a03+=W0*X3;
                    a10+=W1*X0; a11+=W1*X1; a12+=W1*X2; a13+=W1*X3;
                    a20+=W2*X0; a21+=W2*X1; a22+=W2*X2; a23+=W2*X3;
                    a30+=W3*X0; a31+=W3*X1; a32+=W3*X2; a33+=W3*X3;
                }
                const float sx0=K->sx[j+0], sx1=K->sx[j+1], sx2=K->sx[j+2], sx3=K->sx[j+3];
                Y[(j+0)*ys+oo+0]=(float)a00*(sx0*s0)+b0; Y[(j+0)*ys+oo+1]=(float)a10*(sx0*s1)+b1; Y[(j+0)*ys+oo+2]=(float)a20*(sx0*s2)+b2; Y[(j+0)*ys+oo+3]=(float)a30*(sx0*s3)+b3;
                Y[(j+1)*ys+oo+0]=(float)a01*(sx1*s0)+b0; Y[(j+1)*ys+oo+1]=(float)a11*(sx1*s1)+b1; Y[(j+1)*ys+oo+2]=(float)a21*(sx1*s2)+b2; Y[(j+1)*ys+oo+3]=(float)a31*(sx1*s3)+b3;
                Y[(j+2)*ys+oo+0]=(float)a02*(sx2*s0)+b0; Y[(j+2)*ys+oo+1]=(float)a12*(sx2*s1)+b1; Y[(j+2)*ys+oo+2]=(float)a22*(sx2*s2)+b2; Y[(j+2)*ys+oo+3]=(float)a32*(sx2*s3)+b3;
                Y[(j+3)*ys+oo+0]=(float)a03*(sx3*s0)+b0; Y[(j+3)*ys+oo+1]=(float)a13*(sx3*s1)+b1; Y[(j+3)*ys+oo+2]=(float)a23*(sx3*s2)+b2; Y[(j+3)*ys+oo+3]=(float)a33*(sx3*s3)+b3;
            }
            for (; j < J; j++) {
                const int8_t * __restrict x0 = K->xq + j * st; const float sx = K->sx[j];
                Y[j*ys+oo+0]=(float)dot8(w0,x0,c)*(sx*s0)+b0; Y[j*ys+oo+1]=(float)dot8(w1,x0,c)*(sx*s1)+b1;
                Y[j*ys+oo+2]=(float)dot8(w2,x0,c)*(sx*s2)+b2; Y[j*ys+oo+3]=(float)dot8(w3,x0,c)*(sx*s3)+b3;
            }
        }
        for (; co < chunk; co++) {
            const int oo = o + co; const int8_t *r0 = row + co * st;
            const float s = l->s == KT_NO_SCALE ? l->ss : scale(l->s, oo) * l->ss;
            const float b = l->bs != 0.0f ? (float)(int8_t)kt_ram[l->b + oo] * l->bs : 0.0f;
            float *y = Y + oo; const int8_t *x = K->xq;
            for (int j = 0; j < J; j++, y += ys, x += st) *y = (float)dot8(r0, x, c) * (K->sx[j] * s) + b;
        }
        o += chunk;
    }
#else
    for (int o = 0; o < l->out; o++, row += st) {
        if (l->bits == 8) row = (const int8_t *)w + o * st;
        else if (!(o & (g - 1))) { row = K->row; const int n = g * st / blk; if (l->bits == 3) planes(w, K->row, n); else nibbles(w, K->row, n); w += n * (l->bits == 3 ? 48 : 16); }
        const float s = l->s == KT_NO_SCALE ? l->ss : scale(l->s, o) * l->ss, b = l->bs != 0.0f ? (float)(int8_t)kt_ram[l->b + o] * l->bs : 0.0f; float *y = Y + o; const int8_t *x = K->xq;
        for (int j = 0; j < J; j++, y += ys, x += st) *y = (float)dot8(row, x, c) * (K->sx[j] * s) + b;
    }
#endif
#endif
}

/* ---- passes */
static void norm(float * __restrict x, int n) {
    float mu = 0.0f, v = 0.0f; const float r = f_recip((float)n);
    for (int i = 0; i < n; i++) mu += x[i]; mu *= r;
    for (int i = 0; i < n; i++) { const float d = x[i] - mu; x[i] = d; v += d * d; }
    v = f_rsqrt(v * r + 1e-6f);
    for (int i = 0; i < n; i++) x[i] *= v;
}

static float g_h[KW * EMAX] __attribute__((aligned(16))), g_t[KW * DMAX] __attribute__((aligned(16)));
static void run_pass(const kt_stack *S, const kt_pass *p, const float * __restrict x, float * __restrict y, int J, int D) {
    const int k = p->k, c = k / 2, dD = p->d * D;
#ifdef OPT_NEON_EXACT_DSP
    const kt_pass_cache *pc = find_pcache(p->t);
    const float * __restrict wt = pc->wt, * __restrict ts = pc->ts, * __restrict gs = pc->gs, * __restrict bs = pc->bs, * __restrict rs = pc->rs;
    for (int j = 0; j < J; j++) {
        float * __restrict t = g_t + j * D; const float * __restrict r = x + (j - c * p->d) * D;
        int i = 0;
        for (; i + 4 <= D; i += 4) {
            float32x4_t v = vdupq_n_f32(0.0f);
            const float * __restrict z = r + i;
            for (int n = 0; n < k; n++, z += dD)
                v = vaddq_f32(v, vmulq_f32(vld1q_f32(wt + n * D + i), vld1q_f32(z)));
            vst1q_f32(t + i, vmulq_f32(v, vld1q_f32(ts + i)));
        }
        for (; i < D; i++) {
            float v = 0.0f; const float *z = r + i;
            for (int n = 0; n < k; n++, z += dD) v += wt[n * D + i] * *z;
            t[i] = v * ts[i];
        }
        norm(t, D);
        for (i = 0; i + 4 <= D; i += 4)
            vst1q_f32(t + i, vaddq_f32(vmulq_f32(vld1q_f32(t + i), vld1q_f32(gs + i)), vld1q_f32(bs + i)));
        for (; i < D; i++) t[i] = t[i] * gs[i] + bs[i];
    }
    const kt_lin *up = S->up + p->u, *dn = S->dn + p->u; const int E = up->out;
    lin(&g_wk, up, g_t, J, D, g_h, E);
    {
        const int JE = J * E;
        const float32x4_t vp6 = vdupq_n_f32(6.0f), vm6 = vdupq_n_f32(-6.0f), v64 = vdupq_n_f32(64.0f), vz = vdupq_n_f32(0.0f);
        int i = 0;
        for (; i + 4 <= JE; i += 4) {
            float32x4_t u = vld1q_f32(g_h + i);
            float32x4_t uc = vminq_f32(vmaxq_f32(u, vm6), vp6);
            float32x4_t tf = vmulq_f32(vaddq_f32(uc, vp6), v64);
            int32x4_t idx = vcvtq_s32_f32(tf);
            float32x4_t frac = vsubq_f32(tf, vcvtq_f32_s32(idx));
            int32_t ii[4]; vst1q_s32(ii, idx);
            float32x4_t va = {g_gelu[ii[0]],   g_gelu[ii[1]],   g_gelu[ii[2]],   g_gelu[ii[3]]};
            float32x4_t vd = {g_gelu_d[ii[0]], g_gelu_d[ii[1]], g_gelu_d[ii[2]], g_gelu_d[ii[3]]};
            float32x4_t res = vaddq_f32(va, vmulq_f32(frac, vd));
            res = vbslq_f32(vcgeq_f32(u, vp6), u, res);
            res = vbslq_f32(vcleq_f32(u, vm6), vz, res);
            vst1q_f32(g_h + i, res);
        }
        for (; i < JE; i++) g_h[i] = f_gelu(g_h[i]);
    }
    lin(&g_wk, dn, g_h, J, E, g_t, D);
    for (int j = 0; j < J; j++) {
        int i = 0;
        for (; i + 4 <= D; i += 4)
            vst1q_f32(y + j * D + i, vaddq_f32(vld1q_f32(x + j * D + i), vmulq_f32(vld1q_f32(g_t + j * D + i), vld1q_f32(rs + i))));
        for (; i < D; i++) y[j * D + i] = x[j * D + i] + g_t[j * D + i] * rs[i];
    }
#else
    const uint8_t *q = kt_ram + p->t;
    const int8_t *g = (const int8_t *)q + D, *bi = g + D, *re = bi + D;
    float ts[DMAX];
    for (int i = 0; i < D; i++) ts[i] = scale(p->t, i) * p->dss;
#ifdef OPT_DWCONV_T
    const int8_t *wt = find_dw_t(p->t);
    for (int j = 0; j < J; j++) {
        float * __restrict t = g_t + j * D; const float * __restrict r = x + (j - c * p->d) * D;
        for (int i = 0; i < D; i++) t[i] = 0.0f;
        for (int n = 0; n < k; n++) {
            const int8_t * __restrict wn = wt + n * D; const float * __restrict zn = r + n * dD;
            for (int i = 0; i < D; i++) t[i] += (float)wn[i] * zn[i];
        }
        for (int i = 0; i < D; i++) t[i] *= ts[i];
        norm(t, D);
        for (int i = 0; i < D; i++) t[i] = t[i] * ((float)g[i] * p->gs) + (float)bi[i] * p->bs;
    }
#else
    for (int j = 0; j < J; j++) {
        float *t = g_t + j * D; const float *r = x + (j - c * p->d) * D;
        for (int i = 0; i < D; i++) {
            const int8_t *a = w + i * k; const float *z = r + i; float v = 0.0f;
            for (int n = 0; n < k; n++, z += dD) v += (float)a[n] * *z;
            t[i] = v * ts[i];
        }
        norm(t, D);
        for (int i = 0; i < D; i++) t[i] = t[i] * ((float)g[i] * p->gs) + (float)bi[i] * p->bs;
    }
#endif
    const kt_lin *up = S->up + p->u, *dn = S->dn + p->u; const int E = up->out;
    lin(&g_wk, up, g_t, J, D, g_h, E);
    for (int i = 0; i < J * E; i++) g_h[i] = f_gelu(g_h[i]);
    lin(&g_wk, dn, g_h, J, E, g_t, D);
    for (int j = 0; j < J; j++) for (int i = 0; i < D; i++) y[j * D + i] = x[j * D + i] + g_t[j * D + i] * ((float)re[i] * p->rs);
#endif
}

static float g_hist[MX(KT_HISTP * KT_DP, KT_HISTA * KT_DA + KT_HISTD * KT_DD)];
static float g_x[MX((2 * KT_PADP + KW) * KT_DP, MX((2 * KT_PADA + KW) * KT_DA, (2 * KT_PADD + KW) * KT_DD))];
typedef struct { float *hist; int have[12], outn[12]; } kt_run;
static int push(const kt_stack *S, kt_run *R, float *x, int J, int D, int total) {
    float *h = R->hist;
    for (int i = 0; i < S->n; i++) {
        const kt_pass *p = S->p + i; const int pad = p->k / 2 * p->d; const size_t H = (size_t)(2 * pad * D) * sizeof(float);
        memcpy(g_x, h, H); memcpy(g_x + 2 * pad * D, x, (size_t)(J * D) * sizeof(float)); memcpy(h, g_x + J * D, H); h += 2 * pad * D;
        const int first = R->have[i] - pad, skip = first < 0 ? (-first < J ? -first : J) : 0; int m = J - skip; if (R->outn[i] + m > total) m = total - R->outn[i]; if (m < 0) m = 0;
        if (m) run_pass(S, p, g_x + (pad + skip) * D, x, m, D);
        R->have[i] += J; R->outn[i] += m; J -= skip; if (J <= 0) return 0;
        memset(x + m * D, 0, (size_t)((J - m) * D) * sizeof(float));
    }
    const int8_t *g = (const int8_t *)kt_ram + S->g; int m = J;
    for (int j = 0; j < m; j++) { float *r = x + j * D; norm(r, D); for (int i = 0; i < D; i++) r[i] *= (float)g[i] * S->gs; }
    return m;
}

/* ---- sound half */
static int16_t r_sh[2048], r_sn[2048];
static float g_ola[WIN] __attribute__((aligned(16)));
static float g_aH[2][NB] __attribute__((aligned(16))), g_aN[2][NB] __attribute__((aligned(16)));
static float g_ph[2][NB] __attribute__((aligned(16))), g_Y[4][NB] __attribute__((aligned(16))), g_S[4][NB] __attribute__((aligned(16)));
#define SRC 4096.0f
typedef struct { uint32_t ph, rs; int src, T, n, done; int16_t K, rest; float rK; kt_sink out; void *user; } kt_syn;
#define KT_REST 7
#ifndef KT_ZH
static int mark(int v) { return v >= ESP_PH_EXCL && v <= ESP_PH_QUEST; }
#endif
static kt_syn Q; static float hz[HZ_SZ]; static uint8_t vu[HZ_SZ];
typedef struct { int j, n, last; float C[(KW + 1) * KT_NC]; } kt_job;

#ifdef OPT_BATCH_SYNTH
static float g_bx[(KW + 1) * KT_NC] __attribute__((aligned(16)));
static float g_baH[(KW + 1) * NB] __attribute__((aligned(16)));
static float g_baN[(KW + 1) * NB] __attribute__((aligned(16)));
static float g_brp[(KW + 1) * KT_NPH] __attribute__((aligned(16)));
static float g_bscale_pre[KT_NC] __attribute__((aligned(16)));
#endif

static void source(int i0, int i1, int s0, int s1) {
    const float f0 = hz[i0 & (HZ_SZ - 1)], f1 = hz[i1 & (HZ_SZ - 1)];
    const int u0 = vu[i0 & (HZ_SZ - 1)], u1 = vu[i1 & (HZ_SZ - 1)];
    for (int s = s0; s < s1; s++) {
        const float w = (float)((s + HOP / 2) % HOP) * (1.0f / HOP); float f = f0 + (f1 - f0) * w, a = 0.0f; if (f < 40.0f) f = 40.0f;
        Q.ph += (uint32_t)f_round(f * 2796.20264f) << 6;
        if (u0 | u1) {
            int K = Q.K; while (K < 120 && f * (float)(K + 1) <= 11000.0f) K++; while (K > 1 && f * (float)K > 11000.0f) K--;
            if (K != Q.K) { Q.K = (int16_t)K; Q.rK = f_rsqrt((float)K) * (SRC / 1.0f); }
            const uint32_t h = Q.ph >> 1; const float d = s32(h);
            if (d > 1e-3f) a = s32((uint32_t)((uint64_t)Q.ph * (uint32_t)K >> 1)) * s32((uint32_t)((uint64_t)Q.ph * (uint32_t)(K + 1) >> 1)) * f_recip(d);
            else a = (float)(int32_t)Q.ph * 1.46291804e-9f * (float)(K * (K + 1) / 2);
            a *= Q.rK * ((float)u0 + (float)(u1 - u0) * w);
        }
        r_sh[s & 2047] = (int16_t)f_round(a * 0.5f); Q.rs = Q.rs * 1664525u + 1013904223u; r_sn[s & 2047] = (int16_t)((int32_t)Q.rs >> 16);
    }
}
static int fill(const int16_t *r, int j, float g, float *dst) {
    int any = 0; memset(dst, 0, NFFT * sizeof(float)); int t = j * HOP - WIN / 2; const int in = t >= 0 && t + WIN <= Q.n; dst += (NFFT - WIN) / 2;
    for (int i = 0; i < WIN; i++, t++) { int u = t; if (!in) { if (u < 0) u = -u; if (u >= Q.n) u = 2 * (Q.n - 1) - u; if (u < 0) u = 0; } const int v = r[u & 2047]; any |= v; dst[i] = (float)v * g * g_win[i]; }
    return any;
}
static void emit(int j) {
    int16_t pcm[HOP]; int k = 0; const int s0 = j * HOP - WIN / 2;
    for (int i = 0; i < HOP; i++) {
        const int s = s0 + i; if (s < 0 || s >= Q.n) continue;
        float r = 1.0f / 1.5f; if (j < 4 || j > Q.T) { float ws = 0.0f; for (int q = j > 3 ? j - 3 : 0; q <= Q.T && q * HOP - WIN / 2 <= s; q++) { const int t = s - q * HOP + WIN / 2; if (t < WIN) ws += g_win[t] * g_win[t]; } r = ws > 1e-11f ? f_recip(ws) : 0.0f; }
        const int c = s >= Q.n - Q.rest ? 0 : f_round(g_ola[i] * r * (KT_GAIN * 32768.0f)); pcm[k++] = (int16_t)(c > 32767 ? 32767 : c < -32768 ? -32768 : c);
    }
    if (k) { Q.out(pcm, k, Q.user); Q.done += k; }
    memmove(g_ola, g_ola + HOP, (WIN - HOP) * sizeof(float)); memset(g_ola + WIN - HOP, 0, HOP * sizeof(float));
}

static void frames2_core(int j, const float *aH_ptr, const float *aN_ptr, const float *rp_ptr, int two) {
    const int8_t *mt = (const int8_t *)kt_ram + KT_MEANS;
    const int nr = two + 1;
    memcpy(g_aH[0], aH_ptr, (size_t)NB * sizeof(float));
    if (two) memcpy(g_aH[1], aH_ptr + NB, (size_t)NB * sizeof(float));
    else memset(g_aH[1], 0, sizeof g_aH[1]);
    memcpy(g_aN[0], aN_ptr, (size_t)NB * sizeof(float));
    if (two) memcpy(g_aN[1], aN_ptr + NB, (size_t)NB * sizeof(float));
    for (int r = 0; r < nr; r++) for (int b = 0; b < NB; b++) {
        float a = g_aH[r][b] + (float)mt[b] * kt_mHs; g_aH[r][b] = a > 6.0f ? 6.0f : a < -12.0f ? -12.0f : a;
        a = g_aN[r][b] + (float)mt[NB + b] * kt_mNs; g_aN[r][b] = a > 6.0f ? 6.0f : a;
    }
    join2(g_aH[0], NULL, g_aH[1], NULL);
    for (int i = 0; i < NFFT; i++) {
        const float w = i == 0 || i == NFFT / 2 ? 1.0f / NFFT : i < NFFT / 2 ? 2.0f / NFFT : 0.0f;
        g_fr[i] *= w; g_fi[i] *= w;
    }
    fftn(g_fr, g_fi);
    split2(NULL, g_ph[0], NULL, g_ph[1]);
#if KT_RP
    for (int r = 0; r < nr; r++) for (int b = 0; b < NB; b++) {
        g_ph[r][b] = g_ph[r][b] * ((float)mt[2 * NB + b] * kt_pas) + (float)mt[3 * NB + b] * kt_pbs + (b < KT_NPH ? rp_ptr[r * KT_NPH + b] : 0.0f);
    }
#endif
    for (int r = 0; r < nr; r++) {
        int v = fill(r_sh, j + r, 2.0f / (SRC * 256.0f), g_fr);
        fill(r_sn, j + r, 1.0f / (32768.0f * 256.0f), g_fi);
        fftn(g_fr, g_fi);
        split2(g_S[0], g_S[1], g_S[2], g_S[3]);
        float *yr = g_Y[2 * r], *yi = g_Y[2 * r + 1];
#if defined(OPT_NEON_EXACT_DSP)
        int b = 0;
        if (v) {
            for (; b + 4 <= NB; b += 4) {
                float32x4_t mn = vf_exp4_exact(vld1q_f32(g_aN[r] + b));
                float32x4_t re = vmulq_f32(mn, vld1q_f32(g_S[2] + b));
                float32x4_t im = vmulq_f32(mn, vld1q_f32(g_S[3] + b));
                float32x4_t m  = vf_exp4_exact(vld1q_f32(g_aH[r] + b));
                float32x4_t s, c; vf_sincos4_exact(vld1q_f32(g_ph[r] + b), &s, &c);
                s = vmulq_f32(s, m); c = vmulq_f32(c, m);
                float32x4_t s0 = vld1q_f32(g_S[0] + b), s1 = vld1q_f32(g_S[1] + b);
                vst1q_f32(yr + b, vaddq_f32(re, vsubq_f32(vmulq_f32(c, s0), vmulq_f32(s, s1))));
                vst1q_f32(yi + b, vaddq_f32(im, vaddq_f32(vmulq_f32(c, s1), vmulq_f32(s, s0))));
            }
        } else {
            for (; b + 4 <= NB; b += 4) {
                float32x4_t mn = vf_exp4_exact(vld1q_f32(g_aN[r] + b));
                vst1q_f32(yr + b, vmulq_f32(mn, vld1q_f32(g_S[2] + b)));
                vst1q_f32(yi + b, vmulq_f32(mn, vld1q_f32(g_S[3] + b)));
            }
        }
        for (; b < NB; b++) {
            const float mn = f_exp(g_aN[r][b]); float re = mn * g_S[2][b], im = mn * g_S[3][b];
            if (v) { float s, c; const float m = f_exp(g_aH[r][b]); f_sincos(g_ph[r][b], &s, &c); s *= m; c *= m; re += c * g_S[0][b] - s * g_S[1][b]; im += c * g_S[1][b] + s * g_S[0][b]; }
            yr[b] = re; yi[b] = im;
        }
#else
        for (int b = 0; b < NB; b++) {
            const float mn = f_exp(g_aN[r][b]); float re = mn * g_S[2][b], im = mn * g_S[3][b];
            if (v) { float s, c; const float m = f_exp(g_aH[r][b]); f_sincos(g_ph[r][b], &s, &c); s *= m; c *= m; re += c * g_S[0][b] - s * g_S[1][b]; im += c * g_S[1][b] + s * g_S[0][b]; }
            yr[b] = re; yi[b] = im;
        }
#endif
    }
    if (!two) memset(g_Y[2], 0, 2 * sizeof g_Y[0]);
    join2(g_Y[0], g_Y[1], g_Y[2], g_Y[3]);
    for (int r = 0; r < nr; r++) {
        const float *y = (r ? g_fi : g_fr) + (NFFT - WIN) / 2;
        for (int i = 0; i < WIN; i++) g_ola[i] += y[i] * g_win[i] * (1.0f / NFFT);
        emit(j + r);
    }
}

#ifndef OPT_BATCH_SYNTH
static void frames2(int j, const float *C, int two) {
    float x[2 * KT_NC];
    const int nr = two + 1;
    for (int r = 0; r < nr; r++) for (int k = 0; k < KT_NC; k++)
        x[r * KT_NC + k] = C[r * KT_NC + k] * scale(KT_BSCALE, k) * kt_bss;
    lin(&g_wk2, &kt_BH, x, nr, KT_NC, g_aH[0], NB);
    lin(&g_wk2, &kt_BN, x + KT_RH, nr, KT_NC, g_aN[0], NB);
    float *rp = g_Y[0];
#if KT_RP
    lin(&g_wk2, &kt_BP, x + KT_RH + KT_RN, nr, KT_NC, rp, KT_NPH);
#endif
    frames2_core(j, g_aH[0], g_aN[0], rp, two);
}
#endif

static void synth_job(void *arg) {
    const kt_job *q = arg;
#ifdef OPT_BATCH_SYNTH
    const int N = q->n;
    if (N > 0) {
        for (int r = 0; r < N; r++) for (int k = 0; k < KT_NC; k++)
            g_bx[r * KT_NC + k] = (q->C[r * KT_NC + k] * g_bscale_pre[k]) * kt_bss;
        lin(&g_wk2, &kt_BH, g_bx, N, KT_NC, g_baH, NB);
        lin(&g_wk2, &kt_BN, g_bx + KT_RH, N, KT_NC, g_baN, NB);
#if KT_RP
        lin(&g_wk2, &kt_BP, g_bx + KT_RH + KT_RN, N, KT_NC, g_brp, KT_NPH);
#endif
    }
#endif
    for (int k = 0; k < q->n; k += 2) {
        const int two = k + 1 < q->n, end = q->last && k + 2 >= q->n;
        int need = (q->j + k + two) * HOP + WIN / 2;
        if (need > Q.n || end) need = Q.n;
        while (Q.src < need) {
            int i0 = Q.src < HOP / 2 ? 0 : (Q.src - HOP / 2) / HOP;
            int i1 = i0 + 1 < Q.T ? i0 + 1 : Q.T - 1;
            int e = (i0 + 1) * HOP + HOP / 2;
            if (Q.src < HOP / 2) { i1 = 0; e = HOP / 2; }
            if (e > need) e = need;
            source(i0, i1, Q.src, e);
            Q.src = e;
        }
#ifdef OPT_BATCH_SYNTH
        frames2_core(q->j + k, g_baH + k * NB, g_baN + k * NB, g_brp + k * KT_NPH, two);
#else
        frames2(q->j + k, q->C + k * KT_NC, two);
#endif
    }
    if (q->last) { emit(q->j + q->n); emit(q->j + q->n + 1); }
}

/* ---- network half */
static int8_t g_enc[KT_MAX_TOK * KT_DP]; static float g_es[KT_MAX_TOK];
static float g_dur_scale = 1.0f;
static void encode(const uint8_t *ids, int L, uint8_t *dur) {
    static float x[KW * KT_DP]; const int D = KT_DP; float mu[KT_DP] = {0}; const uint8_t *q = kt_ram;
#if KT_CTX
    int ask = 0, exc = 0, mark_i = -1;
#endif
    kt_run R = {g_hist, {0}, {0}}; memset(g_hist, 0, sizeof g_hist); int in = 0, out = 0;
    for (int go = !KT_CTX; go < 2; go++) for (int i = 0; go ? out < L : i < L;) {
        const int m = go ? KT_F : 1; if (go) memset(x, 0, sizeof x);
        for (int k = 0; k < m; k++) {
            const int t = go ? in + k : i; if (t >= L) break; float *r = x + k * D; const int v = ids[t];
            const int st = P16(D); (void)st;
            const float s = scale(kt_emb_s, v) * kt_emb_ss;
#ifdef OPT_PREUNPACK
            const int8_t *w = find_w(kt_emb_w) + v * st;
#else
#if KT_EMB_BITS == 8
            const int8_t *w = (const int8_t *)(q + kt_emb_w) + v * st;
#elif KT_EMB_BITS == 4
            int8_t *w = g_wk.row; nibbles(q + kt_emb_w + v * (st / 32) * 16, w, st / 32);
#else
            const int k0 = v * st, off = k0 & 127, nb = (off + D + 127) >> 7;
            planes(q + kt_emb_w + (k0 >> 7) * 48, g_wk.row, nb); const int8_t *w = g_wk.row + off;
#endif
#endif
            for (int c = 0; c < D; c++) r[c] = (float)w[c] * s;
#if KT_CTX
            if (t > mark_i || !t) { mark_i = t; while (mark_i < L - 1 && ids[mark_i] != ESP_PH_DOT && ids[mark_i] != ESP_PH_QUEST && ids[mark_i] != ESP_PH_EXCL) mark_i++; ask = ids[mark_i] == ESP_PH_QUEST; exc = ids[mark_i] == ESP_PH_EXCL; }
            const int8_t *cx = (const int8_t *)q + kt_cx;
            const float a = ask ? kt_cxs[0] : 0.0f, b = exc ? kt_cxs[1] : 0.0f;
            const float n0 = t < 32 ? (1.0f - (float)t * 0.03125f) * kt_cxs[2] : 0.0f;
            const float n1 = L - 1 - t < 32 ? (1.0f - (float)(L - 1 - t) * 0.03125f) * kt_cxs[3] : 0.0f;
#if KT_CTX > 2
            const float n5 = ask && mark_i - t < 16 ? (1.0f - (float)(mark_i - t) * 0.0625f) * kt_cxs[5] : 0.0f;
            for (int c = 0; c < D; c++) r[c] += (float)cx[5 * D + c] * n5;
#endif
            for (int c = 0; c < D; c++) { r[c] += (float)cx[c] * a + (float)cx[D + c] * b + (float)cx[2 * D + c] * n0 + (float)cx[3 * D + c] * n1; if (go) r[c] += mu[c] * ((float)cx[4 * D + c] * kt_cxs[4]); else mu[c] += r[c]; }
#endif
        }
        if (!go) { i++; if (i == L) { const float n = f_recip((float)L); for (int c = 0; c < D; c++) mu[c] *= n; } continue; }
        in += m; const int n = push(&kt_enc, &R, x, m, D, L);
        for (int j = 0; j < n && out < L; j++, out++) {
            const float *r = x + j * D; float ld, a = 1e-20f; lin(&g_wk, &kt_dur, r, 1, D, &ld, 1); const float d0 = f_exp(ld) - 1.0f;
            const int v = f_round(d0 * g_dur_scale);
            int dv = v < 0 ? 0 : v > 255 ? 255 : v; if (dv == 0 && d0 >= 1.0f) dv = 1;
            dur[out] = (uint8_t)dv;
            for (int c = 0; c < D; c++) { const float b = f_abs(r[c]); if (b > a) a = b; }
            g_es[out] = a * (1.0f / 127.0f); a = 127.0f * f_recip(a);
            for (int c = 0; c < D; c++) g_enc[out * D + c] = (int8_t)f_round(r[c] * a);
        }
    }
}

void kt_set_speed(float speed) { g_dur_scale = (speed > 0.1f && speed < 8.0f) ? (1.0f / speed) : 1.0f; }
void kt_init(void) {
    static int ready;
    if (!ready) {
        unpack_all();
        tables();
#if defined(OPT_NEON_EXACT_DSP)
        g_npcache = 0;
        const kt_stack *stacks[3] = {&kt_enc, &kt_a, &kt_d};
        const int dims[3] = {KT_DP, KT_DA, KT_DD};
        for (int si = 0; si < 3; si++) {
            const kt_stack *S = stacks[si]; const int D = dims[si];
            for (int pi = 0; pi < S->n; pi++) {
                const kt_pass *p = S->p + pi; const int k = p->k;
                const uint8_t *q = kt_ram + p->t;
                const int8_t *g = (const int8_t *)q + D, *bi = g + D, *re = bi + D, *w = re + D;
                kt_pass_cache *pc = &g_pcache[g_npcache++];
                pc->t_key = p->t; pc->D = (uint16_t)D; pc->k = (uint8_t)k;
                for (int i = 0; i < D; i++) {
                    pc->ts[i] = scale(p->t, i) * p->dss;
                    pc->gs[i] = (float)g[i] * p->gs;
                    pc->bs[i] = (float)bi[i] * p->bs;
                    pc->rs[i] = (float)re[i] * p->rs;
                    for (int n = 0; n < k; n++) pc->wt[n * D + i] = (float)w[i * k + n];
                }
            }
        }
#elif defined(OPT_DWCONV_T)
        uint32_t off = 0; g_ndwmap = 0;
        const kt_stack *stacks[3] = {&kt_enc, &kt_a, &kt_d};
        const int dims[3] = {KT_DP, KT_DA, KT_DD};
        for (int si = 0; si < 3; si++) {
            const kt_stack *S = stacks[si]; const int D = dims[si];
            for (int pi = 0; pi < S->n; pi++) {
                const kt_pass *p = S->p + pi; const int k = p->k;
                const int8_t *w = (const int8_t *)kt_ram + p->t + 4 * D;
                int8_t *dst = g_dw_t + off;
                g_dwmap[g_ndwmap].t = p->t; g_dwmap[g_ndwmap].off = off; g_ndwmap++;
                for (int i = 0; i < D; i++) for (int n = 0; n < k; n++) dst[n * D + i] = w[i * k + n];
                off += (uint32_t)(k * D);
            }
        }
#endif
#ifdef OPT_BATCH_SYNTH
        for (int k = 0; k < KT_NC; k++) g_bscale_pre[k] = scale(KT_BSCALE, k);
#endif
#if defined(OPT_PREUNPACK) && defined(OPT_CACHE_SB)
        g_sb_used = 0;
        const kt_lin *all_lins[48];
        int n_all = 0;
        const kt_stack *stks[3] = {&kt_enc, &kt_a, &kt_d};
        for (int si = 0; si < 3; si++) {
            int max_u = 0;
            for (int pi = 0; pi < stks[si]->n; pi++) if (stks[si]->p[pi].u > max_u) max_u = stks[si]->p[pi].u;
            for (int u = 0; u <= max_u; u++) { all_lins[n_all++] = &stks[si]->up[u]; all_lins[n_all++] = &stks[si]->dn[u]; }
        }
        all_lins[n_all++] = &kt_dur; all_lins[n_all++] = &kt_fin; all_lins[n_all++] = &kt_pit;
        all_lins[n_all++] = &kt_cin; all_lins[n_all++] = &kt_out;
        all_lins[n_all++] = &kt_BH;  all_lins[n_all++] = &kt_BN;  all_lins[n_all++] = &kt_BP;
        for (int li = 0; li < n_all; li++) {
            const kt_lin *ln = all_lins[li];
            kt_wmap *wm = (kt_wmap *)find_wmap(ln->w);
            if (g_sb_used + ln->out + 16 > KT_SB_CAP) { KT_FATAL("FATAL: KT_SB_CAP\n"); }
            uint32_t off = (g_sb_used + 3u) & ~3u;
            wm->sb_off = off;
            const int hs = (ln->s != KT_NO_SCALE), hb = (ln->bs != 0.0f);
            for (int o = 0; o < ln->out; o++) {
                g_ws_pool[off + o] = hs ? scale(ln->s, o) * ln->ss : ln->ss;
                g_bs_pool[off + o] = hb ? (float)(int8_t)kt_ram[ln->b + o] * ln->bs : 0.0f;
            }
            g_sb_used = off + (uint32_t)ln->out;
        }
#endif
        ready = 1;
    }
}

int kt_ids(const uint8_t *ids, int L, uint32_t seed, kt_sink out, void *user) {
    static uint8_t dur[KT_MAX_TOK];
    static float xa[KW * (KT_DP + 4)], za[KW * MX(KT_DA, KT_DP + 4)], xd[KW * KT_DD];
    static float f[(KW + 1) * NF], g[KW * NF], C[KW * KT_NC], qa[(KT_F / 2 + 3) * KT_DA], lr[LR_SZ];
    static uint8_t vr[LR_SZ];
    static kt_job job[2];
    kt_init(); if (L < 2 || L > KT_MAX_TOK) return -1;
    encode(ids, L, dur); int T2 = 0; for (int i = 0; i < L; i++) T2 += dur[i];
    if (T2 < 8) return -2;
    const int T = 2 * T2, J = T + 1, F2 = KT_F / 2;
    kt_run ra = {g_hist, {0}, {0}}, rd = {g_hist + KT_HISTA * KT_DA, {0}, {0}};
    memset(g_hist, 0, sizeof g_hist); memset(g_ola, 0, sizeof g_ola); memset(f, 0, sizeof f);
    memset(&Q, 0, sizeof Q); Q.rs = seed ? seed : 1u; Q.T = T; Q.n = T * HOP;
#ifdef KT_ZH
    Q.rest = 0;
#else
    Q.rest = mark(ids[L - 2]) ? KT_REST * HOP : 0;
#endif
    Q.out = out; Q.user = user;
    int tok = 0, r = 0, in2 = 0, a_in = 0, a_out = 0, qn = 0, d_in = 0, d_out = 0, jb = 0;
    job[0].n = job[1].n = 0; job[0].j = 0;
    while (d_out < J) {
        int real = 0;
        for (; real < F2 && in2 + real < T2; real++) {
            float *u = xa + real * (KT_DP + 4); while (r >= dur[tok]) { tok++; r = 0; }
            const float ln = (float)dur[tok], rel = (float)r + 0.5f, q = f_recip(ln), s = g_es[tok];
            const int8_t *e = g_enc + tok * KT_DP; for (int c = 0; c < KT_DP; c++) u[c] = (float)e[c] * s;
            u[KT_DP] = rel * q; u[KT_DP + 1] = 1.0f - rel * q; u[KT_DP + 2] = f_log(ln) * (1.0f / 3.0f); u[KT_DP + 3] = rel < ln * 0.5f ? 1.0f : 0.0f; r++;
        }
        memset(za, 0, sizeof za); if (real) lin(&g_wk, &kt_fin, xa, real, KT_DP + 4, za, KT_DA);
        in2 += F2; int na = push(&kt_a, &ra, za, F2, KT_DA, T2); if (na > T2 - a_in) na = T2 - a_in;
        if (na > 0) {
            float pv[4 * KW]; memcpy(qa + qn * KT_DA, za, (size_t)(na * KT_DA) * sizeof(float));
            lin(&g_wk, &kt_pit, za, na, KT_DA, pv, 4);
            for (int k = 0; k < 2 * na; k++) { const int t = 2 * a_in + k; lr[t & (LR_SZ - 1)] = pv[2 * k]; vr[t & (LR_SZ - 1)] = pv[2 * k + 1] > 0.0f; }
            a_in += na; qn += na;
        }
        na = a_in == T2 ? qn : qn - 1; if (na > F2) na = F2;
        int nn = 0, rows = 0;
        for (int k = 0; k < 2 * na; k++) {
            const int t = 2 * a_out + k; float *v = f + (1 + nn) * NF, lf = lr[t & (LR_SZ - 1)]; const int on = vr[t & (LR_SZ - 1)]; nn++;
            if (on) {
                static const uint8_t K5[5] = {1, 3, 4, 3, 1}; float a = 0.0f, b = 0.0f;
                for (int q = -2; q <= 2; q++) if (t + q >= 0 && t + q < T && vr[(t + q) & (LR_SZ - 1)]) { a += (float)K5[q + 2] * lr[(t + q) & (LR_SZ - 1)]; b += (float)K5[q + 2]; }
                lf = a * f_recip(b);
            }
            hz[t & (HZ_SZ - 1)] = 200.0f * f_exp(lf * 0.693147182f); vu[t & (HZ_SZ - 1)] = (uint8_t)on;
            memcpy(v, qa + (k >> 1) * KT_DA, KT_DA * sizeof(float)); v[KT_DA] = k & 1 ? 1.0f : -1.0f; v[KT_DA + 1] = (float)on;
            for (int w = 0; w < KT_NW / 2; w++) { float s = 0.0f, c = 0.0f; if (on) f_sincos(lf * (float)(w + 1) * 1.57079633f, &s, &c); v[KT_DA + 2 + w] = s; v[KT_DA + 2 + KT_NW / 2 + w] = c; }
        }
        if (nn) {
            if (a_out == 0) memcpy(f, f + NF, NF * sizeof(float));
            a_out += na; qn -= na; memmove(qa, qa + na * KT_DA, (size_t)(qn * KT_DA) * sizeof(float));
            for (int k = 0; k < nn; k++, rows++) for (int i = 0; i < NF; i++) g[rows * NF + i] = 0.5f * (f[k * NF + i] + f[(k + 1) * NF + i]);
            memcpy(f, f + nn * NF, NF * sizeof(float)); if (a_out == T2) { memcpy(g + rows * NF, f, NF * sizeof(float)); rows++; }
            lin(&g_wk, &kt_cin, g, rows, NF, xd, KT_DD);
        }
        d_in += rows; if (d_in >= J && rows < KT_F) { memset(xd + rows * KT_DD, 0, (size_t)((KT_F - rows) * KT_DD) * sizeof(float)); rows = KT_F; }
        if (!rows) continue;
        int nd = push(&kt_d, &rd, xd, rows, KT_DD, J); if (nd > J - d_out) nd = J - d_out;
        if (nd <= 0) continue;
        lin(&g_wk, &kt_out, xd, nd, KT_DD, C, KT_NC);
        kt_job *q = job + jb; memcpy(q->C + q->n * KT_NC, C, (size_t)(nd * KT_NC) * sizeof(float));
        q->n += nd; d_out += nd; q->last = d_out == J; const int keep = q->last ? 0 : q->n & 1;
        kt_job *nx = job + (jb ^ 1);
        q->n -= keep; nx->j = q->j + q->n; nx->n = keep;
        if (keep) memcpy(nx->C, q->C + q->n * KT_NC, KT_NC * sizeof(float));
        synth_job(q);
        jb ^= 1;
    }
    return Q.done;
}

#ifndef KT_ZH
static void questions(uint8_t *p, int n) {
    static const char T[] = "1\x1b\x2d\x18\0" "1\x1b\x25\x29\0" "1\x1b\x28\x18\x2b\0" "1\x1b\x09\x28\0" "1\x0e\x19\x32\0" "1\x0e\x09\x2c\0" "2\x1b\x25\x14\0" "3\x1d\x14\x0b\0" "3\x17\x15\x2c\0" "3\x0a\x2d\x18\0";
    int st = 1, wh = 0;
    for (int i = 0; i < n;) {
        const int v = p[i++];
        if (v == ESP_PH_DOT || v == ESP_PH_QUEST || v == ESP_PH_EXCL) { if (v == ESP_PH_QUEST && wh) p[i - 1] = ESP_PH_DOT; st = 1; wh = 0; }
        else if (v >= ESP_PH_COMMA && v < ESP_PH_QUEST) { st = 1; wh &= 1; }
        else if (v > ESP_PH_QUEST) {
            char w[8]; int k = 0; for (i--; i < n && p[i] > ESP_PH_QUEST; i++) if (p[i] != 48 && p[i] != 49 && k < 7) w[k++] = (char)p[i];
            if (!st) continue; w[k] = 0; st = 0;
            for (const char *t = T; *t; t += strlen(t) + 1) {
                const int m = (int)strlen(t + 1), c = *t - '0';
                if (memcmp(w, t + 1, (size_t)m) || !(k == m || (c < 3 && k == m + 1 && w[m] == (w[m - 1] == 24 ? 23 : 28)))) continue;
                if (c == 3) st = 1; else wh = c;
            }
        }
    }
}
#endif

int kt_say(const char *text, uint32_t seed, kt_sink out, void *user) {
    static uint8_t ids[1024];
#ifdef KT_ZH
    int n = zh_g2p_text_to_ids(text, ids, (int)sizeof ids), a = 1, tot = 0;
#else
    int n = esp_g2p_text_to_ids(text, ids, (int)sizeof ids, NULL), a = 1, tot = 0;
#endif
    if (n < 3) return -1;
    n--;
#ifndef KT_ZH
    if (!mark(ids[n - 1])) ids[n++] = ESP_PH_DOT;
#if KT_CTX
    questions(ids, n);
#endif
#endif
    while (a < n) {
        int e = n; uint8_t pc[KT_MAX_TOK];
        if (n - a > KT_MAX_TOK - 2) {
            e = a + KT_MAX_TOK - 2; int f = 0, c = 0, s = 0;
            for (int i = a + 20; i < e; i++) { if (ids[i] == ESP_PH_DOT || ids[i] == ESP_PH_QUEST || ids[i] == ESP_PH_EXCL) f = i + 1; if (ids[i] >= ESP_PH_COMMA && ids[i] <= ESP_PH_QUEST) c = i + 1; if (ids[i] == ESP_PH_SPACE) s = i + 1; }
            e = f ? f : c ? c : s ? s : e;
        }
        pc[0] = 0; memcpy(pc + 1, ids + a, (size_t)(e - a)); pc[e - a + 1] = 0;
        const int r = kt_ids(pc, e - a + 2, seed + (uint32_t)a, out, user);
        if (r < 0) return tot ? tot : r;
        tot += r; a = e; while (a < n && ids[a] == ESP_PH_SPACE) a++;
    }
    return tot;
}
