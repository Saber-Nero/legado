#pragma once

#include "liblegado_shared_api.h"
#include "napi/native_api.h"
#include <algorithm>
#include <deque>
#include <vector>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <memory>
#include <new>

namespace legado_async {
// 每个 napi_env 各有一个调度器，只有所属 JS 线程读写队列。
constexpr size_t kParallel = 2;
constexpr size_t kWaiting = 8;
struct Scheduler;
struct Method {
    char name[40];
    size_t argc;
    bool returnsCount;
    bool writesDatabase;
    Scheduler* owner;
};

struct Request {
    Method* method = nullptr;
    napi_ref promise = nullptr;
    void* job = nullptr;
    bool cancelled = false; // 只在 JS 线程访问，工作线程通过 Kotlin Job 感知取消。
    napi_deferred deferred = nullptr;
    napi_async_work work = nullptr;
    std::unique_ptr<char[]> input;
    int32_t index = 0;
    int32_t size = -1;
    char* output = nullptr;

    ~Request() {
        if (job) legado_async_job_release(job);
        if (output) legado_free_string(output);
    }
};

struct Scheduler {
    Method methods[6] = {
        {"bookshelfListAsync", 0, false, false, this},
        {"searchBookAsync", 1, false, false, this},
        {"loadChapterAsync", 2, false, false, this},
        {"chapterListAsync", 1, false, false, this},
        {"importBookSourceAsync", 1, true, true, this},
        {"buildMarkdownViewerHtmlAsync", 0, false, false, this},
    };
    std::deque<std::unique_ptr<Request>> waiting;
    std::vector<Request*> active;
    bool closing = false;
};

// 如果 NAPI 已抛异常，将其转入同一个 Promise，避免留下 pending exception。
static void Reject(napi_env env, napi_deferred deferred, const char* code, const char* message) {
    napi_value error = nullptr;
    bool pending = false;
    napi_is_exception_pending(env, &pending);
    if (pending) {
        napi_get_and_clear_last_exception(env, &error);
    } else {
        napi_value key = nullptr;
        napi_value text = nullptr;
        if (napi_create_string_utf8(env, code, NAPI_AUTO_LENGTH, &key) == napi_ok &&
            napi_create_string_utf8(env, message, NAPI_AUTO_LENGTH, &text) == napi_ok) {
            napi_create_error(env, key, text, &error);
        }
    }
    if (!error) napi_get_undefined(env, &error);
    napi_reject_deferred(env, deferred, error);
}

static bool ReadArgs(napi_env env, size_t argc, napi_value* args, Request& req) {
    if (argc != req.method->argc) return false;
    if (argc == 2) {
        double index;
        if (napi_get_value_double(env, args[1], &index) != napi_ok ||
            !std::isfinite(index) || index < 0 || index > INT32_MAX || std::trunc(index) != index) return false;
        req.index = static_cast<int32_t>(index);
    }
    size_t length = 0;
    if (argc && (napi_get_value_string_utf8(env, args[0], nullptr, 0, &length) != napi_ok ||
                 length > INT32_MAX)) return false;
    req.input.reset(new (std::nothrow) char[length + 1]);
    if (!req.input) return false;
    req.input[length] = 0;
    size_t copied = 0;
    // Kotlin toKString 以 NUL 截断输入，不允许静默截断 URL 或导入数据。
    return !argc || (napi_get_value_string_utf8(env, args[0], req.input.get(), length + 1, &copied) == napi_ok &&
                     copied == length && !std::memchr(req.input.get(), 0, length));
}

// 工作线程只访问本次请求的原生数据，不能在这里使用 napi_env 或 ArkTS 对象。
static void Execute(napi_env, void* data) {
    auto& req = *static_cast<Request*>(data);
    req.output = static_cast<char*>(legado_execute_async(req.method->name, req.input.get(), req.index, &req.size, req.job));
}

static void Pump(napi_env env, Scheduler& scheduler);

static void Complete(napi_env env, napi_status status, void* data) {
    std::unique_ptr<Request> req(static_cast<Request*>(data));
    auto& scheduler = *req->method->owner;
    auto& active = scheduler.active;
    active.erase(std::find(active.begin(), active.end(), req.get()));
    if (scheduler.closing || !env) {
        if (scheduler.closing && active.empty()) delete &scheduler;
        return;
    }
    napi_delete_async_work(env, req->work);
    napi_delete_reference(env, req->promise);
    Pump(env, scheduler);
    if (req->cancelled) status = napi_cancelled;
    const char* method = req->method->name;
    if (status != napi_ok) {
        Reject(env, req->deferred, status == napi_cancelled ? "E_CANCELLED" : "E_ASYNC", method);
        return;
    }
    if (req->size < 0) {
        Reject(env, req->deferred, req->output ? req->output : "E_KOTLIN", method);
        return;
    }
    napi_value value = nullptr;
    if (req->method->returnsCount) {
        status = napi_create_int32(env, req->size, &value);
    } else {
        status = req->output ? napi_create_string_utf8(env, req->output, req->size, &value) : napi_invalid_arg;
    }
    if (status == napi_ok) napi_resolve_deferred(env, req->deferred, value);
    else Reject(env, req->deferred, "E_RESULT", method);
}

static void Pump(napi_env env, Scheduler& scheduler) {
    while (!scheduler.waiting.empty() && scheduler.active.size() < kParallel) {
        auto req = std::move(scheduler.waiting.front());
        scheduler.waiting.pop_front();
        napi_value name = nullptr;
        // 导入会写数据库，只允许在执行之前取消。
        if (!req->method->writesDatabase) req->job = legado_async_job_create();
        if ((!req->method->writesDatabase && !req->job) ||
            napi_create_string_utf8(env, req->method->name, NAPI_AUTO_LENGTH, &name) != napi_ok ||
            napi_create_async_work(env, nullptr, name, Execute, Complete, req.get(), &req->work) != napi_ok ||
            napi_queue_async_work(env, req->work) != napi_ok) {
            if (req->work) napi_delete_async_work(env, req->work);
            napi_delete_reference(env, req->promise);
            Reject(env, req->deferred, "E_ASYNC", req->method->name);
            continue;
        }
        scheduler.active.push_back(req.release()); // 之后只有 Complete 负责释放。
    }
}

static napi_value Cancel(napi_env env, napi_callback_info info) {
    napi_value args[2] = {};
    size_t argc = 2;
    void* data = nullptr;
    auto result = [env](bool accepted) {
        napi_value value = nullptr;
        napi_get_boolean(env, accepted, &value);
        return value;
    };
    if (napi_get_cb_info(env, info, &argc, args, nullptr, &data) != napi_ok || argc != 1 || !data)
        return result(false);
    auto& scheduler = *static_cast<Scheduler*>(data);
    auto matches = [&](const Request& req) {
        napi_value promise = nullptr;
        bool same = false;
        return napi_get_reference_value(env, req.promise, &promise) == napi_ok &&
               napi_strict_equals(env, args[0], promise, &same) == napi_ok && same;
    };
    for (auto it = scheduler.waiting.begin(); it != scheduler.waiting.end(); ++it) {
        if (!matches(**it)) continue;
        auto req = std::move(*it);
        scheduler.waiting.erase(it);
        napi_delete_reference(env, req->promise);
        Reject(env, req->deferred, "E_CANCELLED", req->method->name);
        return result(true);
    }
    for (auto req : scheduler.active) {
        if (!matches(*req) || req->cancelled) continue;
        if (napi_cancel_async_work(env, req->work) != napi_ok) {
            if (!req->job) return result(false);
            legado_async_job_cancel(req->job);
        }
        req->cancelled = true;
        return result(true);
    }
    return result(false);
}

static napi_value Queue(napi_env env, napi_callback_info info) {
    napi_value promise = nullptr;
    napi_deferred deferred = nullptr;
    if (napi_create_promise(env, &deferred, &promise) != napi_ok) {
        napi_throw_error(env, "E_ASYNC", "Cannot create Promise");
        return nullptr;
    }
    void* data = nullptr;
    size_t argc = 3;
    napi_value args[3] = {};
    if (napi_get_cb_info(env, info, &argc, args, nullptr, &data) != napi_ok || !data) {
        Reject(env, deferred, "E_ASYNC", "Missing scheduler");
        return promise;
    }
    auto& scheduler = *static_cast<Method*>(data)->owner;
    // 先限流再复制字符串，避免拥塞时仍复制整份书源 JSON。
    if (scheduler.waiting.size() >= kWaiting) {
        Reject(env, deferred, "E_BUSY", "Async queue full");
        return promise;
    }
    std::unique_ptr<Request> req(new (std::nothrow) Request());
    if (!req) {
        Reject(env, deferred, "E_ASYNC", "Cannot allocate request");
        return promise;
    }
    req->deferred = deferred;
    req->method = static_cast<Method*>(data);
    if (!ReadArgs(env, argc, args, *req)) {
        Reject(env, deferred, "E_ARGUMENT", "Invalid arguments");
        return promise;
    }
    if (napi_create_reference(env, promise, 1, &req->promise) != napi_ok) {
        Reject(env, deferred, "E_ASYNC", "Cannot retain Promise");
        return promise;
    }
    scheduler.waiting.push_back(std::move(req));
    Pump(env, scheduler);
    return promise;
}

static void Cleanup(void* data) {
    auto* scheduler = static_cast<Scheduler*>(data);
    scheduler->closing = true;
    scheduler->waiting.clear();
    // 环境销毁时引用由 VM 清理。仍在运行的工作项保留调度器直到最后一次 Complete。
    for (auto req : scheduler->active) {
        if (req->job) legado_async_job_cancel(req->job);
    }
    if (scheduler->active.empty()) delete scheduler;
}

static napi_status Register(napi_env env, napi_value exports) {
    auto* scheduler = new (std::nothrow) Scheduler();
    if (!scheduler) return napi_generic_failure;
    napi_status status = napi_add_env_cleanup_hook(env, Cleanup, scheduler);
    if (status != napi_ok) {
        delete scheduler;
        return status;
    }
    for (auto& method : scheduler->methods) {
        napi_property_descriptor desc = {method.name, nullptr, Queue, nullptr, nullptr, nullptr, napi_default, &method};
        status = napi_define_properties(env, exports, 1, &desc);
        if (status != napi_ok) return status;
    }
    napi_property_descriptor cancel = {"cancelAsync", nullptr, Cancel, nullptr, nullptr, nullptr, napi_default, scheduler};
    return napi_define_properties(env, exports, 1, &cancel);
}
} // namespace legado_async
