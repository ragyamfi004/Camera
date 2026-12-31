// Aniwa photo engine: turns a burst of ordinary frames into one clean photo.
// No Android code in here, so the same engine runs and is tested on a computer.
#pragma once
#include <cstdint>
#include <memory>
#include <vector>

namespace aniwa {

template <class T> struct Plane {
  int w = 0, h = 0;
  std::vector<T> d;
  Plane() = default;
  Plane(int w_, int h_) : w(w_), h(h_), d((size_t)w_ * h_) {}
  T *row(int y) { return d.data() + (size_t)y * w; }
  const T *row(int y) const { return d.data() + (size_t)y * w; }
  T at(int x, int y) const {
    x = x < 0 ? 0 : x >= w ? w - 1 : x;
    y = y < 0 ? 0 : y >= h ? h - 1 : y;
    return d[(size_t)y * w + x];
  }
};

struct Frame {
  Plane<uint8_t> y, u, v; // chroma is half size each way
};

struct Settings {
  float night = 0;        // 0 normal, 1 night: allows far more brightening
  float hdr = 0.5f;       // 0..1 how hard to open shadows and hold highlights
  float clarity = 0.6f;   // 0..1 sharpening and local contrast
  float clean = 0.6f;     // 0..1 grain removal
  float colour = 0.5f;    // 0..1 how rich the colour is
  float warmth = 0;       // -1..1
  float contrast = 0;     // -1..1 extra look contrast
  float fade = 0;         // 0..1 lifted blacks
  float mono = 0;         // 0..1
  float crystal = 0;      // 0..1 undo lens softness and lift the milky veil of a cheap lens
};

struct Report {
  int frames = 0, reference = 0, used = 0;
  float noise = 0;        // grain in one frame, 0-255 scale
  float residual = 0;     // grain left after merging
  float agreement = 0;    // 0..1 how much of the burst could be merged
  float sharpness = 0;    // of the chosen frame
  float softness = 0;     // how many pixels the lens smears an edge
};

class Engine {
public:
  Engine(int w, int h) : w_(w & ~1), h_(h & ~1) {}
  int width() const { return w_; }
  int height() const { return h_; }
  // Planes laid out as Android gives them (any row and pixel stride).
  void add(const uint8_t *y, int yRow, const uint8_t *u, const uint8_t *v, int uvRow, int uvPix);
  void addRgba(const uint8_t *px, int stride);
  const Report &report() const { return rep_; }
  int count() const { return (int)frames_.size(); }
  Report merge();
  // Makes a smaller picture bigger, so its long side is at least this. Call after merge.
  void enlarge(int longSide);
  // One untouched frame, for before/after comparison.
  void renderPlain(uint8_t *rgba, int stride, int rotation, bool mirror) const;
  void render(const Settings &s, uint8_t *rgba, int stride, int rotation, bool mirror);

private:
  int w_, h_;
  std::vector<std::unique_ptr<Frame>> frames_;
  std::unique_ptr<Frame> ref_;
  Plane<uint16_t> my_, mu_, mv_;   // merged, 0..65280
  Plane<float> weight_;            // how many frames went into each area
  Report rep_;
};

// Light placed after the photo is taken. It only makes light stronger or weaker, the same for
// red, green and blue, so skin keeps its own colour. Golden is the one warm light.
enum Light { NONE, NATURAL, STUDIO, SIDE, STAGE, GOLDEN };
struct Face { float x = -1, y = -1, r = 0; }; // centre and half height, in pixels. r = 0: unknown

// Background blur and light. mask is 0..255 (255 = person), any size.
void portrait(uint8_t *rgba, int stride, int w, int h, const uint8_t *mask, int mw, int mh, float strength, int light = NONE, Face face = {});
// Sharpness of a picture, comparable between pictures of the same scene.
float sharpness(const Plane<uint8_t> &y);

} // namespace aniwa
