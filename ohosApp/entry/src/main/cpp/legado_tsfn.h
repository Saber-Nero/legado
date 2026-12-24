#pragma once
#include <napi/native_api.h>
#include <cstdlib>
#include <cstring>
#include <map>
#include <mutex>
#include <new>

constexpr size_t kPendingRequests = 32;
constexpr int64_t kBrightness = -1;
using DeliveryFailure = void (*)(long long, long long, const char *);

struct DispatchPayload;
// 每个注册代次一个对象槽: dispatch 先按来源代次取对象并 acquire, 再投递, 用完 release。
// 重绑只 release 旧对象的初始引用, 不 abort; 已在飞行的旧源调用仍投旧 TSFN, 不会进新源。
struct TsfnEntry {
    napi_threadsafe_function tsfn;
    int64_t epoch;
    std::mutex queueLock;
    size_t waiting = 0;
    DispatchPayload *brightness = nullptr;
};

struct DispatchPayload {
    char *json;
    int64_t request_id;
    int64_t gen;
};

static std::mutex g_tsfn_mutex;
static std::map<int64_t, TsfnEntry*> g_window_entries;
static std::map<int64_t, TsfnEntry*> g_file_picker_entries;
static std::map<int64_t, TsfnEntry*> g_permission_entries;
static std::map<int64_t, TsfnEntry*> g_pdf_entries;

static std::map<int64_t, TsfnEntry*> *EntryMapFor(const char *name) {
    if (name == nullptr) return nullptr;
    if (strcmp(name, "Window") == 0) return &g_window_entries;
    if (strcmp(name, "FilePicker") == 0) return &g_file_picker_entries;
    if (strcmp(name, "Permission") == 0) return &g_permission_entries;
    if (strcmp(name, "Pdf") == 0) return &g_pdf_entries;
    return nullptr;
}

static bool IsEntryLive(const char *name, TsfnEntry *entry) {
    std::map<int64_t, TsfnEntry*> *entries = EntryMapFor(name);
    if (entries == nullptr || entry == nullptr) return false;
    std::lock_guard<std::mutex> lock(g_tsfn_mutex);
    auto it = entries->find(entry->epoch);
    return it != entries->end() && it->second == entry;
}

/** 关闭窗口/通道: 撤销当前源资格; 新注册的更高代次仍可重新建立。 */
static void InvalidateChannelSource(const char *name, std::map<int64_t, TsfnEntry*> &entries) {
    int64_t epoch = CurrentChannelEpoch(name);
    TsfnEntry *old = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_tsfn_mutex);
        auto it = entries.find(epoch);
        if (it != entries.end()) {
            old = it->second;
            entries.erase(it);
        }
    }
    if (old != nullptr) {
        napi_release_threadsafe_function(old->tsfn, napi_tsfn_release);
    }
}

static TsfnEntry *AcquireEntry(std::map<int64_t, TsfnEntry*> &entries, int64_t epoch) {
    std::lock_guard<std::mutex> lock(g_tsfn_mutex);
    auto it = entries.find(epoch);
    if (it == entries.end()) return nullptr;
    TsfnEntry *entry = it->second;
    // acquire 期间对象不会被 finalize; 调用结束 release 后才允许释放
    if (napi_acquire_threadsafe_function(entry->tsfn) != napi_ok) return nullptr;
    return entry;
}

/** TSFN 真正关闭后的唯一释放点: context/finalize 拥有条目内存。 */
static void TsfnEntryFinalize(napi_env /*env*/, void *finalize_data, void * /*hint*/) {
    delete static_cast<TsfnEntry *>(finalize_data);
}

// 只限制排队中的业务请求。窗口控制指令 (0) 不可丢弃，连续亮度更新复用队尾。
static napi_status EnqueueGen(TsfnEntry *entry, const char *json, int64_t id) {
    std::lock_guard<std::mutex> lock(entry->queueLock);
    if (id > 0 && entry->waiting >= kPendingRequests) return napi_queue_full;
    char *copy = strdup(json);
    if (!copy) return napi_generic_failure;
    if (id == kBrightness && entry->brightness) {
        free(entry->brightness->json);
        entry->brightness->json = copy;
        return napi_ok;
    }
    auto *payload = new (std::nothrow) DispatchPayload{copy, id, entry->epoch};
    if (!payload) {
        free(copy);
        return napi_generic_failure;
    }
    napi_status status = napi_call_threadsafe_function(entry->tsfn, payload, napi_tsfn_nonblocking);
    if (status != napi_ok) {
        free(copy);
        delete payload;
        return status;
    }
    if (id > 0) ++entry->waiting;
    entry->brightness = id == kBrightness ? payload : nullptr;
    return napi_ok;
}

static void DispatchGen(std::map<int64_t, TsfnEntry*> &entries, const char *json,
                        int64_t gen, int64_t id, DeliveryFailure fail) {
    auto *entry = AcquireEntry(entries, gen);
    napi_status status = napi_closing;
    if (entry) {
        status = json ? EnqueueGen(entry, json, id) : napi_invalid_arg;
        // napi_closing 表示该线程不得再使用此 TSFN。
        if (status != napi_closing) napi_release_threadsafe_function(entry->tsfn, napi_tsfn_release);
    }
    if (id > 0 && status != napi_ok) {
        fail(id, gen, status == napi_queue_full ? "E_BUSY" :
                      status == napi_closing ? "E_CHANNEL_CLOSED" : "E_DISPATCH");
    }
}

static void DispatchGenCallJsCommon(napi_env env, napi_value cb, void *context, void *data,
                                    const char *channel, DeliveryFailure fail) {
    auto *payload = static_cast<DispatchPayload *>(data);
    if (!payload) return;
    auto *entry = static_cast<TsfnEntry *>(context);
    const char *error = "E_CHANNEL_CLOSED";
    // 旧代次仍可能有已 acquire 的生产者，释放前也必须摘下队尾指针。
    if (env && entry) {
        std::lock_guard<std::mutex> lock(entry->queueLock);
        if (entry->brightness == payload) entry->brightness = nullptr;
        if (payload->request_id > 0) --entry->waiting;
    }
    if (env && cb && IsEntryLive(channel, entry)) {
        napi_value arg, undef;
        error = "E_DISPATCH";
        if (napi_create_string_utf8(env, payload->json, NAPI_AUTO_LENGTH, &arg) == napi_ok &&
            napi_get_undefined(env, &undef) == napi_ok) {
            napi_status status = napi_call_function(env, undef, cb, 1, &arg, nullptr);
            if (status == napi_ok) error = nullptr;
            if (status == napi_pending_exception) {
                napi_value exception;
                napi_get_and_clear_last_exception(env, &exception);
                error = "E_CALLBACK";
            }
        }
    }
    if (error && payload->request_id > 0) fail(payload->request_id, payload->gen, error);
    free(payload->json);
    delete payload;
}
