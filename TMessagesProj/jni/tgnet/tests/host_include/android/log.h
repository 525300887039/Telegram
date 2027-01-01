#ifndef TGNET_TEST_HOST_ANDROID_LOG_H
#define TGNET_TEST_HOST_ANDROID_LOG_H

#include <cstdarg>

enum android_LogPriority {
    ANDROID_LOG_UNKNOWN = 0,
    ANDROID_LOG_DEFAULT,
    ANDROID_LOG_VERBOSE,
    ANDROID_LOG_DEBUG,
    ANDROID_LOG_INFO,
    ANDROID_LOG_WARN,
    ANDROID_LOG_ERROR,
    ANDROID_LOG_FATAL,
    ANDROID_LOG_SILENT,
};

inline int __android_log_vprint(int, const char *, const char *, va_list) {
    return 0;
}

#endif
