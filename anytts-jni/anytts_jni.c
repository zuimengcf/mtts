/* anytts-zh 的 JNI 薄壳（mtts 引擎接入用）。
 *
 * 上游 anytts-zh 是纯 C99 全局状态引擎（kt_init/kt_say），没有句柄概念：
 * 所以这里只导出一次性 init + 一次合成，Kotlin 侧用互斥锁串行调用。
 *
 * 对应 Kotlin：com.mtts.app.engine.AnyttsNative
 * 上游：https://github.com/rgrluo/anytts-zh （Apache-2.0，权重 BZNSYP 非商用）
 */
#include <jni.h>
#include <stdio.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include "kt.h"
#include "g2p_zh.h"

/* kt.c 里新增的时长倍率 setter（见 anytts-jni/kt.c 的 kt_set_speed）。 */
extern void kt_set_speed(float speed);

#define AN_SAMPLE_RATE 24000

static char g_err[256];
static int16_t *g_buf;
static size_t g_cap, g_len;

static void an_sink(const int16_t *pcm, int n, void *user) {
    (void)user;
    if (n <= 0) return;
    if (g_len + (size_t)n > g_cap) {
        size_t want = g_cap ? g_cap * 2 : 65536;
        while (want < g_len + (size_t)n) want *= 2;
        int16_t *nb = (int16_t *)realloc(g_buf, want * sizeof(int16_t));
        if (!nb) return;
        g_buf = nb;
        g_cap = want;
    }
    memcpy(g_buf + g_len, pcm, (size_t)n * sizeof(int16_t));
    g_len += (size_t)n;
}

static void set_err(const char *msg) {
    snprintf(g_err, sizeof g_err, "%s", msg ? msg : "");
}

JNIEXPORT jint JNICALL
Java_com_mtts_app_engine_AnyttsNative_nativeSampleRate(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    return AN_SAMPLE_RATE;
}

JNIEXPORT void JNICALL
Java_com_mtts_app_engine_AnyttsNative_nativeInit(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    kt_init();
    set_err("");
}

JNIEXPORT jstring JNICALL
Java_com_mtts_app_engine_AnyttsNative_nativeLastError(JNIEnv *env, jobject thiz) {
    (void)thiz;
    return (*env)->NewStringUTF(env, g_err);
}

/* 合成一段文本 → PCM16 单声道 24kHz 小端字节数组。失败返回 null。 */
JNIEXPORT jbyteArray JNICALL
Java_com_mtts_app_engine_AnyttsNative_nativeSynthesize(
        JNIEnv *env, jobject thiz, jstring jtext, jfloat speed, jint seed) {
    (void)thiz;
    if (!jtext) {
        set_err("text is null");
        return NULL;
    }
    const char *text = (*env)->GetStringUTFChars(env, jtext, NULL);
    if (!text) {
        set_err("GetStringUTFChars failed");
        return NULL;
    }

    g_len = 0;
    kt_set_speed(speed > 0.1f ? speed : 1.0f);
    uint32_t sd = (uint32_t)seed;
    int samples = kt_say(text, sd ? sd : 1u, an_sink, NULL);
    (*env)->ReleaseStringUTFChars(env, jtext, text);

    if (samples <= 0 || g_len == 0) {
        set_err(samples < 0 ? "kt_say failed" : "no audio produced");
        return NULL;
    }

    const jsize bytes = (jsize)(g_len * sizeof(int16_t));
    jbyteArray out = (*env)->NewByteArray(env, bytes);
    if (!out) {
        set_err("NewByteArray failed");
        return NULL;
    }
    (*env)->SetByteArrayRegion(env, out, 0, bytes, (const jbyte *)g_buf);
    set_err("");
    return out;
}
