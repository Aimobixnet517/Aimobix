// Aimobix JNI bridge for the official OpenVPN 3 C++ core (TunnelBear method).
//
// Original Aimobix code (Apache-2.0). Uses only the public OpenVPN3 client API
// (client/ovpncli.hpp, MPL-2.0) — no upstream sources are copied here.
//
// Threading contract (guaranteed by OpenVPN3): every callback below
// (tun_builder_*, socket_protect, event, log) is invoked on the thread that
// executes connect(), which is the same thread that entered nativeRun(). The
// only cross-thread entry point is nativeStop(), which touches no JNI state.
#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <cctype>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include <openvpn/io/io.hpp>
#include <client/ovpncli.hpp>
#include <openvpn/client/dns_options.hpp>

#define AO_LOG_TAG "AimobixOVPN"
#define AO_LOGI(...) __android_log_print(ANDROID_LOG_INFO, AO_LOG_TAG, __VA_ARGS__)
#define AO_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, AO_LOG_TAG, __VA_ARGS__)

namespace api = openvpn::ClientAPI;

namespace {

// The single active session, guarded for stop() from any thread.
class AimobixOpenVpnClient;

std::mutex g_session_mutex;
AimobixOpenVpnClient *g_active_client = nullptr;

std::string from_jstring(JNIEnv *env, jstring value) {
    if (!value) return {};
    const char *chars = env->GetStringUTFChars(value, nullptr);
    if (!chars) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(value, chars);
    return out;
}

jstring to_jstring(JNIEnv *env, const std::string &value) {
    return env->NewStringUTF(value.c_str());
}

// Lines from the core can echo profile fragments or credentials; drop anything
// that looks sensitive instead of trying to mask part of it (a partial mask
// that misses one form of the secret leaks it).
bool log_line_is_sensitive(const std::string &line) {
    std::string lower = line;
    std::transform(lower.begin(), lower.end(), lower.begin(),
                   [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
    static const char *kMarkers[] = {
        "password", "passwd", "auth-user-pass", "username", "user-pass",
        "-----begin", "<ca>", "<cert>", "<key>", "<tls-auth", "<tls-crypt",
        "private key", "key-direction", "pkcs12",
    };
    for (const char *marker : kMarkers) {
        if (lower.find(marker) != std::string::npos) return true;
    }
    return false;
}

std::string sanitize_diagnostic(std::string detail,
                                const std::string &username,
                                const std::string &password) {
    auto redact = [&detail](const std::string &secret) {
        if (secret.empty()) return;
        size_t position = 0;
        while ((position = detail.find(secret, position)) != std::string::npos) {
            detail.replace(position, secret.size(), "[redacted]");
            position += sizeof("[redacted]") - 1;
        }
    };
    redact(username);
    redact(password);
    if (log_line_is_sensitive(detail)) {
        return "OpenVPN reported a credential/profile-related error; sensitive details were redacted.";
    }
    if (detail.empty()) return "OpenVPN returned no diagnostic details.";
    return detail;
}

class AimobixOpenVpnClient final : public api::OpenVPNClient {
  public:
    AimobixOpenVpnClient(JNIEnv *env, jobject callback) : env_(env) {
        callback_ = env->NewGlobalRef(callback);
        jclass local = env->GetObjectClass(callback);
        callback_class_ = static_cast<jclass>(env->NewGlobalRef(local));
        env->DeleteLocalRef(local);

        m_tunNew = env->GetMethodID(callback_class_, "tunNew", "()Z");
        m_tunAddAddress = env->GetMethodID(callback_class_, "tunAddAddress",
                                           "(Ljava/lang/String;IZ)Z");
        m_tunAddRoute = env->GetMethodID(callback_class_, "tunAddRoute",
                                         "(Ljava/lang/String;IZ)Z");
        m_tunRerouteGw = env->GetMethodID(callback_class_, "tunRerouteGw", "(ZZ)Z");
        m_tunSetMtu = env->GetMethodID(callback_class_, "tunSetMtu", "(I)Z");
        m_tunSetDns = env->GetMethodID(callback_class_, "tunSetDns",
                                       "([Ljava/lang/String;[Ljava/lang/String;)Z");
        m_tunEstablish = env->GetMethodID(callback_class_, "tunEstablish", "()I");
        m_tunTeardown = env->GetMethodID(callback_class_, "tunTeardown", "(Z)V");
        m_socketProtect = env->GetMethodID(callback_class_, "socketProtect", "(I)Z");
        m_onEvent = env->GetMethodID(callback_class_, "onEvent",
                                     "(Ljava/lang/String;ZZLjava/lang/String;)V");
        m_onLog = env->GetMethodID(callback_class_, "onLog", "(Ljava/lang/String;)V");

        // A missing method would leave a pending NoSuchMethodError; clear it and
        // let the null method IDs fail every callback safe (returns false/-1).
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            AO_LOGE("OpenVpnTunnelCallback method lookup failed");
        }
    }

    ~AimobixOpenVpnClient() override {
        if (env_) {
            if (callback_) env_->DeleteGlobalRef(callback_);
            if (callback_class_) env_->DeleteGlobalRef(callback_class_);
        }
    }

    AimobixOpenVpnClient(const AimobixOpenVpnClient &) = delete;
    AimobixOpenVpnClient &operator=(const AimobixOpenVpnClient &) = delete;

    void report_failure(const std::string &phase, const std::string &detail) {
        if (!env_ || !callback_ || !m_onEvent) return;
        jstring name = to_jstring(env_, phase);
        jstring info = to_jstring(env_, detail);
        env_->CallVoidMethod(callback_, m_onEvent, name, JNI_TRUE, JNI_TRUE, info);
        if (env_->ExceptionCheck()) env_->ExceptionClear();
        if (name) env_->DeleteLocalRef(name);
        if (info) env_->DeleteLocalRef(info);
    }

    // ------------------------------------------------------------------ JNI helpers

    bool call_bool_noarg(jmethodID method) {
        if (!env_ || !callback_ || !method) return false;
        jboolean result = env_->CallBooleanMethod(callback_, method);
        if (env_->ExceptionCheck()) {
            env_->ExceptionClear();
            return false;
        }
        return result == JNI_TRUE;
    }

    bool call_bool_str(jmethodID method, const std::string &arg, jint number, jboolean boolArg) {
        if (!env_ || !callback_ || !method) return false;
        jstring text = to_jstring(env_, arg);
        jboolean result = env_->CallBooleanMethod(callback_, method, text, number, boolArg);
        if (env_->ExceptionCheck()) {
            env_->ExceptionClear();
            result = JNI_FALSE;
        }
        if (text) env_->DeleteLocalRef(text);
        return result == JNI_TRUE;
    }

    // ------------------------------------------------------------------ TunBuilder

    bool tun_builder_new() override {
        return call_bool_noarg(m_tunNew);
    }

    bool tun_builder_set_remote_address(const std::string &, bool) override {
        // The remote address only matters for routing on desktop platforms;
        // on Android the route table comes from tun_builder_add_route().
        return true;
    }

    bool tun_builder_add_address(const std::string &address, int prefix_length,
                                 const std::string &, bool ipv6, bool) override {
        return call_bool_str(m_tunAddAddress, address, prefix_length,
                             ipv6 ? JNI_TRUE : JNI_FALSE);
    }

    bool tun_builder_add_route(const std::string &address, int prefix_length,
                               int, bool ipv6) override {
        return call_bool_str(m_tunAddRoute, address, prefix_length,
                             ipv6 ? JNI_TRUE : JNI_FALSE);
    }

    bool tun_builder_reroute_gw(bool ipv4, bool ipv6, unsigned int) override {
        if (!env_ || !callback_ || !m_tunRerouteGw) return false;
        jboolean result = env_->CallBooleanMethod(callback_, m_tunRerouteGw,
                                                  ipv4 ? JNI_TRUE : JNI_FALSE,
                                                  ipv6 ? JNI_TRUE : JNI_FALSE);
        if (env_->ExceptionCheck()) {
            env_->ExceptionClear();
            return false;
        }
        return result == JNI_TRUE;
    }

    bool tun_builder_set_mtu(int mtu) override {
        if (!env_ || !callback_ || !m_tunSetMtu) return false;
        jboolean result = env_->CallBooleanMethod(callback_, m_tunSetMtu, static_cast<jint>(mtu));
        if (env_->ExceptionCheck()) {
            env_->ExceptionClear();
            return false;
        }
        return result == JNI_TRUE;
    }

    bool tun_builder_set_session_name(const std::string &) override {
        return true;  // session name applied by the Kotlin side
    }

    bool tun_builder_set_dns_options(const openvpn::DnsOptions &dns) override {
        if (!env_ || !callback_ || !m_tunSetDns) return false;

        std::vector<std::string> servers;
        for (const auto &entry : dns.servers) {
            for (const auto &addr : entry.second.addresses) {
                if (addr.port != 0 && addr.port != 53) continue;  // only standard DNS ports
                if (!addr.address.empty()) servers.push_back(addr.address);
            }
        }
        std::vector<std::string> domains;
        for (const auto &domain : dns.search_domains) {
            if (!domain.domain.empty()) domains.push_back(domain.domain);
        }

        jclass string_class = env_->FindClass("java/lang/String");
        if (!string_class) return false;

        auto to_array = [&](const std::vector<std::string> &values) -> jobjectArray {
            jobjectArray array = env_->NewObjectArray(static_cast<jsize>(values.size()),
                                                      string_class, nullptr);
            for (jsize i = 0; i < static_cast<jsize>(values.size()); ++i) {
                jstring item = to_jstring(env_, values[static_cast<size_t>(i)]);
                env_->SetObjectArrayElement(array, i, item);
                if (item) env_->DeleteLocalRef(item);
            }
            return array;
        };

        jobjectArray server_array = to_array(servers);
        jobjectArray domain_array = to_array(domains);
        jboolean result = env_->CallBooleanMethod(callback_, m_tunSetDns, server_array, domain_array);
        if (env_->ExceptionCheck()) {
            env_->ExceptionClear();
            result = JNI_FALSE;
        }
        if (server_array) env_->DeleteLocalRef(server_array);
        if (domain_array) env_->DeleteLocalRef(domain_array);
        env_->DeleteLocalRef(string_class);
        return result == JNI_TRUE;
    }

    int tun_builder_establish() override {
        if (!env_ || !callback_ || !m_tunEstablish) return -1;
        jint fd = env_->CallIntMethod(callback_, m_tunEstablish);
        if (env_->ExceptionCheck()) {
            env_->ExceptionClear();
            return -1;
        }
        return static_cast<int>(fd);
    }

    bool tun_builder_persist() override {
        // Never persist: Android re-establishes the TUN through VpnService on
        // every session, so lite re-establishment must not be used.
        return false;
    }

    void tun_builder_teardown(bool disconnect) override {
        if (!env_ || !callback_ || !m_tunTeardown) return;
        env_->CallVoidMethod(callback_, m_tunTeardown, disconnect ? JNI_TRUE : JNI_FALSE);
        if (env_->ExceptionCheck()) env_->ExceptionClear();
    }

    // ------------------------------------------------------------------ transport

    bool socket_protect(openvpn_io::detail::socket_type socket, std::string, bool) override {
        if (!env_ || !callback_ || !m_socketProtect) return false;
        jboolean result = env_->CallBooleanMethod(callback_, m_socketProtect,
                                                  static_cast<jint>(socket));
        if (env_->ExceptionCheck()) {
            env_->ExceptionClear();
            return false;
        }
        return result == JNI_TRUE;
    }

    bool pause_on_connection_timeout() override {
        return false;  // bounded timeouts: surface the error instead of pausing forever
    }

    // ------------------------------------------------------------------ events/logs

    void event(const api::Event &e) override {
        if (!env_ || !callback_ || !m_onEvent) return;
        jstring name = to_jstring(env_, e.name);
        jstring info = to_jstring(env_, e.info);
        env_->CallVoidMethod(callback_, m_onEvent, name,
                             e.error ? JNI_TRUE : JNI_FALSE,
                             e.fatal ? JNI_TRUE : JNI_FALSE,
                             info);
        if (env_->ExceptionCheck()) env_->ExceptionClear();
        if (name) env_->DeleteLocalRef(name);
        if (info) env_->DeleteLocalRef(info);
    }

    void acc_event(const api::AppCustomControlMessageEvent &) override {
        // No app-custom control channel usage in Aimobix.
    }

    void log(const api::LogInfo &info) override {
        std::string line = info.text;
        while (!line.empty() && (line.back() == '\n' || line.back() == '\r')) line.pop_back();
        if (line.empty() || line.size() > 400) return;
        if (log_line_is_sensitive(line)) return;
        if (!env_ || !callback_ || !m_onLog) return;
        jstring text = to_jstring(env_, line);
        env_->CallVoidMethod(callback_, m_onLog, text);
        if (env_->ExceptionCheck()) env_->ExceptionClear();
        if (text) env_->DeleteLocalRef(text);
    }

    // External-PKI callbacks: only reached for profiles without embedded
    // cert/key. TunnelBear profiles are self-contained, so fail loudly.
    void external_pki_cert_request(api::ExternalPKICertRequest &) override {
        AO_LOGE("external_pki_cert_request: profiles must embed cert/key");
    }

    void external_pki_sign_request(api::ExternalPKISignRequest &) override {
        AO_LOGE("external_pki_sign_request: profiles must embed cert/key");
    }

  private:
    JNIEnv *env_ = nullptr;
    jobject callback_ = nullptr;
    jclass callback_class_ = nullptr;

    jmethodID m_tunNew = nullptr;
    jmethodID m_tunAddAddress = nullptr;
    jmethodID m_tunAddRoute = nullptr;
    jmethodID m_tunRerouteGw = nullptr;
    jmethodID m_tunSetMtu = nullptr;
    jmethodID m_tunSetDns = nullptr;
    jmethodID m_tunEstablish = nullptr;
    jmethodID m_tunTeardown = nullptr;
    jmethodID m_socketProtect = nullptr;
    jmethodID m_onEvent = nullptr;
    jmethodID m_onLog = nullptr;
};

}  // namespace

// ------------------------------------------------------------------ JNI exports

extern "C" JNIEXPORT jint JNICALL
Java_io_aimobix_vpn_engine_openvpn_OpenVpnNative_nativeRun(
    JNIEnv *env, jclass, jstring jconfig, jstring jusername, jstring jpassword,
    jobject jcallback, jstring jcompression_mode) {
    const std::string config = from_jstring(env, jconfig);
    const std::string username = from_jstring(env, jusername);
    const std::string password = from_jstring(env, jpassword);
    const std::string compression_mode = from_jstring(env, jcompression_mode);
    if (config.empty() || jcallback == nullptr) return 1;

    auto client = std::make_unique<AimobixOpenVpnClient>(env, jcallback);
    {
        std::lock_guard<std::mutex> lock(g_session_mutex);
        if (g_active_client != nullptr) return 6;  // a session is already running
        g_active_client = client.get();
    }

    jint result = 0;
    try {
        api::Config cfg;
        cfg.content = config;
        // Only explicitly allow OpenVPN3's receive-only compression mode. Empty is its
        // secure default; never enable bidirectional compression for a pushed server option.
        cfg.compressionMode = compression_mode == "asym" ? "asym" : "";
        cfg.guiVersion = "Aimobix";
        cfg.connTimeout = 90;              // bound endless retry; the app has its own deadline
        cfg.googleDnsFallback = true;      // usable DNS even if a redirect-gw profile pushes none
        cfg.autologinSessions = false;     // TunnelBear uses user/pass, not autologin tickets
        cfg.retryOnAuthFailed = false;     // bad credentials must surface immediately

        const api::EvalConfig eval = client->eval_config(cfg);
        if (eval.error) {
            const std::string detail = sanitize_diagnostic(eval.message, username, password);
            AO_LOGE("eval_config failed: %s", detail.c_str());
            client->report_failure("CONFIG_ERROR", detail);
            result = 2;
        } else {
            api::ProvideCreds creds;
            creds.username = username;
            creds.password = password;
            const api::Status creds_status = client->provide_creds(creds);
            if (creds_status.error) {
                const std::string detail = sanitize_diagnostic(creds_status.message, username, password);
                AO_LOGE("provide_creds failed: %s", detail.c_str());
                client->report_failure("CREDENTIALS_ERROR", detail);
                result = 3;
            } else {
                const api::Status connect_status = client->connect();
                if (connect_status.error) {
                    const std::string detail = sanitize_diagnostic(connect_status.message, username, password);
                    AO_LOGE("connect failed: %s", detail.c_str());
                    client->report_failure("CONNECT_ERROR", detail);
                    result = 4;
                }
            }
        }
    } catch (const std::exception &e) {
        const std::string detail = sanitize_diagnostic(e.what(), username, password);
        AO_LOGE("openvpn session exception: %s", detail.c_str());
        client->report_failure("NATIVE_EXCEPTION", detail);
        result = 5;
    } catch (...) {
        const std::string detail = sanitize_diagnostic("Unknown OpenVPN native exception.", username, password);
        AO_LOGE("openvpn session exception: %s", detail.c_str());
        client->report_failure("NATIVE_EXCEPTION", detail);
        result = 5;
    }

    {
        std::lock_guard<std::mutex> lock(g_session_mutex);
        g_active_client = nullptr;
    }
    AO_LOGI("nativeRun finished with code %d", result);
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_io_aimobix_vpn_engine_openvpn_OpenVpnNative_nativeStop(JNIEnv *, jclass) {
    std::lock_guard<std::mutex> lock(g_session_mutex);
    if (g_active_client != nullptr) {
        AO_LOGI("nativeStop requested");
        g_active_client->stop();  // thread-safe per OpenVPN3 contract
    }
}
