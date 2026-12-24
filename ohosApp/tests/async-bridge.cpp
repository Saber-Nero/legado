// Host-side Node-API test. Only the Kotlin exports are simulated.
#include "legado_async.h"
#include <atomic>
#include <chrono>
#include <string>
#include <thread>

static std::atomic<int> outstanding{0};

extern "C" void legado_free_string(void* value) {
    --outstanding;
    free(value);
}

static std::atomic<int> running{0}, peak{0}, jobs{0}, cancelled{0}, imports{0};
extern "C" void* legado_async_job_create() {
    ++jobs;
    return new std::atomic<bool>(false);
}
extern "C" void legado_async_job_cancel(void* job) {
    static_cast<std::atomic<bool>*>(job)->store(true);
}
extern "C" void legado_async_job_release(void* job) {
    --jobs;
    delete static_cast<std::atomic<bool>*>(job);
}

struct Running {
    Running() {
        int count = ++running;
        int max = peak.load();
        while (max < count && !peak.compare_exchange_weak(max, count)) {}
    }
    ~Running() { --running; }
};

extern "C" void* legado_execute_async(void* method, void* input, int index, void* size, void* job) {
    Running guard;
    auto& length = *static_cast<int*>(size);
    std::string name(static_cast<char*>(method));
    std::string arg(static_cast<char*>(input));
    std::string value;
    if (name == "importBookSourceAsync") {
        ++imports;
        if (arg == "slow") std::this_thread::sleep_for(std::chrono::milliseconds(150));
    }
    if (name == "importBookSourceAsync" && (arg == "[]" || arg == "slow")) {
        length = 0;
        return nullptr;
    }
    if (name == "bookshelfListAsync") {
        std::this_thread::sleep_for(std::chrono::milliseconds(40));
        value = "[]";
    } else if (name == "searchBookAsync") {
        if (arg == "slow") {
            for (int i = 0; i < 1000; ++i) {
                if (static_cast<std::atomic<bool>*>(job)->load()) {
                    ++cancelled;
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
        }
        value = arg;
    } else if (name == "loadChapterAsync") {
        if (index == 7) value = arg + '\0' + "正文";
    } else if (name == "chapterListAsync") {
        value = "[]";
    } else if (name == "buildMarkdownViewerHtmlAsync") {
        value = "<html/>";
    } else {
        value = "E_SOURCE_JSON";
    }
    length = name == "importBookSourceAsync" ? -1 : static_cast<int>(value.size());
    void* result = malloc(value.size() + 1);
    ++outstanding;
    return memcpy(result, value.c_str(), value.size() + 1);
}

static napi_value Init(napi_env env, napi_value exports) {
    if (legado_async::Register(env, exports) != napi_ok) return nullptr;
    napi_value stats;
    napi_create_function(env, "stats", NAPI_AUTO_LENGTH, [](napi_env env, napi_callback_info) {
        napi_value result;
        napi_create_array(env, &result);
        uint32_t i = 0;
        for (int n : { running.load(), peak.load(), jobs.load(), cancelled.load(), imports.load(), outstanding.load() }) {
            napi_value value;
            napi_create_int32(env, n, &value);
            napi_set_element(env, result, i++, value);
        }
        return result;
    }, nullptr, &stats);
    napi_set_named_property(env, exports, "stats", stats);
    napi_add_env_cleanup_hook(env, [](void*) { if (outstanding != 0 || jobs != 0) abort(); }, nullptr);
    return exports;
}
NAPI_MODULE(legado_async_test, Init)
