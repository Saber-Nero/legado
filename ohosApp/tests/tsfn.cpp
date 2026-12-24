#include <cstdint>
#include <string>
#include <thread>
static int64_t CurrentChannelEpoch(const char *) { return 1; }
#include "legado_tsfn.h"

static std::string errors;
static void Failed(long long id, long long gen, const char *code) {
    errors += std::to_string(gen) + "/" + std::to_string(id) + "/" + code + " ";
}
static void Call(napi_env env, napi_value cb, void *ctx, void *data) {
    DispatchGenCallJsCommon(env, cb, ctx, data, "Window", Failed);
}
static void Check(napi_status status) {
    if (status != napi_ok) abort();
}
static napi_value Start(napi_env env, napi_callback_info info) {
    napi_value cb, name;
    size_t count = 1;
    Check(napi_get_cb_info(env, info, &count, &cb, nullptr, nullptr));
    Check(napi_create_string_utf8(env, "Window", NAPI_AUTO_LENGTH, &name));
    auto *entry = new TsfnEntry{nullptr, 1};
    Check(napi_create_threadsafe_function(env, cb, nullptr, name, 0, 1,
        entry, TsfnEntryFinalize, entry, Call, &entry->tsfn));
    g_window_entries[1] = entry;
    std::thread producer([] {
        for (int i = 0; i < 500; ++i)
            DispatchGen(g_window_entries, std::to_string(i).c_str(), 1, -1, Failed);
        DispatchGen(g_window_entries, "barrier", 1, 0, Failed);
        DispatchGen(g_window_entries, "restore", 1, -1, Failed);
        for (int i = 1; i <= 33; ++i)
            DispatchGen(g_window_entries, std::to_string(i).c_str(), 1, i, Failed);
        DispatchGen(g_window_entries, "stale", 2, 34, Failed);
    });
    producer.join();
    return nullptr;
}
static napi_value Close(napi_env env, napi_callback_info) {
    DispatchGen(g_window_entries, "queued", 1, 35, Failed);
    InvalidateChannelSource("Window", g_window_entries);
    return nullptr;
}
static napi_value Errors(napi_env env, napi_callback_info) {
    napi_value result;
    Check(napi_create_string_utf8(env, errors.c_str(), NAPI_AUTO_LENGTH, &result));
    return result;
}
NAPI_MODULE_INIT() {
    napi_property_descriptor props[] = {
        {"start", nullptr, Start}, {"close", nullptr, Close}, {"errors", nullptr, Errors}
    };
    Check(napi_define_properties(env, exports, 3, props));
    return exports;
}
