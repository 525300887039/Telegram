#ifndef TGNET_TEST_HOST_JNI_H
#define TGNET_TEST_HOST_JNI_H

#include <cstdint>
#include <cstddef>

using jint = int32_t;
using jlong = int64_t;
using jobject = void *;
using jclass = void *;
using jmethodID = void *;

constexpr jint JNI_OK = 0;
constexpr jint JNI_ERR = -1;
constexpr jint JNI_VERSION_1_6 = 0x00010006;

struct JNIEnv {
    jclass FindClass(const char *) { return nullptr; }
    jobject NewGlobalRef(jobject obj) { return obj; }
    void DeleteGlobalRef(jobject) {}
    void DeleteLocalRef(jobject) {}
    jmethodID GetStaticMethodID(jclass, const char *, const char *) { return nullptr; }
    jobject CallStaticObjectMethod(jclass, jmethodID, ...) { return nullptr; }
    void *GetDirectBufferAddress(jobject) { return nullptr; }
    jobject NewDirectByteBuffer(void *, jlong) { return nullptr; }
};

struct JavaVM {
    jint AttachCurrentThread(JNIEnv **, void *) { return JNI_ERR; }
    jint GetEnv(void **, jint) { return JNI_ERR; }
};

#endif
