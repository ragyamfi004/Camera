#include "../app/src/main/cpp/engine.h"
using namespace aniwa;
extern "C" {
Engine *eng_new(int w, int h) { return new Engine(w, h); }
void eng_free(Engine *e) { delete e; }
void eng_rgba(Engine *e, const uint8_t *p, int stride) { e->addRgba(p, stride); }
void eng_merge(Engine *e, float *o) { Report r = e->merge(); o[0] = r.frames; o[1] = r.reference; o[2] = r.used; o[3] = r.noise; o[4] = r.residual; o[5] = r.agreement; o[6] = r.sharpness; }
void eng_plain(Engine *e, uint8_t *o, int stride, int rot, int mir) { e->renderPlain(o, stride, rot, mir); }
void eng_render(Engine *e, const float *s, uint8_t *o, int stride, int rot, int mir) {
  Settings q; q.night = s[0]; q.hdr = s[1]; q.clarity = s[2]; q.clean = s[3]; q.colour = s[4]; q.warmth = s[5]; q.contrast = s[6]; q.fade = s[7]; q.mono = s[8]; q.crystal = s[9];
  e->render(q, o, stride, rot, mir);
}
void eng_enlarge(Engine *e, int n) { e->enlarge(n); }
int eng_w(Engine *e) { return e->width(); }
int eng_h(Engine *e) { return e->height(); }
float eng_soft(Engine *e) { return e->report().softness; }
void eng_portrait(uint8_t *p, int stride, int w, int h, const uint8_t *m, int mw, int mh, float s, int light, float fx, float fy, float fr) { portrait(p, stride, w, h, m, mw, mh, s, light, Face{fx, fy, fr}); }
}
