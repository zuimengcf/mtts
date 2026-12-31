/* Deterministic float32 math and 1024-pt radix-4 FFT for anytts-zh.
 * Zero libm, bit-exact across ARM64, x86-64, and WASM under -ffp-contract=off. */
#ifdef OPT_NEON_EXACT_DSP
#include <arm_neon.h>
#endif

static float f_abs(float x) { return x < 0 ? -x : x; }
static float f_rsqrt(float x) { union { float f; uint32_t u; } v; v.f = x; v.u = 0x5F3759DFu - (v.u >> 1); float y = v.f, h = 0.5f * x; for (int i = 0; i < 3; i++) y = y * (1.5f - h * y * y); return y; }
static float f_recip(float x) { union { float f; uint32_t u; } v; v.f = x; v.u = 0x7EF311C7u - v.u; float y = v.f; for (int i = 0; i < 3; i++) y = y * (2.0f - x * y); return y; }
static int f_round(float x) { union { float f; int32_t i; } v; v.f = x + 12582912.0f; return v.i - 0x4B400000; }
static inline float f_exp(float x) {
    const float kf = x * 1.44269504f; const int k = f_round(kf); const float r = (kf - (float)k) * 0.693147182f;
    const float p = 1.0f + r * (1.0f + r * (0.5f + r * (0.166666672f + r * (0.0416666679f + r * 0.00833333377f))));
    union { float f; uint32_t u; } v; v.u = (uint32_t)(k + 127) << 23; return p * v.f;
}
static float f_log(float x) {
    union { float f; uint32_t u; } v; v.f = x; int e = (int)((v.u >> 23) & 0xFF) - 127; v.u = (v.u & 0x007FFFFFu) | 0x3F800000u; float m = v.f; if (m > 1.41421356f) { m *= 0.5f; e++; }
    float t = (m - 1.0f) * f_recip(m + 1.0f), t2 = t * t;
    return 2.0f * t * (1.0f + t2 * (0.333333343f + t2 * (0.2f + t2 * (0.142857149f + t2 * 0.111111112f)))) + (float)e * 0.693147182f;
}

static float g_sin[1024 + 257];
static inline float s32(uint32_t p) { const float *t = g_sin + (p >> 22); const float a = t[0]; return a + (t[1] - a) * ((float)(p & 0x3FFFFFu) * 2.38418579e-7f); }
static void f_sincos(float x, float *s, float *c) { const int32_t p = f_round(x * 10430.3784f); *s = s32((uint32_t)p << 16); *c = s32(((uint32_t)p << 16) + 0x40000000u); }

#ifdef OPT_SCALE_LUT
static float g_scale_lut[256] __attribute__((aligned(16)));
#endif

#if defined(OPT_FFTN_OPT) || defined(OPT_NEON_EXACT_DSP)
static float g_tw_r[3][340] __attribute__((aligned(16)));
static float g_tw_i[3][340] __attribute__((aligned(16)));
static uint16_t g_rv[NFFT] __attribute__((aligned(16)));
#endif

#define GELU_N 768
/* +2 guards idx==GELU_N safe lookup without branch */
static float g_gelu[GELU_N + 2] __attribute__((aligned(16)));
#ifdef OPT_NEON_EXACT_DSP
static float g_gelu_d[GELU_N + 2] __attribute__((aligned(16)));
#endif
static float g_win[WIN] __attribute__((aligned(16)));

static inline float f_gelu(float u) {
    if (u >= 6.0f) return u;
    if (u <= -6.0f) return 0.0f;
    const float t = (u + 6.0f) * 64.0f;
    const int i = (int)t;
    const float a = g_gelu[i];
    return a + (t - (float)i) * (g_gelu[i + 1] - a);
}

static void tables(void) {
    for (int i = 0; i <= 256; i++) {
        const float x = (float)i * 0.00613592315f, y = x * x;
        const float s = x * (1.0f + y * (-0.166666672f + y * (0.00833333377f + y * (-0.000198412701f + y * 2.75573188e-6f))));
        g_sin[i] = g_sin[1024 + i] = s; g_sin[512 - i] = s; g_sin[512 + i] = -s; if (i) g_sin[1024 - i] = -s;
    }
    g_sin[1024] = 0.0f;
    for (int i = 0; i < WIN; i++) g_win[i] = 0.5f - 0.5f * s32((uint32_t)((uint64_t)i * 4294967296ull / WIN) + 0x40000000u);
    for (int i = 0; i <= GELU_N; i++) {
        const float u = -6.0f + (float)i * 0.015625f, z = 0.797884561f * (u + 0.044715f * u * u * u);
        float e = z > 9.0f ? 1.0f : 0.0f;
        if (z <= 9.0f && z > -30.0f) { const float q = f_exp(2.0f * z); e = q * f_recip(q + 1.0f); }
        g_gelu[i] = u * e;
    }
    g_gelu[GELU_N + 1] = g_gelu[GELU_N];
#ifdef OPT_NEON_EXACT_DSP
    for (int i = 0; i < GELU_N; i++) g_gelu_d[i] = g_gelu[i + 1] - g_gelu[i];
    g_gelu_d[GELU_N] = 0.0f; g_gelu_d[GELU_N + 1] = 0.0f;
#endif
#ifdef OPT_SCALE_LUT
    for (int i = 0; i < 256; i++) g_scale_lut[i] = f_exp((float)(i ^ 128) * -0.0288811325f);
#endif
#if defined(OPT_FFTN_OPT) || defined(OPT_NEON_EXACT_DSP)
    for (int i = 0; i < NFFT; i++) {
        int j = 0, v = i;
        for (int d = 0; d < 5; d++) { j = j << 2 | (v & 3); v >>= 2; }
        g_rv[i] = (uint16_t)j;
    }
    int off = 0;
    for (int len = 16; len <= NFFT; len <<= 2) {
        const int q = len >> 2, st = NFFT / len;
        for (int k = 0; k < q; k++) {
            g_tw_r[0][off + k] = g_sin[k * st + 256];       g_tw_i[0][off + k] = -g_sin[k * st];
            g_tw_r[1][off + k] = g_sin[2 * k * st + 256];   g_tw_i[1][off + k] = -g_sin[2 * k * st];
            g_tw_r[2][off + k] = g_sin[3 * k * st + 256];   g_tw_i[2][off + k] = -g_sin[3 * k * st];
        }
        off += q;
    }
#endif
}

static float g_fr[NFFT] __attribute__((aligned(16))), g_fi[NFFT] __attribute__((aligned(16)));

#ifdef OPT_NEON_EXACT_DSP
static void fftn(float * __restrict re, float * __restrict im) {
    for (int i = 0; i < NFFT; i++) {
        const int j = g_rv[i];
        if (j > i) { float t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t; }
    }
    /* Stage 0: len=4, deinterleave 4x with ld4q/st4q (add/sub only -> exact!) */
    for (int i = 0; i < NFFT; i += 16) {
        float32x4x4_t a = vld4q_f32(re + i), b = vld4q_f32(im + i);
        float32x4_t t0r = vaddq_f32(a.val[0], a.val[2]), t0i = vaddq_f32(b.val[0], b.val[2]);
        float32x4_t t1r = vsubq_f32(a.val[0], a.val[2]), t1i = vsubq_f32(b.val[0], b.val[2]);
        float32x4_t t2r = vaddq_f32(a.val[1], a.val[3]), t2i = vaddq_f32(b.val[1], b.val[3]);
        float32x4_t t3r = vsubq_f32(a.val[1], a.val[3]), t3i = vsubq_f32(b.val[1], b.val[3]);
        a.val[0] = vaddq_f32(t0r, t2r); b.val[0] = vaddq_f32(t0i, t2i);
        a.val[2] = vsubq_f32(t0r, t2r); b.val[2] = vsubq_f32(t0i, t2i);
        a.val[1] = vaddq_f32(t1r, t3i); b.val[1] = vsubq_f32(t1i, t3r);
        a.val[3] = vsubq_f32(t1r, t3i); b.val[3] = vaddq_f32(t1i, t3r);
        vst4q_f32(re + i, a); vst4q_f32(im + i, b);
    }
    int off = 0;
    for (int len = 16; len <= NFFT; len <<= 2) {
        const int q = len >> 2;
        const float * __restrict w1r_p = g_tw_r[0] + off, * __restrict w1i_p = g_tw_i[0] + off;
        const float * __restrict w2r_p = g_tw_r[1] + off, * __restrict w2i_p = g_tw_i[1] + off;
        const float * __restrict w3r_p = g_tw_r[2] + off, * __restrict w3i_p = g_tw_i[2] + off;
        for (int base = 0; base < NFFT; base += len) {
            float * __restrict pr0 = re + base, * __restrict pi0 = im + base;
            for (int k = 0; k < q; k += 4) {
                float32x4_t w1r = vld1q_f32(w1r_p + k), w1i = vld1q_f32(w1i_p + k);
                float32x4_t w2r = vld1q_f32(w2r_p + k), w2i = vld1q_f32(w2i_p + k);
                float32x4_t w3r = vld1q_f32(w3r_p + k), w3i = vld1q_f32(w3i_p + k);
                float32x4_t a0r = vld1q_f32(pr0 + k),         a0i = vld1q_f32(pi0 + k);
                float32x4_t x1r = vld1q_f32(pr0 + k + q),     x1i = vld1q_f32(pi0 + k + q);
                float32x4_t x2r = vld1q_f32(pr0 + k + 2 * q), x2i = vld1q_f32(pi0 + k + 2 * q);
                float32x4_t x3r = vld1q_f32(pr0 + k + 3 * q), x3i = vld1q_f32(pi0 + k + 3 * q);
                /* Bit-exact IEEE-754 separate mul + sub/add (matches scalar -ffp-contract=off) */
                float32x4_t b1r = vsubq_f32(vmulq_f32(x1r, w1r), vmulq_f32(x1i, w1i));
                float32x4_t b1i = vaddq_f32(vmulq_f32(x1r, w1i), vmulq_f32(x1i, w1r));
                float32x4_t b2r = vsubq_f32(vmulq_f32(x2r, w2r), vmulq_f32(x2i, w2i));
                float32x4_t b2i = vaddq_f32(vmulq_f32(x2r, w2i), vmulq_f32(x2i, w2r));
                float32x4_t b3r = vsubq_f32(vmulq_f32(x3r, w3r), vmulq_f32(x3i, w3i));
                float32x4_t b3i = vaddq_f32(vmulq_f32(x3r, w3i), vmulq_f32(x3i, w3r));
                float32x4_t t0r = vaddq_f32(a0r, b2r), t0i = vaddq_f32(a0i, b2i);
                float32x4_t t1r = vsubq_f32(a0r, b2r), t1i = vsubq_f32(a0i, b2i);
                float32x4_t t2r = vaddq_f32(b1r, b3r), t2i = vaddq_f32(b1i, b3i);
                float32x4_t t3r = vsubq_f32(b1r, b3r), t3i = vsubq_f32(b1i, b3i);
                vst1q_f32(pr0 + k,         vaddq_f32(t0r, t2r)); vst1q_f32(pi0 + k,         vaddq_f32(t0i, t2i));
                vst1q_f32(pr0 + k + 2 * q, vsubq_f32(t0r, t2r)); vst1q_f32(pi0 + k + 2 * q, vsubq_f32(t0i, t2i));
                vst1q_f32(pr0 + k + q,     vaddq_f32(t1r, t3i)); vst1q_f32(pi0 + k + q,     vsubq_f32(t1i, t3r));
                vst1q_f32(pr0 + k + 3 * q, vsubq_f32(t1r, t3i)); vst1q_f32(pi0 + k + 3 * q, vaddq_f32(t1i, t3r));
            }
        }
        off += q;
    }
}
#elif defined(OPT_FFTN_OPT)
static void fftn(float * __restrict re, float * __restrict im) {
    for (int i = 0; i < NFFT; i++) {
        const int j = g_rv[i];
        if (j > i) { float t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t; }
    }
    for (int i = 0; i < NFFT; i += 4) {
        float * __restrict pr = re + i, * __restrict pi = im + i;
        const float a0r = pr[0], a0i = pi[0], b1r = pr[1], b1i = pi[1], b2r = pr[2], b2i = pi[2], b3r = pr[3], b3i = pi[3];
        const float t0r = a0r + b2r, t0i = a0i + b2i, t1r = a0r - b2r, t1i = a0i - b2i;
        const float t2r = b1r + b3r, t2i = b1i + b3i, t3r = b1r - b3r, t3i = b1i - b3i;
        pr[0] = t0r + t2r; pi[0] = t0i + t2i; pr[2] = t0r - t2r; pi[2] = t0i - t2i;
        pr[1] = t1r + t3i; pi[1] = t1i - t3r; pr[3] = t1r - t3i; pi[3] = t1i + t3r;
    }
    int off = 0;
    for (int len = 16; len <= NFFT; len <<= 2) {
        const int q = len >> 2;
        const float * __restrict w1r_p = g_tw_r[0] + off, * __restrict w1i_p = g_tw_i[0] + off;
        const float * __restrict w2r_p = g_tw_r[1] + off, * __restrict w2i_p = g_tw_i[1] + off;
        const float * __restrict w3r_p = g_tw_r[2] + off, * __restrict w3i_p = g_tw_i[2] + off;
        for (int base = 0; base < NFFT; base += len) {
            float * __restrict pr0 = re + base, * __restrict pi0 = im + base;
            for (int k = 0; k < q; k++) {
                const float w1r = w1r_p[k], w1i = w1i_p[k], w2r = w2r_p[k], w2i = w2i_p[k], w3r = w3r_p[k], w3i = w3i_p[k];
                const float a0r = pr0[k], a0i = pi0[k], x1r = pr0[k + q], x1i = pi0[k + q];
                const float x2r = pr0[k + 2 * q], x2i = pi0[k + 2 * q], x3r = pr0[k + 3 * q], x3i = pi0[k + 3 * q];
                const float b1r = x1r * w1r - x1i * w1i, b1i = x1r * w1i + x1i * w1r;
                const float b2r = x2r * w2r - x2i * w2i, b2i = x2r * w2i + x2i * w2r;
                const float b3r = x3r * w3r - x3i * w3i, b3i = x3r * w3i + x3i * w3r;
                const float t0r = a0r + b2r, t0i = a0i + b2i, t1r = a0r - b2r, t1i = a0i - b2i;
                const float t2r = b1r + b3r, t2i = b1i + b3i, t3r = b1r - b3r, t3i = b1i - b3i;
                pr0[k] = t0r + t2r; pi0[k] = t0i + t2i; pr0[k + 2 * q] = t0r - t2r; pi0[k + 2 * q] = t0i - t2i;
                pr0[k + q] = t1r + t3i; pi0[k + q] = t1i - t3r; pr0[k + 3 * q] = t1r - t3i; pi0[k + 3 * q] = t1i + t3r;
            }
        }
        off += q;
    }
}
#else
static void fftn(float *re, float *im) {
    static uint16_t rv[NFFT]; if (!rv[1]) for (int i = 0; i < NFFT; i++) { int j = 0, v = i; for (int d = 0; d < 5; d++) { j = j << 2 | (v & 3); v >>= 2; } rv[i] = (uint16_t)j; }
    for (int i = 0; i < NFFT; i++) { const int j = rv[i]; if (j > i) { float t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t; } }
    for (float *pr = re, *pi = im; pr < re + NFFT; pr += 4, pi += 4) {
        const float a0r = pr[0], a0i = pi[0], b1r = pr[1], b1i = pi[1], b2r = pr[2], b2i = pi[2], b3r = pr[3], b3i = pi[3], t0r = a0r + b2r, t0i = a0i + b2i, t1r = a0r - b2r, t1i = a0i - b2i, t2r = b1r + b3r, t2i = b1i + b3i, t3r = b1r - b3r, t3i = b1i - b3i;
        pr[0] = t0r + t2r; pi[0] = t0i + t2i; pr[2] = t0r - t2r; pi[2] = t0i - t2i; pr[1] = t1r + t3i; pi[1] = t1i - t3r; pr[3] = t1r - t3i; pi[3] = t1i + t3r;
    }
    for (int len = 16; len <= NFFT; len <<= 2) {
        const int q = len >> 2, st = NFFT / len;
        for (int k = 0; k < q; k++) {
            const float w1r = g_sin[k * st + 256], w1i = -g_sin[k * st], w2r = g_sin[2 * k * st + 256], w2i = -g_sin[2 * k * st], w3r = g_sin[3 * k * st + 256], w3i = -g_sin[3 * k * st];
            for (float *pr = re + k, *pi = im + k; pr < re + NFFT; pr += len, pi += len) {
                const float a0r = pr[0], a0i = pi[0], x1r = pr[q], x1i = pi[q], x2r = pr[2 * q], x2i = pi[2 * q], x3r = pr[3 * q], x3i = pi[3 * q];
                const float b1r = x1r * w1r - x1i * w1i, b1i = x1r * w1i + x1i * w1r, b2r = x2r * w2r - x2i * w2i, b2i = x2r * w2i + x2i * w2r, b3r = x3r * w3r - x3i * w3i, b3i = x3r * w3i + x3i * w3r;
                const float t0r = a0r + b2r, t0i = a0i + b2i, t1r = a0r - b2r, t1i = a0i - b2i, t2r = b1r + b3r, t2i = b1i + b3i, t3r = b1r - b3r, t3i = b1i - b3i;
                pr[0] = t0r + t2r; pi[0] = t0i + t2i; pr[2 * q] = t0r - t2r; pi[2 * q] = t0i - t2i; pr[q] = t1r + t3i; pi[q] = t1i - t3r; pr[3 * q] = t1r - t3i; pi[3 * q] = t1i + t3r;
            }
        }
    }
}
#endif

static void split2(float *Ar, float *Ai, float *Br, float *Bi) {
    for (int k = 0; k < NB; k++) {
        const int m = (NFFT - k) & (NFFT - 1);
        const float zr = g_fr[k], zi = g_fi[k], cr = g_fr[m], ci = -g_fi[m];
        if (Ar) { Ar[k] = 0.5f * (zr + cr); Br[k] = 0.5f * (zi - ci); }
        Ai[k] = 0.5f * (zi + ci); Bi[k] = -0.5f * (zr - cr);
    }
}
static void join2(const float *Ar, const float *Ai, const float *Br, const float *Bi) {
#if defined(OPT_FFTN_OPT) || defined(OPT_NEON_EXACT_DSP)
    if (!Ai) {
        g_fr[0] = Ar[0]; g_fi[0] = Br[0];
        g_fr[NB - 1] = Ar[NB - 1]; g_fi[NB - 1] = Br[NB - 1];
        for (int k = 1; k < NB - 1; k++) {
            const float ar = Ar[k], br = Br[k];
            g_fr[k] = ar; g_fi[k] = br;
            g_fr[NFFT - k] = ar; g_fi[NFFT - k] = br;
        }
    } else {
        g_fr[0] = Ar[0]; g_fi[0] = Br[0];
        g_fr[NB - 1] = Ar[NB - 1]; g_fi[NB - 1] = Br[NB - 1];
        for (int k = 1; k < NB - 1; k++) {
            const float ar = Ar[k], ai = Ai[k], br = Br[k], bi = Bi[k];
            g_fr[k] = ar - bi; g_fi[k] = ai + br;
            g_fr[NFFT - k] = ar + bi; g_fi[NFFT - k] = br - ai;
        }
    }
#else
    for (int k = 0; k < NFFT; k++) {
        const int m = k < NB ? k : NFFT - k;
        float ai = 0.0f, bi = 0.0f;
        if (Ai && m && m < NB - 1) { ai = k < NB ? Ai[m] : -Ai[m]; bi = k < NB ? Bi[m] : -Bi[m]; }
        g_fr[k] = Ar[m] - bi; g_fi[k] = ai + Br[m];
    }
#endif
    fftn(g_fi, g_fr);
}

#ifdef OPT_NEON_EXACT_DSP
/* Bit-exact 4-wide NEON f_exp (matches scalar f_exp bit-for-bit under -ffp-contract=off) */
static inline float32x4_t vf_exp4_exact(float32x4_t x) {
    const float32x4_t log2e = vdupq_n_f32(1.44269504f);
    const float32x4_t ln2   = vdupq_n_f32(0.693147182f);
    const float32x4_t magic = vdupq_n_f32(12582912.0f);
    const int32x4_t   bias  = vdupq_n_s32(0x4B400000);
    float32x4_t kf = vmulq_f32(x, log2e);
    int32x4_t k = vsubq_s32(vreinterpretq_s32_f32(vaddq_f32(kf, magic)), bias);
    float32x4_t r = vmulq_f32(vsubq_f32(kf, vcvtq_f32_s32(k)), ln2);
    float32x4_t p = vaddq_f32(vdupq_n_f32(0.0416666679f), vmulq_f32(r, vdupq_n_f32(0.00833333377f)));
    p = vaddq_f32(vdupq_n_f32(0.166666672f), vmulq_f32(r, p));
    p = vaddq_f32(vdupq_n_f32(0.5f), vmulq_f32(r, p));
    p = vaddq_f32(vdupq_n_f32(1.0f), vmulq_f32(r, p));
    p = vaddq_f32(vdupq_n_f32(1.0f), vmulq_f32(r, p));
    int32x4_t e = vshlq_n_s32(vaddq_s32(k, vdupq_n_s32(127)), 23);
    return vmulq_f32(p, vreinterpretq_f32_s32(e));
}

static inline float32x4_t vs32_4_exact(uint32x4_t p) {
    uint32x4_t idx = vshrq_n_u32(p, 22);
    uint32_t ii[4]; vst1q_u32(ii, idx);
    float32x4_t a = {g_sin[ii[0]],   g_sin[ii[1]],   g_sin[ii[2]],   g_sin[ii[3]]};
    float32x4_t b = {g_sin[ii[0]+1], g_sin[ii[1]+1], g_sin[ii[2]+1], g_sin[ii[3]+1]};
    float32x4_t frac = vmulq_f32(vcvtq_f32_u32(vandq_u32(p, vdupq_n_u32(0x3FFFFFu))), vdupq_n_f32(2.38418579e-7f));
    return vaddq_f32(a, vmulq_f32(vsubq_f32(b, a), frac));
}

static inline void vf_sincos4_exact(float32x4_t x, float32x4_t *s_out, float32x4_t *c_out) {
    const float32x4_t magic = vdupq_n_f32(12582912.0f);
    const int32x4_t   bias  = vdupq_n_s32(0x4B400000);
    int32x4_t p = vsubq_s32(vreinterpretq_s32_f32(vaddq_f32(vmulq_f32(x, vdupq_n_f32(10430.3784f)), magic)), bias);
    uint32x4_t p16 = vshlq_n_u32(vreinterpretq_u32_s32(p), 16);
    *s_out = vs32_4_exact(p16);
    *c_out = vs32_4_exact(vaddq_u32(p16, vdupq_n_u32(0x40000000u)));
}
#endif

