// Naki Link: the JNI bridge between Java and Node.js (nodejs-mobile's libnode.so).
// Java calls NodeRuntime.startNode(args); this starts Node on the calling thread and returns its exit code.
// stdout and stderr go to logcat under the tag "NakiNode". Built once with the Android NDK (native/build.sh);
// the resulting libnakinode.so is small and lives in the repository, so building the APK needs no NDK.
#include <jni.h>
#include <android/log.h>
#include <pthread.h>
#include <unistd.h>
#include <cstdlib>
#include <cstring>

namespace node {
int Start(int argc, char* argv[]);
}

static int pipe_out[2];
static int pipe_err[2];

static void* pump(void* arg) {
    int fd = *static_cast<int*>(arg);
    int prio = (fd == pipe_err[0]) ? ANDROID_LOG_WARN : ANDROID_LOG_INFO;
    char buf[1024];
    ssize_t n;
    while ((n = read(fd, buf, sizeof(buf) - 1)) > 0) {
        if (buf[n - 1] == '\n') n--;
        buf[n] = 0;
        __android_log_write(prio, "NakiNode", buf);
    }
    return nullptr;
}

static void redirect_output() {
    static bool done = false;
    if (done) return;
    done = true;
    setvbuf(stdout, nullptr, _IOLBF, 0);
    setvbuf(stderr, nullptr, _IONBF, 0);
    pipe(pipe_out);
    pipe(pipe_err);
    dup2(pipe_out[1], STDOUT_FILENO);
    dup2(pipe_err[1], STDERR_FILENO);
    pthread_t t1, t2;
    pthread_create(&t1, nullptr, pump, &pipe_out[0]);
    pthread_create(&t2, nullptr, pump, &pipe_err[0]);
    pthread_detach(t1);
    pthread_detach(t2);
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_naki_link_NodeRuntime_startNode(JNIEnv* env, jclass, jobjectArray jargs) {
    int argc = env->GetArrayLength(jargs);
    // Node expects every argv string in one contiguous block of memory.
    size_t total = 0;
    for (int i = 0; i < argc; i++) {
        auto s = static_cast<jstring>(env->GetObjectArrayElement(jargs, i));
        const char* c = env->GetStringUTFChars(s, nullptr);
        total += strlen(c) + 1;
        env->ReleaseStringUTFChars(s, c);
        env->DeleteLocalRef(s);
    }
    char* block = static_cast<char*>(calloc(total, 1));
    char** argv = static_cast<char**>(calloc(argc + 1, sizeof(char*)));
    char* p = block;
    for (int i = 0; i < argc; i++) {
        auto s = static_cast<jstring>(env->GetObjectArrayElement(jargs, i));
        const char* c = env->GetStringUTFChars(s, nullptr);
        size_t len = strlen(c);
        memcpy(p, c, len);
        argv[i] = p;
        p += len + 1;
        env->ReleaseStringUTFChars(s, c);
        env->DeleteLocalRef(s);
    }
    redirect_output();
    return node::Start(argc, argv);
}
