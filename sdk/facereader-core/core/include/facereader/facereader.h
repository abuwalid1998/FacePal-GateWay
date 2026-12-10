/*
 * FaceReader core: the C interface the Kotlin (JNI) and Swift bindings call (stage R, ADR-0022).
 * Red zone: ML lead and security lead.
 *
 * The core runs the face check on frames the platform hands it. The platform also supplies:
 *   - fr_models: the learned models (detection, embedding, presentation attack, deepfake), run
 *     on TensorFlow Lite or Core ML from a verified model package;
 *   - fr_vault:  template storage sealed with a non-exportable hardware key.
 * The core does everything else: quality checks, alignment, pulse (rPPG), replay and injection
 * checks, matching, the decision and per-step timings.
 *
 * What comes out (fr_result) is scores and context only, the liveness evidence record
 * (contracts/liveness-evidence.schema.json). No function returns a frame, a crop, an embedding,
 * a template or a heart rate. The core keeps no file and writes no log; it wipes its copies of
 * crops, embeddings and the template when a check ends.
 *
 * One check at a time per reader; a reader is not thread-safe. Frames must be upright (the
 * platform applies the sensor rotation) and timestamps must come from the sensor clock.
 */
#ifndef FACEREADER_H
#define FACEREADER_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define FR_ABI_VERSION 1
int32_t fr_abi_version(void);

typedef enum {
    FR_PIXEL_RGBA8 = 1, /* 4 bytes per pixel */
    FR_PIXEL_BGRA8 = 2, /* 4 bytes per pixel (iOS camera default) */
    FR_PIXEL_NV21 = 3   /* Y plane, then interleaved V/U at half resolution, same stride (Android) */
} fr_pixel_format;

typedef struct {
    const uint8_t *data;   /* stride * height bytes (RGBA, BGRA) or stride * height * 3 / 2 (NV21) */
    int32_t width;
    int32_t height;
    int32_t stride;        /* bytes per row of the first plane */
    int32_t format;        /* an fr_pixel_format; any other value makes the frame unusable */
    int64_t timestamp_ns;  /* sensor time, monotonic */
} fr_frame;

typedef struct {
    float x, y;
} fr_point;

/* Landmarks in image coordinates, in this order: eye on the image's left, eye on the image's
 * right, nose tip, mouth corner on the image's left, mouth corner on the image's right. */
typedef struct {
    float left, top, right, bottom;
    float confidence;
    fr_point landmarks[5];
} fr_face;

/* Aligned face handed to the models: FR_ALIGNED_SIZE x FR_ALIGNED_SIZE RGB, 3 bytes a pixel. */
#define FR_ALIGNED_SIZE 112
#define FR_MIN_EMBEDDING 64
#define FR_MAX_EMBEDDING 1024

typedef struct {
    void *ctx;
    const char *version;      /* model package version, 1 to 40 characters; goes into the evidence */
    int32_t embedding_size;   /* FR_MIN_EMBEDDING .. FR_MAX_EMBEDDING */
    /* Match score = 1 / (1 + exp(-match_scale * (cosine - match_offset))), from the package. */
    float match_scale;
    float match_offset;
    /* Faces found (may be more than capacity; only capacity are written), or < 0 on error. */
    int32_t (*detect)(void *ctx, const fr_frame *frame, fr_face *faces, int32_t capacity);
    /* 0 and embedding_size floats in out, or non-zero on error. */
    int32_t (*embed)(void *ctx, const uint8_t *aligned, float *out);
    /* Presentation attack model: 0 and the probability the face is live. */
    int32_t (*pad)(void *ctx, const uint8_t *aligned, float *live);
    /* Deepfake model over a short sequence: 0 and the probability the video is generated or replayed. */
    int32_t (*deepfake)(void *ctx, const uint8_t *const *aligned, int32_t count, float *fake);
} fr_models;

typedef struct {
    void *ctx;
    /* Seal with the hardware key and store, replacing any earlier template. 0 on success. */
    int32_t (*save)(void *ctx, const uint8_t *plain, size_t length);
    /* Open into plain: 0 on success, 1 when there is no template, < 0 on error (treated as none). */
    int32_t (*load)(void *ctx, uint8_t *plain, size_t capacity, size_t *length);
    /* Erase the sealed template and its key. 0 on success. */
    int32_t (*erase)(void *ctx);
} fr_vault;

typedef struct {
    int32_t physical; /* 1 the platform reports a physical camera, 0 a virtual one, -1 cannot tell */
} fr_camera;

typedef struct {
    int32_t capture_ms;  /* usable capture needed; default 1200, step-up x1.5 */
    int32_t timeout_ms;  /* give up after; default 8000 */
    float min_match;     /* the reader never goes below its built-in floors */
    float min_liveness;
    float min_rppg;
    float max_deepfake;
} fr_config;

void fr_config_default(fr_config *config);

typedef enum { FR_PASSED = 0, FR_FAILED = 1, FR_UNAVAILABLE = 2, FR_CANCELLED = 3 } fr_outcome;

typedef enum {
    FR_REASON_NONE = 0,
    /* FR_FAILED */
    FR_NO_MATCH = 1,
    FR_NOT_LIVE = 2,
    FR_POOR_LIGHT = 3,
    FR_FACE_NOT_CENTRED = 4,
    FR_TIMED_OUT = 5,
    /* FR_UNAVAILABLE */
    FR_NO_CAMERA = 10,
    FR_VIRTUAL_CAMERA = 11,
    FR_NO_TEMPLATE = 12,
    FR_MODEL_INVALID = 13,
    FR_PERMISSION_DENIED = 14
} fr_reason;

typedef enum { FR_CAMERA_REAL = 0, FR_CAMERA_VIRTUAL = 1, FR_CAMERA_UNKNOWN = 2 } fr_camera_integrity;

enum { FR_STEP_CAPTURE = 0, FR_STEP_GEOMETRY, FR_STEP_RPPG, FR_STEP_DEEPFAKE, FR_STEP_MATCH, FR_STEPS };

typedef struct {
    fr_outcome outcome;
    fr_reason reason;
    int32_t has_evidence;      /* scores below are set only when 1 */
    char check_id[41];
    char model_version[41];
    float match;
    float liveness;
    float rppg;
    float deepfake;
    fr_camera_integrity camera_integrity;
    int64_t durations_ms[FR_STEPS];
} fr_result;

/* What fr_push_frame says: keep going, done, or a hint to show the customer. */
typedef enum {
    FR_CONTINUE = 0,
    FR_DONE = 1,
    FR_HINT_CENTRE = 2,
    FR_HINT_CLOSER = 3,
    FR_HINT_LIGHT = 4,
    FR_HINT_ONE_FACE = 5,
    FR_HINT_HOLD_STILL = 6
} fr_status;

typedef enum { FR_ENROL = 0, FR_VERIFY = 1 } fr_mode;

typedef struct fr_reader fr_reader;

/* models may be NULL (no verified package): every check is then FR_UNAVAILABLE/FR_MODEL_INVALID.
 * vault is required. The tables are copied; their ctx pointers must outlive the reader. */
fr_reader *fr_reader_new(const fr_models *models, const fr_vault *vault, const fr_config *config);
void fr_reader_free(fr_reader *reader);

/* 1 when a template made by the current model package is stored. */
int32_t fr_has_template(fr_reader *reader);
/* Erase the template (switch-off, device change). 0 on success. */
int32_t fr_delete_template(fr_reader *reader);

/* Start a check. FR_CONTINUE: push frames. FR_DONE: the check cannot run; call fr_finish. */
int32_t fr_begin(fr_reader *reader, int32_t mode, int32_t step_up, const fr_camera *camera); /* mode: an fr_mode */
/* One camera frame: an fr_status. After FR_DONE, call fr_finish. */
int32_t fr_push_frame(fr_reader *reader, const fr_frame *frame);
/* The customer closed the camera. */
void fr_cancel(fr_reader *reader);
/* End the check, fill result and wipe the session. 0 on success, -1 when no check was begun. */
int32_t fr_finish(fr_reader *reader, fr_result *result);

#ifdef __cplusplus
}
#endif

#endif /* FACEREADER_H */
