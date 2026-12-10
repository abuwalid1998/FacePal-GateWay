#include <cstdio>

#include "check.hpp"

int main() {
    int failed_cases = 0;
    for (const auto &c : check::cases()) {
        const int before = check::failures();
        c.body();
        const bool ok = check::failures() == before;
        std::printf("%s %s\n", ok ? "ok  " : "FAIL", c.name);
        failed_cases += ok ? 0 : 1;
    }
    std::printf("%zu tests, %d failed\n", check::cases().size(), failed_cases);
    return failed_cases == 0 ? 0 : 1;
}
