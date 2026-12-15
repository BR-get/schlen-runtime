// SPDX-FileCopyrightText: 2026 Shundebo
// SPDX-License-Identifier: Apache-2.0

#include <jni.h>
#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <pty.h>
#include <signal.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

#include <atomic>
#include <mutex>
#include <memory>
#include <unordered_map>
#include <vector>

namespace {

constexpr const char* kTag = "SchlenPty";

struct Session {
    int master = -1;
    pid_t child = -1;
    std::atomic<bool> stopped{false};
    pthread_t reader{0};
    jobject callback = nullptr;
    JavaVM* vm = nullptr;
};

std::mutex g_mutex;
std::unordered_map<jint, std::shared_ptr<Session>> g_sessions;
std::atomic<jint> g_next_id{1};

void log_err(const char* what) {
    __android_log_print(ANDROID_LOG_ERROR, kTag, "%s: %s", what, strerror(errno));
}

void* reader_loop(void* arg) {
    auto* session_ptr = static_cast<std::shared_ptr<Session>*>(arg);
    if (session_ptr == nullptr) return nullptr;
    std::shared_ptr<Session> session = *session_ptr;
    if (session == nullptr || session->vm == nullptr) return nullptr;

    JNIEnv* env = nullptr;
    if (session->vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return nullptr;

    jclass cls = env->GetObjectClass(session->callback);
    jmethodID method = env->GetMethodID(cls, "onOutput", "([B)V");
    std::vector<char> buffer(16384);

    while (!session->stopped.load()) {
        struct pollfd pfd { session->master, POLLIN, 0 };
        int rc = poll(&pfd, 1, 100);
        if (rc < 0) {
            if (errno == EINTR) continue;
            log_err("poll");
            break;
        }
        if (rc == 0) continue;

        ssize_t n = read(session->master, buffer.data(), buffer.size());
        if (n > 0) {
            jbyteArray bytes = env->NewByteArray(static_cast<jsize>(n));
            env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(n), reinterpret_cast<const jbyte*>(buffer.data()));
            env->CallVoidMethod(session->callback, method, bytes);
            env->DeleteLocalRef(bytes);
            continue;
        }
        if (n == 0) break;
        if (errno == EINTR || errno == EAGAIN) continue;
        log_err("read");
        break;
    }

    if (session->child > 0) {
        kill(-session->child, SIGHUP);
    }
    session->vm->DetachCurrentThread();
    return nullptr;
}

void close_session_locked(jint id, std::shared_ptr<Session>& session) {
    if (!session) return;
    session->stopped.store(true);
    if (session->master >= 0) {
        close(session->master);
        session->master = -1;
    }
    if (session->child > 0) {
        // forkpty makes the child a session/process-group leader; shell -c may
        // spawn the real runtime process (for example QEMU) in the same group.
        kill(-session->child, SIGTERM);
        usleep(200 * 1000);
        kill(-session->child, SIGKILL);
        int status = 0;
        waitpid(session->child, &status, WNOHANG);
        session->child = -1;
    }
    g_sessions.erase(id);
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_top_schlen_terminal_native_1runtime_PtyNative_nativeOpen(JNIEnv* env, jobject thiz, jstring command, jobject callback) {
    (void)thiz;
    if (command == nullptr || callback == nullptr) return -1;

    const char* cmd = env->GetStringUTFChars(command, nullptr);
    if (cmd == nullptr) return -1;

    int master = -1;
    pid_t child = forkpty(&master, nullptr, nullptr, nullptr);
    if (child < 0) {
        log_err("forkpty");
        env->ReleaseStringUTFChars(command, cmd);
        return -1;
    }

    if (child == 0) {
        setenv("TERM", "xterm-256color", 1);
        __android_log_print(ANDROID_LOG_INFO, kTag, "child exec: %s", cmd);
        execl("/system/bin/sh", "sh", "-c", cmd, (char*) nullptr);
        __android_log_print(ANDROID_LOG_ERROR, kTag, "execl failed: %s", strerror(errno));
        _exit(127);
    }

    env->ReleaseStringUTFChars(command, cmd);

    jint id = g_next_id.fetch_add(1);
    auto session = std::make_shared<Session>();
    session->master = master;
    session->child = child;
    session->callback = env->NewGlobalRef(callback);
    env->GetJavaVM(&session->vm);

    {
        std::lock_guard<std::mutex> lock(g_mutex);
        g_sessions.emplace(id, session);
    }

    pthread_t thread = 0;
    {
        std::lock_guard<std::mutex> lock(g_mutex);
        auto it = g_sessions.find(id);
        if (it == g_sessions.end()) return -1;
        auto* session_ptr = &it->second;
        if (pthread_create(&thread, nullptr, reader_loop, session_ptr) != 0) {
            log_err("pthread_create");
            close_session_locked(id, it->second);
            return -1;
        }
        it->second->reader = thread;
    }
    return id;
}

extern "C" JNIEXPORT void JNICALL
Java_top_schlen_terminal_native_1runtime_PtyNative_nativeWrite(JNIEnv* env, jobject thiz, jint id, jbyteArray bytes) {
    (void)thiz;
    if (bytes == nullptr) return;
    jsize length = env->GetArrayLength(bytes);
    std::vector<char> data(static_cast<size_t>(length));
    env->GetByteArrayRegion(bytes, 0, length, reinterpret_cast<jbyte*>(data.data()));

    std::lock_guard<std::mutex> lock(g_mutex);
    auto it = g_sessions.find(id);
    if (it == g_sessions.end() || it->second->master < 0) return;
    size_t offset = 0;
    while (offset < data.size()) {
        ssize_t written = write(it->second->master, data.data() + offset, data.size() - offset);
        if (written > 0) {
            offset += static_cast<size_t>(written);
            continue;
        }
        if (written < 0 && errno == EINTR) continue;
        log_err("write");
        break;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_top_schlen_terminal_native_1runtime_PtyNative_nativeResize(JNIEnv* env, jobject thiz, jint id, jint columns, jint rows) {
    (void)env;
    (void)thiz;
    std::lock_guard<std::mutex> lock(g_mutex);
    auto it = g_sessions.find(id);
    if (it == g_sessions.end() || it->second->master < 0 || columns <= 0 || rows <= 0) return;
    struct winsize ws {};
    ws.ws_col = static_cast<unsigned short>(columns);
    ws.ws_row = static_cast<unsigned short>(rows);
    if (ioctl(it->second->master, TIOCSWINSZ, &ws) < 0) log_err("ioctl TIOCSWINSZ");
}

extern "C" JNIEXPORT void JNICALL
Java_top_schlen_terminal_native_1runtime_PtyNative_nativeClose(JNIEnv* env, jobject thiz, jint id) {
    (void)thiz;
    std::lock_guard<std::mutex> lock(g_mutex);
    auto it = g_sessions.find(id);
    if (it == g_sessions.end()) return;
    JNIEnv* callbackEnv = env;
    bool attached = false;
    if (it->second->vm->GetEnv(reinterpret_cast<void**>(&callbackEnv), JNI_VERSION_1_6) != JNI_OK) {
        if (it->second->vm->AttachCurrentThread(&callbackEnv, nullptr) == JNI_OK) attached = true;
    }
    if (it->second->callback != nullptr && callbackEnv != nullptr) {
        callbackEnv->DeleteGlobalRef(it->second->callback);
    }
    if (attached) it->second->vm->DetachCurrentThread();
    close_session_locked(id, it->second);
}



