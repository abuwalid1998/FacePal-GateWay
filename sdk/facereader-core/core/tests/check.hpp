// A small test runner: the core has no third-party dependency, and its tests have none either.
#pragma once

#include <cmath>
#include <cstdio>
#include <functional>
#include <string>
#include <vector>

namespace check {

struct Case {
    const char *name;
    std::function<void()> body;
};

inline std::vector<Case> &cases() {
    static std::vector<Case> all;
    return all;
}

inline int &failures() {
    static int n = 0;
    return n;
}

struct Register {
    Register(const char *name, std::function<void()> body) { cases().push_back({name, std::move(body)}); }
};

inline void fail(const char *file, int line, const std::string &what) {
    std::fprintf(stderr, "  %s:%d: %s\n", file, line, what.c_str());
    ++failures();
}

}  // namespace check

#define FR_CAT2(a, b) a##b
#define FR_CAT(a, b) FR_CAT2(a, b)
#define TEST(name)                                                                   \
    static void name();                                                              \
    static check::Register FR_CAT(reg_, name)(#name, name);                          \
    static void name()

#define CHECK(cond)                                                                  \
    do {                                                                             \
        if (!(cond)) check::fail(__FILE__, __LINE__, "CHECK(" #cond ")");          \
    } while (0)

#define CHECK_EQ(a, b)                                                               \
    do {                                                                             \
        const auto va_ = (a);                                                        \
        const auto vb_ = (b);                                                        \
        if (!(va_ == vb_))                                                           \
            check::fail(__FILE__, __LINE__,                                          \
                        std::string(#a " == " #b ": ") + std::to_string(va_) + " vs " + \
                            std::to_string(vb_));                                    \
    } while (0)

#define CHECK_NEAR(a, b, eps)                                                        \
    do {                                                                             \
        const double va_ = (a), vb_ = (b);                                           \
        if (!(std::fabs(va_ - vb_) <= (eps)))                                        \
            check::fail(__FILE__, __LINE__,                                          \
                        std::string(#a " ~ " #b ": ") + std::to_string(va_) + " vs " + \
                            std::to_string(vb_));                                    \
    } while (0)
