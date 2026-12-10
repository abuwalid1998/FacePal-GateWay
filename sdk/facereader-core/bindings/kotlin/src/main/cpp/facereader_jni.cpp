// JNI bridge between NativeFaceReader (Kotlin) and the FaceReader core (stage R, ADR-0022).
// Red zone: ML lead and security lead. Every array that carried a crop, an embedding or the
// template is zeroed before it is released.
#include <jni.h>

#include <cmath>
#include <cstring>
#include <memory>
#include <string>
#include <vector>

#include "facereader/facereader.h"

namespace {

constexpr int kFaceFloats = 15;
constexpr jsize kAligned = FR_ALIGNED_SIZE * FR_ALIGNED_SIZE * 3;

struct Bridge {
    JavaVM *vm = nullptr;
    jobject callbacks = nullptr;  // global reference
    jobject frame = nullptr;      // the Frame being pushed (local reference, push only)
    jmethodID detect, embed, live, deepfake, save, load, erase;
    jclass byte_array_class = nullptr;  // global reference
    std::string version;
    int32_t embedding_size = 0;
    fr_reader *reader = nullptr;

    JNIEnv *env() const {
        JNIEnv *e = nullptr;
        vm->GetEnv(reinterpret_cast<void **>(&e), JNI_VERSION_1_6);
        return e;
    }
};

bool failed(JNIEnv *env) {
    if (!env->ExceptionCheck()) return false;
    env->ExceptionClear();
    return true;
}

void zero(JNIEnv *env, jbyteArray a) {
    const jsize n = env->GetArrayLength(a);
    std::vector<jbyte> zeros(static_cast<size_t>(n), 0);
    env->SetByteArrayRegion(a, 0, n, zeros.data());
}

void zero(JNIEnv *env, jfloatArray a) {
    const jsize n = env->GetArrayLength(a);
    std::vector<jfloat> zeros(static_cast<size_t>(n), 0.0f);
    env->SetFloatArrayRegion(a, 0, n, zeros.data());
}

jbyteArray aligned_array(JNIEnv *env, const uint8_t *aligned) {
    jbyteArray a = env->NewByteArray(kAligned);
    if (a) env->SetByteArrayRegion(a, 0, kAligned, reinterpret_cast<const jbyte *>(aligned));
    return a;
}

int32_t cb_detect(void *ctx, const fr_frame *, fr_face *faces, int32_t capacity) {
    auto *b = static_cast<Bridge *>(ctx);
    JNIEnv *env = b->env();
    jfloatArray out = env->NewFloatArray(capacity * kFaceFloats);
    if (!out) return -1;
    const jint n = env->CallIntMethod(b->callbacks, b->detect, b->frame, out);
    if (failed(env) || n < 0) {
        env->DeleteLocalRef(out);
        return -1;
    }
    std::vector<jfloat> v(static_cast<size_t>(capacity) * kFaceFloats);
    env->GetFloatArrayRegion(out, 0, static_cast<jsize>(v.size()), v.data());
    env->DeleteLocalRef(out);
    for (int i = 0; i < n && i < capacity; ++i) {
        const jfloat *f = v.data() + i * kFaceFloats;
        fr_face &face = faces[i];
        face.left = f[0];
        face.top = f[1];
        face.right = f[2];
        face.bottom = f[3];
        face.confidence = f[4];
        for (int k = 0; k < 5; ++k) face.landmarks[k] = {f[5 + 2 * k], f[6 + 2 * k]};
    }
    return n;
}

int32_t cb_embed(void *ctx, const uint8_t *aligned, float *out) {
    auto *b = static_cast<Bridge *>(ctx);
    JNIEnv *env = b->env();
    jbyteArray a = aligned_array(env, aligned);
    jfloatArray o = env->NewFloatArray(b->embedding_size);
    if (!a || !o) return -1;
    const jint rc = env->CallIntMethod(b->callbacks, b->embed, a, o);
    const bool bad = failed(env) || rc != 0;
    if (!bad) env->GetFloatArrayRegion(o, 0, b->embedding_size, out);
    zero(env, a);
    zero(env, o);
    env->DeleteLocalRef(a);
    env->DeleteLocalRef(o);
    return bad ? -1 : 0;
}

int32_t cb_pad(void *ctx, const uint8_t *aligned, float *live) {
    auto *b = static_cast<Bridge *>(ctx);
    JNIEnv *env = b->env();
    jbyteArray a = aligned_array(env, aligned);
    if (!a) return -1;
    const jfloat p = env->CallFloatMethod(b->callbacks, b->live, a);
    const bool bad = failed(env) || std::isnan(p);
    zero(env, a);
    env->DeleteLocalRef(a);
    *live = p;
    return bad ? -1 : 0;
}

int32_t cb_deepfake(void *ctx, const uint8_t *const *aligned, int32_t count, float *fake) {
    auto *b = static_cast<Bridge *>(ctx);
    JNIEnv *env = b->env();
    jobjectArray seq = env->NewObjectArray(count, b->byte_array_class, nullptr);
    if (!seq) return -1;
    for (int i = 0; i < count; ++i) {
        jbyteArray a = aligned_array(env, aligned[i]);
        env->SetObjectArrayElement(seq, i, a);
        env->DeleteLocalRef(a);
    }
    const jfloat p = env->CallFloatMethod(b->callbacks, b->deepfake, seq);
    const bool bad = failed(env) || std::isnan(p);
    for (int i = 0; i < count; ++i) {
        auto a = static_cast<jbyteArray>(env->GetObjectArrayElement(seq, i));
        zero(env, a);
        env->DeleteLocalRef(a);
    }
    env->DeleteLocalRef(seq);
    *fake = p;
    return bad ? -1 : 0;
}

int32_t cb_save(void *ctx, const uint8_t *plain, size_t length) {
    auto *b = static_cast<Bridge *>(ctx);
    JNIEnv *env = b->env();
    jbyteArray a = env->NewByteArray(static_cast<jsize>(length));
    if (!a) return -1;
    env->SetByteArrayRegion(a, 0, static_cast<jsize>(length), reinterpret_cast<const jbyte *>(plain));
    const jint rc = env->CallIntMethod(b->callbacks, b->save, a);
    const bool bad = failed(env) || rc != 0;
    zero(env, a);
    env->DeleteLocalRef(a);
    return bad ? -1 : 0;
}

int32_t cb_load(void *ctx, uint8_t *plain, size_t capacity, size_t *length) {
    auto *b = static_cast<Bridge *>(ctx);
    JNIEnv *env = b->env();
    auto a = static_cast<jbyteArray>(env->CallObjectMethod(b->callbacks, b->load));
    if (failed(env)) return -1;
    if (!a) return 1;
    const jsize n = env->GetArrayLength(a);
    int32_t rc = 0;
    if (static_cast<size_t>(n) > capacity) {
        rc = -1;
    } else {
        env->GetByteArrayRegion(a, 0, n, reinterpret_cast<jbyte *>(plain));
        *length = static_cast<size_t>(n);
    }
    zero(env, a);
    env->DeleteLocalRef(a);
    return rc;
}

int32_t cb_erase(void *ctx) {
    auto *b = static_cast<Bridge *>(ctx);
    JNIEnv *env = b->env();
    const jint rc = env->CallIntMethod(b->callbacks, b->erase);
    return failed(env) || rc != 0 ? -1 : 0;
}

Bridge *of(jlong handle) { return reinterpret_cast<Bridge *>(static_cast<intptr_t>(handle)); }

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL Java_example_facepal_facereader_core_Native_create(
    JNIEnv *env, jclass, jobject callbacks, jboolean has_models, jstring version, jint embedding_size,
    jfloat match_scale, jfloat match_offset, jintArray timing, jfloatArray thresholds) {
    auto b = std::make_unique<Bridge>();
    if (env->GetJavaVM(&b->vm) != JNI_OK) return 0;
    jclass cls = env->GetObjectClass(callbacks);
    b->detect = env->GetMethodID(cls, "detect", "(Lexample/facepal/facereader/core/Frame;[F)I");
    b->embed = env->GetMethodID(cls, "embed", "([B[F)I");
    b->live = env->GetMethodID(cls, "live", "([B)F");
    b->deepfake = env->GetMethodID(cls, "deepfake", "([[B)F");
    b->save = env->GetMethodID(cls, "save", "([B)I");
    b->load = env->GetMethodID(cls, "load", "()[B");
    b->erase = env->GetMethodID(cls, "erase", "()I");
    if (failed(env) || !b->detect || !b->embed || !b->live || !b->deepfake || !b->save || !b->load || !b->erase)
        return 0;
    jclass bytes = env->FindClass("[B");
    if (!bytes) return 0;
    b->byte_array_class = static_cast<jclass>(env->NewGlobalRef(bytes));
    b->callbacks = env->NewGlobalRef(callbacks);
    const char *v = env->GetStringUTFChars(version, nullptr);
    b->version = v ? v : "";
    if (v) env->ReleaseStringUTFChars(version, v);
    b->embedding_size = embedding_size;

    fr_models models{};
    models.ctx = b.get();
    models.version = b->version.c_str();
    models.embedding_size = embedding_size;
    models.match_scale = match_scale;
    models.match_offset = match_offset;
    models.detect = cb_detect;
    models.embed = cb_embed;
    models.pad = cb_pad;
    models.deepfake = cb_deepfake;
    const fr_vault vault{b.get(), cb_save, cb_load, cb_erase};

    fr_config config;
    fr_config_default(&config);
    jint t[2];
    jfloat th[4];
    env->GetIntArrayRegion(timing, 0, 2, t);
    env->GetFloatArrayRegion(thresholds, 0, 4, th);
    config.capture_ms = t[0];
    config.timeout_ms = t[1];
    config.min_match = th[0];
    config.min_liveness = th[1];
    config.min_rppg = th[2];
    config.max_deepfake = th[3];

    b->reader = fr_reader_new(has_models ? &models : nullptr, &vault, &config);
    if (!b->reader) {
        env->DeleteGlobalRef(b->callbacks);
        env->DeleteGlobalRef(b->byte_array_class);
        return 0;
    }
    return static_cast<jlong>(reinterpret_cast<intptr_t>(b.release()));
}

JNIEXPORT void JNICALL Java_example_facepal_facereader_core_Native_destroy(JNIEnv *env, jclass, jlong handle) {
    Bridge *b = of(handle);
    if (!b) return;
    fr_reader_free(b->reader);
    env->DeleteGlobalRef(b->callbacks);
    env->DeleteGlobalRef(b->byte_array_class);
    delete b;
}

JNIEXPORT jboolean JNICALL Java_example_facepal_facereader_core_Native_hasTemplate(JNIEnv *, jclass, jlong handle) {
    return fr_has_template(of(handle)->reader) == 1 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL Java_example_facepal_facereader_core_Native_deleteTemplate(JNIEnv *, jclass, jlong handle) {
    return fr_delete_template(of(handle)->reader);
}

JNIEXPORT jint JNICALL Java_example_facepal_facereader_core_Native_begin(JNIEnv *, jclass, jlong handle, jint mode,
                                                                       jboolean step_up, jint physical) {
    const fr_camera camera{physical};
    return fr_begin(of(handle)->reader, mode, step_up ? 1 : 0, &camera);
}

JNIEXPORT jint JNICALL Java_example_facepal_facereader_core_Native_push(JNIEnv *env, jclass, jlong handle, jobject frame,
                                                                      jbyteArray data, jint width, jint height,
                                                                      jint stride, jint format, jlong timestamp_ns) {
    Bridge *b = of(handle);
    jbyte *pixels = env->GetByteArrayElements(data, nullptr);
    if (!pixels) return FR_CONTINUE;
    const jsize length = env->GetArrayLength(data);
    // The core reads stride * height bytes (more for NV21): refuse a frame shorter than that.
    const long need = static_cast<long>(stride) * height * (format == FR_PIXEL_NV21 ? 3 : 2) / 2;
    jint status = FR_CONTINUE;
    if (stride > 0 && height > 0 && length >= need) {
        const fr_frame f{reinterpret_cast<const uint8_t *>(pixels), width, height, stride, format, timestamp_ns};
        b->frame = frame;
        status = fr_push_frame(b->reader, &f);
        b->frame = nullptr;
    }
    env->ReleaseByteArrayElements(data, pixels, JNI_ABORT);
    return status;
}

JNIEXPORT void JNICALL Java_example_facepal_facereader_core_Native_cancel(JNIEnv *, jclass, jlong handle) {
    fr_cancel(of(handle)->reader);
}

JNIEXPORT jstring JNICALL Java_example_facepal_facereader_core_Native_finish(JNIEnv *env, jclass, jlong handle,
                                                                           jintArray ints, jfloatArray scores,
                                                                           jlongArray durations) {
    fr_result r;
    if (fr_finish(of(handle)->reader, &r) != 0) return nullptr;
    const jint i[4] = {r.outcome, r.reason, r.has_evidence, r.camera_integrity};
    const jfloat s[4] = {r.match, r.liveness, r.rppg, r.deepfake};
    jlong d[5];
    for (int k = 0; k < 5; ++k) d[k] = r.durations_ms[k];
    env->SetIntArrayRegion(ints, 0, 4, i);
    env->SetFloatArrayRegion(scores, 0, 4, s);
    env->SetLongArrayRegion(durations, 0, 5, d);
    return env->NewStringUTF(r.check_id);
}

}  // extern "C"
