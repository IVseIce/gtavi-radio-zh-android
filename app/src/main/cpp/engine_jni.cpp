#include "fp_index.hpp"
#include "recognition_session.hpp"

#include <android/log.h>
#include <jni.h>
#include <memory>
#include <string>
#include <vector>

#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "GameSubNative", __VA_ARGS__)

namespace {
using IndexHandle = std::shared_ptr<gamesub::FpIndex>;
}

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_gtaviradio_subtitles_engine_NativeEngine_nativeOpenIndex(
    JNIEnv* env, jobject /*thiz*/, jstring jpath) {
    const char* path = env->GetStringUTFChars(jpath, nullptr);
    if (!path) return 0;
    auto idx = std::make_shared<gamesub::FpIndex>();
    std::string err;
    const bool ok = idx->open(path, err);
    env->ReleaseStringUTFChars(jpath, path);
    if (!ok) {
        LOGE("nativeOpenIndex failed: %s", err.c_str());
        return 0;
    }
    return reinterpret_cast<jlong>(new IndexHandle(std::move(idx)));
}

JNIEXPORT void JNICALL
Java_com_gtaviradio_subtitles_engine_NativeEngine_nativeSetTrackDurations(
    JNIEnv* env, jobject /*thiz*/, jlong handle, jdoubleArray jdurations) {
    if (!handle || !jdurations) return;
    auto* idx = reinterpret_cast<IndexHandle*>(handle);
    const jsize len = env->GetArrayLength(jdurations);
    std::vector<double> durs(static_cast<size_t>(len));
    env->GetDoubleArrayRegion(jdurations, 0, len, durs.data());
    (*idx)->set_track_durations(std::move(durs));
}

JNIEXPORT void JNICALL
Java_com_gtaviradio_subtitles_engine_NativeEngine_nativeCloseIndex(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    delete reinterpret_cast<IndexHandle*>(handle);
}

JNIEXPORT jlong JNICALL
Java_com_gtaviradio_subtitles_engine_NativeEngine_nativeCreateSession(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong index_handle, jint input_sample_rate) {
    if (!index_handle) return 0;
    auto* idx = reinterpret_cast<IndexHandle*>(index_handle);
    auto* sess = new gamesub::RecognitionSession(*idx, static_cast<int>(input_sample_rate));
    return reinterpret_cast<jlong>(sess);
}

JNIEXPORT void JNICALL
Java_com_gtaviradio_subtitles_engine_NativeEngine_nativeDestroySession(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong session_handle) {
    delete reinterpret_cast<gamesub::RecognitionSession*>(session_handle);
}

JNIEXPORT void JNICALL
Java_com_gtaviradio_subtitles_engine_NativeEngine_nativeConfigure(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong session_handle,
    jdouble silence_db, jint min_votes, jdouble margin, jdouble mic_gain) {
    if (!session_handle) return;
    auto* sess = reinterpret_cast<gamesub::RecognitionSession*>(session_handle);
    sess->configure(silence_db, min_votes, margin, mic_gain);
}

JNIEXPORT void JNICALL
Java_com_gtaviradio_subtitles_engine_NativeEngine_nativeReset(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong session_handle) {
    if (!session_handle) return;
    reinterpret_cast<gamesub::RecognitionSession*>(session_handle)->reset();
}

JNIEXPORT void JNICALL
Java_com_gtaviradio_subtitles_engine_NativeEngine_nativePushPcm16(
    JNIEnv* env, jobject /*thiz*/, jlong session_handle, jshortArray jpcm, jint count) {
    if (!session_handle || !jpcm || count <= 0) return;
    auto* sess = reinterpret_cast<gamesub::RecognitionSession*>(session_handle);
    jshort* ptr = static_cast<jshort*>(env->GetPrimitiveArrayCritical(jpcm, nullptr));
    if (ptr) {
        sess->push_pcm16(reinterpret_cast<const int16_t*>(ptr), static_cast<size_t>(count));
        env->ReleasePrimitiveArrayCritical(jpcm, ptr, JNI_ABORT);
    }
}

JNIEXPORT void JNICALL
Java_com_gtaviradio_subtitles_engine_NativeEngine_nativeStep(
    JNIEnv* env, jobject /*thiz*/, jlong session_handle, jdouble now_sec, jdoubleArray jout) {
    if (!session_handle || !jout) return;
    auto* sess = reinterpret_cast<gamesub::RecognitionSession*>(session_handle);
    const auto snap = sess->step(now_sec);
    double out[8] = {
        static_cast<double>(snap.state),
        static_cast<double>(snap.track_n),
        snap.pos_sec,
        snap.confidence,
        static_cast<double>(snap.votes),
        snap.level_db,
        snap.match_ms,
        static_cast<double>(snap.revision)
    };
    env->SetDoubleArrayRegion(jout, 0, 8, out);
}

} // extern "C"
