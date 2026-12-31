#include "engine.h"
#include <android/bitmap.h>
#include <jni.h>
#include <new>
#include <utility>
#include <vector>
using namespace aniwa;
#define FN(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_aniwa_camera_Native_##name
static Engine *E(jlong h) { return reinterpret_cast<Engine *>(h); }

struct Pixels {
  JNIEnv *env; jobject bmp; AndroidBitmapInfo info{}; uint8_t *p = nullptr;
  Pixels(JNIEnv *e, jobject b) : env(e), bmp(b) {
    void *q = nullptr;
    if (AndroidBitmap_getInfo(e, b, &info) == 0 && info.format == ANDROID_BITMAP_FORMAT_RGBA_8888 && AndroidBitmap_lockPixels(e, b, &q) == 0) p = (uint8_t *)q;
    else e->ThrowNew(e->FindClass("java/lang/IllegalStateException"), "Picture memory not available");
  }
  ~Pixels() { if (p) AndroidBitmap_unlockPixels(env, bmp); }
};
template <class F> static void guard(JNIEnv *env, F f) {
  try { f(); } catch (const std::bad_alloc &) { env->ThrowNew(env->FindClass("java/lang/OutOfMemoryError"), "Not enough memory for this photo"); }
}

FN(jlong, create)(JNIEnv *, jobject, jint w, jint h) { return (jlong) new Engine(w, h); }
FN(void, free)(JNIEnv *, jobject, jlong h) { delete E(h); }
FN(jint, count)(JNIEnv *, jobject, jlong h) { return E(h)->count(); }
FN(void, addYuv)(JNIEnv *env, jobject, jlong h, jobject y, jint yRow, jobject u, jobject v, jint uvRow, jint uvPix) {
  auto *a = (const uint8_t *)env->GetDirectBufferAddress(y), *b = (const uint8_t *)env->GetDirectBufferAddress(u), *c = (const uint8_t *)env->GetDirectBufferAddress(v);
  if (!a || !b || !c) return;
  guard(env, [&] { E(h)->add(a, yRow, b, c, uvRow, uvPix); });
}
FN(void, addBitmap)(JNIEnv *env, jobject, jlong h, jobject bmp) {
  Pixels p(env, bmp);
  if (p.p && (int)p.info.width >= E(h)->width() && (int)p.info.height >= E(h)->height()) guard(env, [&] { E(h)->addRgba(p.p, p.info.stride); });
}
FN(jfloatArray, merge)(JNIEnv *env, jobject, jlong h) {
  float o[7] = {0};
  guard(env, [&] { Report r = E(h)->merge(); o[0] = r.frames; o[1] = r.reference; o[2] = r.used; o[3] = r.noise; o[4] = r.residual; o[5] = r.agreement; o[6] = r.sharpness; });
  if (env->ExceptionCheck()) return nullptr;
  jfloatArray a = env->NewFloatArray(7); env->SetFloatArrayRegion(a, 0, 7, o); return a;
}
FN(void, enlarge)(JNIEnv *env, jobject, jlong h, jint side) { guard(env, [&] { E(h)->enlarge(side); }); }
FN(jint, width)(JNIEnv *, jobject, jlong h) { return E(h)->width(); }
FN(jint, height)(JNIEnv *, jobject, jlong h) { return E(h)->height(); }
FN(jfloat, softness)(JNIEnv *, jobject, jlong h) { return E(h)->report().softness; }
static bool fits(Engine *e, const AndroidBitmapInfo &i, int rot) {
  int w = e->width(), h = e->height(); if (rot == 90 || rot == 270) std::swap(w, h);
  return (int)i.width == w && (int)i.height == h;
}
FN(void, plain)(JNIEnv *env, jobject, jlong h, jobject bmp, jint rot, jboolean mir) {
  Pixels p(env, bmp); if (p.p && fits(E(h), p.info, rot)) guard(env, [&] { E(h)->renderPlain(p.p, p.info.stride, rot, mir); });
}
FN(void, render)(JNIEnv *env, jobject, jlong h, jfloatArray set, jobject bmp, jint rot, jboolean mir) {
  float s[10]; env->GetFloatArrayRegion(set, 0, 10, s); if (env->ExceptionCheck()) return;
  Settings q; q.night = s[0]; q.hdr = s[1]; q.clarity = s[2]; q.clean = s[3]; q.colour = s[4]; q.warmth = s[5]; q.contrast = s[6]; q.fade = s[7]; q.mono = s[8]; q.crystal = s[9];
  Pixels p(env, bmp); if (p.p && fits(E(h), p.info, rot)) guard(env, [&] { E(h)->render(q, p.p, p.info.stride, rot, mir); });
}
FN(void, portrait)(JNIEnv *env, jobject, jobject bmp, jbyteArray mask, jint mw, jint mh, jfloat strength, jint light, jfloat fx, jfloat fy, jfloat fr) {
  if (env->GetArrayLength(mask) < mw * mh) return;
  std::vector<uint8_t> m((size_t)mw * mh); env->GetByteArrayRegion(mask, 0, mw * mh, (jbyte *)m.data());
  Pixels p(env, bmp); if (p.p) guard(env, [&] { portrait(p.p, p.info.stride, p.info.width, p.info.height, m.data(), mw, mh, strength, light, Face{fx, fy, fr}); });
}
