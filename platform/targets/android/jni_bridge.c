/*
 * SPDX-FileCopyrightText: Copyright 2020-2026 OpenRTX Contributors
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

#include <errno.h>
#include <jni.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <android/log.h>
#include "core/openrtx.h"
#include "audio_host.h"
#include "host.h"

#define LOG_TAG "OpenRTX"
#define FRAME_BYTES (CONFIG_SCREEN_WIDTH * CONFIG_SCREEN_HEIGHT * 2)
#define AUDIO_CHUNK 1024

static JavaVM *jvm;
static jclass bridgeClass;
static jmethodID onHostEvent;
static jmethodID onRadioConfig;
static pthread_key_t detachKey;

static pthread_mutex_t inputsMutex = PTHREAD_MUTEX_INITIALIZER;
static struct hostInputs inputs = {
    .vbat = 4000,
    .volume = 255,
    .rssi = -127,
};

static pthread_mutex_t frameMutex = PTHREAD_MUTEX_INITIALIZER;
static uint8_t frame[FRAME_BYTES];

static bool started;

static void detachThread(void *env)
{
    (void)env;
    (*jvm)->DetachCurrentThread(jvm);
}

// OpenRTX threads are plain pthreads: attach them on first use and detach
// them when they exit.
static JNIEnv *getEnv()
{
    JNIEnv *env;

    if ((*jvm)->GetEnv(jvm, (void **)&env, JNI_VERSION_1_6) == JNI_OK)
        return env;

    if ((*jvm)->AttachCurrentThread(jvm, &env, NULL) != JNI_OK)
        return NULL;

    pthread_setspecific(detachKey, env);
    return env;
}

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved)
{
    JNIEnv *env;
    jclass cls;

    (void)reserved;
    jvm = vm;

    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK)
        return JNI_ERR;

    cls = (*env)->FindClass(env, "org/openrtx/android/NativeBridge");
    if (cls == NULL)
        return JNI_ERR;

    bridgeClass = (*env)->NewGlobalRef(env, cls);
    onHostEvent = (*env)->GetStaticMethodID(env, cls, "onHostEvent", "(II)V");
    onRadioConfig = (*env)->GetStaticMethodID(env, cls, "onRadioConfig",
                                              "(IIIIIIZ)V");
    if ((onHostEvent == NULL) || (onRadioConfig == NULL))
        return JNI_ERR;

    pthread_key_create(&detachKey, detachThread);

    return JNI_VERSION_1_6;
}

void host_getInputs(struct hostInputs *in)
{
    pthread_mutex_lock(&inputsMutex);
    *in = inputs;
    pthread_mutex_unlock(&inputsMutex);
}

void host_notify(enum hostEvent event, int32_t arg)
{
    JNIEnv *env = getEnv();

    if (env == NULL)
        return;

    (*env)->CallStaticVoidMethod(env, bridgeClass, onHostEvent, (jint)event,
                                 (jint)arg);
    if ((*env)->ExceptionCheck(env))
        (*env)->ExceptionClear(env);
}

void host_postFrame(const void *fb, size_t size)
{
    if (size > FRAME_BYTES)
        size = FRAME_BYTES;

    pthread_mutex_lock(&frameMutex);
    memcpy(frame, fb, size);
    pthread_mutex_unlock(&frameMutex);
}

void host_radioConfig(const rtxStatus_t *cfg)
{
    JNIEnv *env = getEnv();
    jint rxTone = (cfg->rxToneEn != 0) ? cfg->rxTone : 0;
    jint txTone = (cfg->txToneEn != 0) ? cfg->txTone : 0;

    if (env == NULL)
        return;

    (*env)->CallStaticVoidMethod(env, bridgeClass, onRadioConfig,
                                 (jint)cfg->rxFrequency, (jint)cfg->txFrequency,
                                 (jint)cfg->bandwidth, rxTone, txTone,
                                 (jint)cfg->txPower, (jboolean)cfg->txDisable);
    if ((*env)->ExceptionCheck(env))
        (*env)->ExceptionClear(env);
}

JNIEXPORT jint JNICALL Java_org_openrtx_android_NativeBridge_nativeStart(
    JNIEnv *env, jclass cls, jstring filesDir)
{
    pthread_t thread;
    const char *dir;
    int ret = 0;

    (void)cls;

    if (started)
        return -EALREADY;

    dir = (*env)->GetStringUTFChars(env, filesDir, NULL);
    if (dir == NULL)
        return -ENOMEM;

    // The codeplug, voice prompts and settings live in the app files folder.
    if (chdir(dir) != 0) {
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "chdir(%s) failed",
                            dir);
        ret = -errno;
        goto release;
    }

    setenv("XDG_STATE_HOME", dir, 1);
    openrtx_init();

    ret = -pthread_create(&thread, NULL, openrtx_run, NULL);
    if (ret == 0) {
        pthread_detach(thread);
        started = true;
    }

release:
    (*env)->ReleaseStringUTFChars(env, filesDir, dir);
    return ret;
}

JNIEXPORT void JNICALL Java_org_openrtx_android_NativeBridge_nativeSetKeys(
    JNIEnv *env, jclass cls, jint keys)
{
    (void)env;
    (void)cls;

    pthread_mutex_lock(&inputsMutex);
    inputs.keys = (uint32_t)keys;
    pthread_mutex_unlock(&inputsMutex);
}

JNIEXPORT void JNICALL Java_org_openrtx_android_NativeBridge_nativeSetPtt(
    JNIEnv *env, jclass cls, jboolean ptt)
{
    (void)env;
    (void)cls;

    pthread_mutex_lock(&inputsMutex);
    inputs.ptt = (ptt == JNI_TRUE);
    pthread_mutex_unlock(&inputsMutex);
}

JNIEXPORT void JNICALL Java_org_openrtx_android_NativeBridge_nativeSetBattery(
    JNIEnv *env, jclass cls, jint millivolt)
{
    (void)env;
    (void)cls;

    pthread_mutex_lock(&inputsMutex);
    inputs.vbat = (uint16_t)millivolt;
    pthread_mutex_unlock(&inputsMutex);
}

JNIEXPORT void JNICALL Java_org_openrtx_android_NativeBridge_nativeSetVolume(
    JNIEnv *env, jclass cls, jint volume)
{
    (void)env;
    (void)cls;

    pthread_mutex_lock(&inputsMutex);
    inputs.volume = (uint8_t)volume;
    pthread_mutex_unlock(&inputsMutex);
}

JNIEXPORT void JNICALL Java_org_openrtx_android_NativeBridge_nativeSetRssi(
    JNIEnv *env, jclass cls, jint dbm)
{
    (void)env;
    (void)cls;

    pthread_mutex_lock(&inputsMutex);
    inputs.rssi = dbm;
    pthread_mutex_unlock(&inputsMutex);
}

JNIEXPORT void JNICALL
Java_org_openrtx_android_NativeBridge_nativeSetToneSquelch(JNIEnv *env,
                                                           jclass cls,
                                                           jboolean open)
{
    (void)env;
    (void)cls;

    pthread_mutex_lock(&inputsMutex);
    inputs.toneSquelch = (open == JNI_TRUE);
    pthread_mutex_unlock(&inputsMutex);
}

JNIEXPORT void JNICALL
Java_org_openrtx_android_NativeBridge_nativePowerOff(JNIEnv *env, jclass cls)
{
    (void)env;
    (void)cls;

    pthread_mutex_lock(&inputsMutex);
    inputs.powerOff = true;
    pthread_mutex_unlock(&inputsMutex);
}

JNIEXPORT jint JNICALL
Java_org_openrtx_android_NativeBridge_nativeScreenWidth(JNIEnv *env, jclass cls)
{
    (void)env;
    (void)cls;

    return CONFIG_SCREEN_WIDTH;
}

JNIEXPORT jint JNICALL Java_org_openrtx_android_NativeBridge_nativeScreenHeight(
    JNIEnv *env, jclass cls)
{
    (void)env;
    (void)cls;

    return CONFIG_SCREEN_HEIGHT;
}

JNIEXPORT jboolean JNICALL Java_org_openrtx_android_NativeBridge_nativeGetFrame(
    JNIEnv *env, jclass cls, jobject buffer)
{
    void *dst = (*env)->GetDirectBufferAddress(env, buffer);
    jlong capacity = (*env)->GetDirectBufferCapacity(env, buffer);

    (void)cls;

    if ((dst == NULL) || (capacity < FRAME_BYTES))
        return JNI_FALSE;

    pthread_mutex_lock(&frameMutex);
    memcpy(dst, frame, FRAME_BYTES);
    pthread_mutex_unlock(&frameMutex);

    return JNI_TRUE;
}

JNIEXPORT void JNICALL Java_org_openrtx_android_NativeBridge_nativeAudioWrite(
    JNIEnv *env, jclass cls, jint device, jshortArray samples, jint count)
{
    int16_t chunk[AUDIO_CHUNK];
    jint done = 0;

    (void)cls;

    if ((device != HOST_AUDIO_MIC) && (device != HOST_AUDIO_RTX_IN))
        return;

    while (done < count) {
        jint n = count - done;
        if (n > AUDIO_CHUNK)
            n = AUDIO_CHUNK;

        (*env)->GetShortArrayRegion(env, samples, done, n, chunk);
        hostAudio_write((enum hostAudioDevice)device, chunk, (size_t)n);
        done += n;
    }
}

JNIEXPORT jint JNICALL Java_org_openrtx_android_NativeBridge_nativeAudioRead(
    JNIEnv *env, jclass cls, jint device, jshortArray samples, jint offset,
    jint timeoutMs)
{
    int16_t chunk[AUDIO_CHUNK];
    jsize len = (*env)->GetArrayLength(env, samples) - offset;
    size_t n;

    (void)cls;

    if ((device != HOST_AUDIO_SPK) && (device != HOST_AUDIO_RTX_OUT))
        return 0;

    if ((offset < 0) || (len <= 0))
        return 0;

    if (len > AUDIO_CHUNK)
        len = AUDIO_CHUNK;

    n = hostAudio_read((enum hostAudioDevice)device, chunk, (size_t)len,
                       (uint32_t)timeoutMs);
    (*env)->SetShortArrayRegion(env, samples, offset, (jsize)n, chunk);

    return (jint)n;
}
