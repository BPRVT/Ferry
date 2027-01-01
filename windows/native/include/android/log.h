/* Desktop stand-in for Android's <android/log.h>: the shared ALAC bridge logs errors through it. */
#pragma once
#include <cstdio>

#define ANDROID_LOG_ERROR 6
#define __android_log_print(priority, tag, ...) \
    (std::fprintf(stderr, "%s: ", tag), std::fprintf(stderr, __VA_ARGS__), std::fputc('\n', stderr))
