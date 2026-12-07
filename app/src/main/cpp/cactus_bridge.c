/* JNI bridge for the Cactus Mirage engine (libcactus.a, Apache-2.0).
 * One Mirage model per process. The engine is NOT thread-safe: the Kotlin
 * layer must serialize all calls (single analysis executor + ready gate).
 * This side only guarantees atomic visibility of the loaded flag.
 */
#include <jni.h>
#include <stdatomic.h>
#include <string.h>
#include <stdlib.h>
#include "cactus.h"

static atomic_int g_loaded = 0;
static char g_ownErr[160] = "";   /* bridge-level errors the engine sets none of */

static void setOwnErr(const char *msg) {
    strncpy(g_ownErr, msg, sizeof(g_ownErr) - 1);
    g_ownErr[sizeof(g_ownErr) - 1] = '\0';
}

JNIEXPORT jint JNICALL
Java_com_nuaimat_cactus_1mirage_1live_CactusEngine_setThreads(JNIEnv *env, jobject thiz, jint threads) {
    cactus_set_threads((int) threads);
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_nuaimat_cactus_1mirage_1live_CactusEngine_load(JNIEnv *env, jobject thiz, jbyteArray cact) {
    if (atomic_load(&g_loaded)) return 0;
    jsize n = (*env)->GetArrayLength(env, cact);
    unsigned char *buf = (unsigned char *) malloc((size_t) n);
    if (!buf) { setOwnErr("load: out of memory"); return -1; }
    (*env)->GetByteArrayRegion(env, cact, 0, n, (jbyte *) buf);
    int rc = cactus_load(buf, (unsigned long long) n);
    free(buf);
    if (rc < 0) return rc;   /* reference wrapper: <0 = failure, >=0 = success */
    atomic_store(&g_loaded, 1);
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_nuaimat_cactus_1mirage_1live_CactusEngine_modelsLoaded(JNIEnv *env, jobject thiz) {
    return cactus_models();
}

JNIEXPORT jstring JNICALL
Java_com_nuaimat_cactus_1mirage_1live_CactusEngine_lastError(JNIEnv *env, jobject thiz) {
    const char *e = cactus_last_error();
    if (e && e[0]) return (*env)->NewStringUTF(env, e);
    return (*env)->NewStringUTF(env, g_ownErr);
}

/* rgb: packed RGB24 (3 bytes per pixel), already rotated upright.
 * opts: JSON options string ("" allowed -> engine defaults). language: "" = model default.
 * Returns JSON string, or NULL on failure (caller reads lastError()).
 */
JNIEXPORT jstring JNICALL
Java_com_nuaimat_cactus_1mirage_1live_CactusEngine_describe(JNIEnv *env, jobject thiz,
                                           jbyteArray rgb, jint width, jint height,
                                           jstring optsJ, jstring langJ) {
    if (optsJ == NULL || langJ == NULL) { setOwnErr("describe: null string argument"); return NULL; }
    if (!atomic_load(&g_loaded)) { setOwnErr("describe: model not loaded"); return NULL; }
    jsize n = (*env)->GetArrayLength(env, rgb);
    if (n != (jsize) width * (jsize) height * 3) { setOwnErr("describe: rgb size mismatch"); return NULL; }

    unsigned char *pixels = (unsigned char *) malloc((size_t) n);
    if (!pixels) { setOwnErr("describe: out of memory"); return NULL; }
    (*env)->GetByteArrayRegion(env, rgb, 0, n, (jbyte *) pixels);

    const char *opts = (*env)->GetStringUTFChars(env, optsJ, NULL);
    const char *lang = (*env)->GetStringUTFChars(env, langJ, NULL);

    int cap = 512 * 1024;
    char *out = (char *) malloc((size_t) cap);
    if (!out) {
        free(pixels);
        (*env)->ReleaseStringUTFChars(env, optsJ, opts);
        (*env)->ReleaseStringUTFChars(env, langJ, lang);
        setOwnErr("describe: out of memory");
        return NULL;
    }

    int rc = cactus_describe(pixels, (int) width, (int) height, opts,
                             (lang && lang[0]) ? lang : NULL, NULL, out, cap);
    free(pixels);
    (*env)->ReleaseStringUTFChars(env, optsJ, opts);
    (*env)->ReleaseStringUTFChars(env, langJ, lang);

    if (rc < 0) {            /* engine returns byte count (>0) on success; <0 = failure */
        free(out);
        return NULL;         /* engine error text is available via cactus_last_error() */
    }
    if (rc >= cap) {         /* truncated: never hand back partial JSON */
        free(out);
        setOwnErr("describe: output exceeded 512 KB buffer (truncated)");
        return NULL;
    }
    jstring result = (*env)->NewStringUTF(env, out);
    free(out);
    return result;
}