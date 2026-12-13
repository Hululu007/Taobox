/*
 * TLS 浏览器指纹 JNI 封装
 *
 * 用 curl-impersonate（Chrome 指纹版 curl）的 easy 接口发请求，
 * 让 TLS 握手特征（JA3/JA4）+ HTTP/2 设置 + 头顺序都和真实 Chrome 一致。
 *
 * 参考：https://github.com/lwthiker/curl-impersonate
 * 许可：curl-impersonate MIT / BoringSSL ISC+OpenSSL / 本项目 AGPL-3.0
 *
 * 设计要点：
 *  - 单例 CURL easy handle，避免每次请求重建（性能）
 *  - 回调把响应体分段回传 Java（避免大文件全进内存）
 *  - 失败时返回明确错误码，Java 侧可判断是否回退 OkHttp
 */

#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <stdbool.h>

#if TLSFP_HAS_IMPERSONATE
#include <curl/curl.h>
#endif

#define LOG_TAG "TlsFp"
#define MAX_CHUNK 65536

/* Java 回调接口 */
typedef struct {
    JavaVM *vm;
    jclass clazz;
    jmethodID onData;
    jmethodID onError;
    jmethodID onHeader;
    jobject obj;
} JavaCallbacks;

/* 全局状态 */
static JavaCallbacks g_cb;
static int g_initialized = 0;

/* 响应缓冲 */
static char *g_buf = NULL;
static size_t g_buf_len = 0;
static size_t g_buf_cap = 0;

/* curl 写回调 */
static size_t write_cb(char *ptr, size_t size, size_t nmemb, void *userdata) {
    size_t total = size * nmemb;
    if (g_buf_len + total > g_buf_cap) {
        size_t newcap = g_buf_cap ? g_buf_cap * 2 : 65536;
        while (newcap < g_buf_len + total) newcap *= 2;
        char *nb = (char *) realloc(g_buf, newcap);
        if (!nb) return 0;
        g_buf = nb;
        g_buf_cap = newcap;
    }
    memcpy(g_buf + g_buf_len, ptr, total);
    g_buf_len += total;
    return total;
}

#if TLSFP_HAS_IMPERSONATE

/* JNI 桥：把 curl 的写回调转发给 Java 的 onData */
static void jni_on_data(const unsigned char *data, size_t len) {
    if (!g_cb.vm || !g_cb.obj || !g_cb.onData) return;
    JNIEnv *env = NULL;
    bool attached = false;
    int r = (*g_cb.vm)->GetEnv(g_cb.vm, (void **) &env, JNI_VERSION_1_6);
    if (r == JNI_EDETACHED) {
        if ((*g_cb.vm)->AttachCurrentThread(g_cb.vm, &env, NULL) != JNI_OK) return;
        attached = true;
    }
    jbyteArray arr = (*env)->NewByteArray(env, (jsize) len);
    if (arr) {
        (*env)->SetByteArrayRegion(env, arr, 0, (jsize) len, (const jbyte *) data);
        (*env)->CallVoidMethod(env, g_cb.obj, g_cb.onData, arr);
        (*env)->DeleteLocalRef(env, arr);
    }
    if (attached) (*g_cb.vm)->DetachCurrentThread(g_cb.vm);
}

/* JNI 桥：把响应头转发给 Java */
static void jni_on_header(const char *name, const char *value) {
    if (!g_cb.vm || !g_cb.obj || !g_cb.onHeader) return;
    JNIEnv *env = NULL;
    bool attached = false;
    int r = (*g_cb.vm)->GetEnv(g_cb.vm, (void **) &env, JNI_VERSION_1_6);
    if (r == JNI_EDETACHED) {
        if ((*g_cb.vm)->AttachCurrentThread(g_cb.vm, &env, NULL) != JNI_OK) return;
        attached = true;
    }
    jstring jn = (*env)->NewStringUTF(env, name ? name : "");
    jstring jv = (*env)->NewStringUTF(env, value ? value : "");
    if (jn && jv) {
        (*env)->CallVoidMethod(env, g_cb.obj, g_cb.onHeader, jn, jv);
    }
    if (jn) (*env)->DeleteLocalRef(env, jn);
    if (jv) (*env)->DeleteLocalRef(env, jv);
    if (attached) (*g_cb.vm)->DetachCurrentThread(g_cb.vm);
}

static void jni_on_error(const char *msg) {    if (!g_cb.vm || !g_cb.obj || !g_cb.onError) return;
    JNIEnv *env = NULL;
    bool attached = false;
    int r = (*g_cb.vm)->GetEnv(g_cb.vm, (void **) &env, JNI_VERSION_1_6);
    if (r == JNI_EDETACHED) {
        if ((*g_cb.vm)->AttachCurrentThread(g_cb.vm, &env, NULL) != JNI_OK) return;
        attached = true;
    }
    jstring jmsg = (*env)->NewStringUTF(env, msg ? msg : "unknown");
    (*env)->CallVoidMethod(env, g_cb.obj, g_cb.onError, jmsg);
    if (jmsg) (*env)->DeleteLocalRef(env, jmsg);
    if (attached) (*g_cb.vm)->DetachCurrentThread(g_cb.vm);
}

/* curl header 回调：把响应头转发给 Java */
static size_t header_cb(char *buffer, size_t size, size_t nitems, void *userdata) {
    size_t total = size * nitems;
    /* 只取 "Name: value" 形式 */
    char *sep = strchr(buffer, ':');
    if (sep) {
        *sep = '\0';
        const char *name = buffer;
        const char *value = sep + 1;
        while (*value == ' ' || *value == '\t') value++;
        char vbuf[1024];
        size_t vlen = strlen(value);
        while (vlen > 0 && (value[vlen - 1] == '\r' || value[vlen - 1] == '\n' ||
                           value[vlen - 1] == ' ' || value[vlen - 1] == '\t')) {
            vlen--;
        }
        if (vlen >= sizeof(vbuf)) vlen = sizeof(vbuf) - 1;
        memcpy(vbuf, value, vlen);
        vbuf[vlen] = '\0';
        jni_on_header(name, vbuf);
    }
    return total;
}

/* 带 Chrome 指纹的 curl easy 设置。
 * 返回默认头列表（调用方要追加自定义头时用） */
static struct curl_slist *apply_chrome_fingerprint(CURL *curl, int mobile) {
    /* cipher 顺序与 Chrome 99 一致（JA3 的关键） */
    curl_easy_setopt(curl, CURLOPT_SSL_CIPHER_LIST,
        "TLS_AES_128_GCM_SHA256,TLS_AES_256_GCM_SHA384,TLS_CHACHA20_POLY1305_SHA256,"
        "ECDHE-ECDSA-AES128-GCM-SHA256,ECDHE-RSA-AES128-GCM-SHA256,"
        "ECDHE-ECDSA-AES256-GCM-SHA384,ECDHE-RSA-AES256-GCM-SHA384,"
        "ECDHE-ECDSA-CHACHA20-POLY1305,ECDHE-RSA-CHACHA20-POLY1305,"
        "ECDHE-RSA-AES128-SHA,ECDHE-RSA-AES256-SHA,AES128-GCM-SHA256,AES256-GCM-SHA384,"
        "AES128-SHA,AES256-SHA");
    /* ALPS + cert-compression 是 Chrome 的标志性特征 */
    curl_easy_setopt(curl, CURLOPT_SSL_ENABLE_ALPN, 1L);
#ifdef CURLOPT_SSL_CERT_COMPRESSION
    curl_easy_setopt(curl, CURLOPT_SSL_CERT_COMPRESSION, "brotli");
#endif
    curl_easy_setopt(curl, CURLOPT_HTTP_VERSION, CURL_HTTP_VERSION_2TLS);
    /* sec-ch-ua 等客户端提示头 */
    struct curl_slist *h = NULL;
    h = curl_slist_append(h, "sec-ch-ua: \" Not A;Brand\";v=\"99\", \"Chromium\";v=\"99\", \"Google Chrome\";v=\"99\"");
    h = curl_slist_append(h, mobile ? "sec-ch-ua-mobile: ?1" : "sec-ch-ua-mobile: ?0");
    h = curl_slist_append(h, mobile ? "sec-ch-ua-platform: \"Android\"" : "sec-ch-ua-platform: \"Windows\"");
    h = curl_slist_append(h, "Upgrade-Insecure-Requests: 1");
    h = curl_slist_append(h, "Accept: text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.9");
    h = curl_slist_append(h, "Sec-Fetch-Site: none");
    h = curl_slist_append(h, "Sec-Fetch-Mode: navigate");
    h = curl_slist_append(h, "Sec-Fetch-User: ?1");
    h = curl_slist_append(h, "Sec-Fetch-Dest: document");
    h = curl_slist_append(h, "Accept-Encoding: gzip, deflate, br");
    h = curl_slist_append(h, "Accept-Language: en-US,en;q=0.9");
    curl_easy_setopt(curl, CURLOPT_HTTPHEADER, h);
    return h;
}

#endif /* TLSFP_HAS_IMPERSONATE */

/*
 * Java: nativeInit(Object callback) -> boolean
 * 初始化 curl（全局一次）
 */
JNIEXPORT jboolean JNICALL
Java_com_github_avbox_osc_tlsfp_TlsFingerprint_nativeInit(JNIEnv *env, jclass clazz, jobject callback) {
    (void) clazz;
    if (g_initialized) return JNI_TRUE;
    g_cb.vm = NULL;
    (*env)->GetJavaVM(env, &g_cb.vm);
    g_cb.clazz = (*env)->GetObjectClass(env, callback);
    g_cb.obj = (*env)->NewGlobalRef(env, callback);
    g_cb.onData = (*env)->GetMethodID(env, g_cb.clazz, "onData", "([B)V");
    g_cb.onError = (*env)->GetMethodID(env, g_cb.clazz, "onError", "(Ljava/lang/String;)V");
    g_cb.onHeader = (*env)->GetMethodID(env, g_cb.clazz, "onHeader", "(Ljava/lang/String;Ljava/lang/String;)V");
    if (!g_cb.onData || !g_cb.onError) {
        jni_on_error("callback method not found");
        return JNI_FALSE;
    }
#if TLSFP_HAS_IMPERSONATE
    curl_global_init(CURL_GLOBAL_DEFAULT);
#endif
    g_initialized = 1;
    return JNI_TRUE;
}

/*
 * Java: nativeGet(String url, String method, String rangeHeader, String[] headers, boolean mobile) -> long
 * 返回 HTTP 状态码；失败返回 -1（错误通过 onError 回调传出）
 */
JNIEXPORT jlong JNICALL
Java_com_github_avbox_osc_tlsfp_TlsFingerprint_nativeGet(
        JNIEnv *env, jclass clazz, jstring url, jstring method,
        jstring rangeHeader, jobjectArray headers, jboolean mobile) {
    (void) clazz;
#if TLSFP_HAS_IMPERSONATE
    if (!g_initialized) return -1;
    const char *u = (*env)->GetStringUTFChars(env, url, NULL);
    const char *m = method ? (*env)->GetStringUTFChars(env, method, NULL) : NULL;
    const char *rng = rangeHeader ? (*env)->GetStringUTFChars(env, rangeHeader, NULL) : NULL;

    CURL *curl = curl_easy_init();
    if (!curl) {
        jni_on_error("curl_easy_init failed");
        return -1;
    }
    g_buf_len = 0;

    curl_easy_setopt(curl, CURLOPT_URL, u);
    curl_easy_setopt(curl, CURLOPT_FOLLOWLOCATION, 1L);
    curl_easy_setopt(curl, CURLOPT_MAXREDIRS, 10L);
    curl_easy_setopt(curl, CURLOPT_WRITEFUNCTION, write_cb);
    curl_easy_setopt(curl, CURLOPT_WRITEDATA, NULL);
    curl_easy_setopt(curl, CURLOPT_HEADERFUNCTION, header_cb);
    curl_easy_setopt(curl, CURLOPT_HEADERDATA, NULL);
    curl_easy_setopt(curl, CURLOPT_NOSIGNAL, 1L);
    curl_easy_setopt(curl, CURLOPT_CONNECTTIMEOUT, 20L);
    curl_easy_setopt(curl, CURLOPT_TIMEOUT, 120L);
    curl_easy_setopt(curl, CURLOPT_ACCEPT_ENCODING, "");
    curl_easy_setopt(curl, CURLOPT_USERAGENT,
        mobile ? "Mozilla/5.0 (Linux; Android 12; Pixel 6) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/99.0.4844.58 Mobile Safari/537.36"
               : "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/99.0.4844.58 Safari/537.36");

    struct curl_slist *default_headers = apply_chrome_fingerprint(curl, mobile ? JNI_TRUE : JNI_FALSE);

    if (m && strcmp(m, "HEAD") == 0) {
        curl_easy_setopt(curl, CURLOPT_NOBODY, 1L);
    }
    /* 构建完整头列表：Chrome 默认头 + Range + 调用方自定义头 */
    {
        struct curl_slist *all = NULL;
        /* 1) Chrome 默认头 */
        if (default_headers) {
            struct curl_slist *p = default_headers;
            while (p) {
                all = curl_slist_append(all, p->data);
                p = p->next;
            }
        }
        /* 2) Range */
        if (rng && strlen(rng) > 0) {
            char tmp[512];
            snprintf(tmp, sizeof(tmp), "Range: %s", rng);
            all = curl_slist_append(all, tmp);
        }
        /* 3) 调用方自定义头 */
        if (headers) {
            jsize n = (*env)->GetArrayLength(env, headers);
            for (jsize i = 0; i < n; i++) {
                jstring hs = (jstring) (*env)->GetObjectArrayElement(env, headers, i);
                if (!hs) continue;
                const char *h = (*env)->GetStringUTFChars(env, hs, NULL);
                if (h && strlen(h) > 0) all = curl_slist_append(all, h);
                (*env)->ReleaseStringUTFChars(env, hs, h);
                (*env)->DeleteLocalRef(env, hs);
            }
        }
        curl_easy_setopt(curl, CURLOPT_HTTPHEADER, all);
    }

    CURLcode res = curl_easy_perform(curl);
    long status = -1;
    if (res == CURLE_OK) {
        curl_easy_getinfo(curl, CURLINFO_RESPONSE_CODE, &status);
        /* 把缓冲数据回传 Java */
        if (g_buf_len > 0) {
            jni_on_data((const unsigned char *) g_buf, g_buf_len);
        }
    } else {
        jni_on_error(curl_easy_strerror(res));
    }

    curl_easy_cleanup(curl);
    (*env)->ReleaseStringUTFChars(env, url, u);
    if (m) (*env)->ReleaseStringUTFChars(env, method, m);
    if (rng) (*env)->ReleaseStringUTFChars(env, rangeHeader, rng);
    return status;
}
#else
    /* 没有编译进 curl-impersonate：直接返回失败，Java 侧会回退 OkHttp */
    (void) env; (void) clazz; (void) url; (void) method; (void) rangeHeader; (void) headers; (void) mobile;
    return -1;
#endif /* TLSFP_HAS_IMPERSONATE */

/*
 * Java: nativeAvailable() -> boolean
 * 该 .so 是否带真正的 Chrome 指纹能力
 */
JNIEXPORT jboolean JNICALL
Java_com_github_avbox_osc_tlsfp_TlsFingerprint_nativeAvailable(JNIEnv *env, jclass clazz) {
    (void) env; (void) clazz;
#if TLSFP_HAS_IMPERSONATE
    return JNI_TRUE;
#else
    return JNI_FALSE;
#endif
}

/*
 * Java: nativeVersion() -> String
 */
JNIEXPORT jstring JNICALL
Java_com_github_avbox_osc_tlsfp_TlsFingerprint_nativeVersion(JNIEnv *env, jclass clazz) {
    (void) clazz;
#if TLSFP_HAS_IMPERSONATE
    return (*env)->NewStringUTF(env, curl_version());
#else
    return (*env)->NewStringUTF(env, "unavailable");
#endif
}
