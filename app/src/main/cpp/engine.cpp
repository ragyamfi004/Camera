#include "engine.h"
#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <functional>
#include <thread>

namespace aniwa {
namespace {

constexpr int kSteps = 10;     // of lens-blur removal
constexpr float kGate = .9f;   // wiggles smaller than this many grains are left alone
constexpr float kScale = 256.f; // merged planes hold value * 256

inline float clampf(float v, float a, float b) { return v < a ? a : v > b ? b : v; }
inline int clampi(int v, int a, int b) { return v < a ? a : v > b ? b : v; }
inline float smooth(float a, float b, float x) {
  float t = clampf((x - a) / (b - a), 0, 1);
  return t * t * (3 - 2 * t);
}

void parallel(int n, int grain, const std::function<void(int, int)> &f) {
  int nt = std::max(1u, std::min(8u, std::thread::hardware_concurrency()));
  if (n <= grain || nt == 1) { f(0, n); return; }
  std::atomic<int> next{0};
  auto work = [&] {
    for (;;) {
      int a = next.fetch_add(grain);
      if (a >= n) return;
      f(a, std::min(n, a + grain));
    }
  };
  std::vector<std::thread> t;
  for (int i = 1; i < nt; i++) t.emplace_back(work);
  work();
  for (auto &x : t) x.join();
}

template <class T> Plane<T> half(const Plane<T> &s) {
  Plane<T> o(std::max(1, s.w / 2), std::max(1, s.h / 2));
  parallel(o.h, 32, [&](int a, int b) {
    for (int y = a; y < b; y++) {
      const T *p = s.row(std::min(2 * y, s.h - 1)), *q = s.row(std::min(2 * y + 1, s.h - 1));
      T *r = o.row(y);
      if (s.w < 2) { r[0] = p[0]; continue; }
      if (std::is_floating_point<T>::value)
        for (int x = 0; x < o.w; x++) r[x] = (T)((p[2 * x] + p[2 * x + 1] + q[2 * x] + q[2 * x + 1]) * .25f);
      else
        for (int x = 0; x < o.w; x++) r[x] = (T)((p[2 * x] + p[2 * x + 1] + q[2 * x] + q[2 * x + 1] + 2) >> 2);
    }
  });
  return o;
}

// Middle value of a list of non-negative numbers (or any other fraction).
float percentile(std::vector<float> &v, float p) {
  if (v.empty()) return 0;
  size_t k = std::min(v.size() - 1, (size_t)(v.size() * p));
  std::nth_element(v.begin(), v.begin() + k, v.end());
  return v[k];
}

void box(Plane<float> &p, int r) { // running average, edges repeated
  Plane<float> t(p.w, p.h);
  float n = 1.f / (2 * r + 1);
  parallel(p.h, 16, [&](int a, int b) {
    for (int y = a; y < b; y++) {
      const float *s = p.row(y);
      float *o = t.row(y), sum = 0;
      for (int x = -r; x <= r; x++) sum += s[clampi(x, 0, p.w - 1)];
      for (int x = 0; x < p.w; x++) {
        o[x] = sum * n;
        sum += s[std::min(p.w - 1, x + r + 1)] - s[std::max(0, x - r)];
      }
    }
  });
  parallel(p.w, 64, [&](int a, int b) {
    std::vector<float> sum(b - a, 0.f);
    for (int y = -r; y <= r; y++) {
      const float *s = t.row(clampi(y, 0, p.h - 1));
      for (int x = a; x < b; x++) sum[x - a] += s[x];
    }
    for (int y = 0; y < p.h; y++) {
      float *o = p.row(y);
      const float *add = t.row(std::min(p.h - 1, y + r + 1)), *sub = t.row(std::max(0, y - r));
      for (int x = a; x < b; x++) { o[x] = sum[x - a] * n; sum[x - a] += add[x] - sub[x]; }
    }
  });
}

template <class T> inline float bilinear(const Plane<T> &p, float x, float y) {
  x = clampf(x, 0, p.w - 1.f); y = clampf(y, 0, p.h - 1.f);
  int ix = (int)x, iy = (int)y, jx = std::min(ix + 1, p.w - 1), jy = std::min(iy + 1, p.h - 1);
  float fx = x - ix, fy = y - iy;
  const T *a = p.row(iy), *b = p.row(jy);
  return (a[ix] * (1 - fx) + a[jx] * fx) * (1 - fy) + (b[ix] * (1 - fx) + b[jx] * fx) * fy;
}

// ---- Lining frames up -------------------------------------------------------

struct Flow { // one shift per tile, in full-size pixels
  int gw = 0, gh = 0, tile = 1;
  std::vector<float> x, y;
};

using Pyramid = std::vector<Plane<uint8_t>>;

Pyramid pyramid(const Plane<uint8_t> &full) { // [0] is half size
  Pyramid p;
  p.push_back(half(full));
  while (p.size() < 5 && std::min(p.back().w, p.back().h) > 64) p.push_back(half(p.back()));
  return p;
}

int sad(const Plane<uint8_t> &a, const Plane<uint8_t> &b, int x, int y, int n, int dx, int dy, int step) {
  int x0 = std::max(std::max(0, x), -dx), x1 = std::min(std::min(a.w, x + n), b.w - dx);
  int y0 = std::max(std::max(0, y), -dy), y1 = std::min(std::min(a.h, y + n), b.h - dy);
  int cw = x1 - x0, ch = (y1 - y0 + step - 1) / step;
  if (cw < n / 3 || ch * step < n / 3) return 1 << 29;
  int s = 0;
  for (int j = y0; j < y1; j += step) {
    const uint8_t *p = a.row(j) + x0, *q = b.row(j + dy) + x0 + dx;
    int r = 0;
    for (int i = 0; i < cw; i++) r += std::abs((int)p[i] - (int)q[i]);
    s += r;
  }
  return (int)((int64_t)s * n * (n / step) / ((int64_t)cw * ch));
}

float parabola(float l, float c, float r) {
  float d = l - 2 * c + r;
  return d > 1e-3f ? clampf(.5f * (l - r) / d, -.5f, .5f) : 0.f;
}

Flow align(const Plane<uint8_t> &refFull, const Plane<uint8_t> &altFull, const Pyramid &ref, const Pyramid &alt) {
  int top = (int)ref.size() - 1, gx = 0, gy = 0;
  { // whole-picture shift first, so big hand shake is handled
    const auto &a = ref[top], &b = alt[top];
    int R = std::max(6, std::min(a.w, a.h) / 8);
    std::vector<int64_t> cost((size_t)(2 * R + 1), INT64_MAX);
    std::vector<int> bestx(2 * R + 1, 0);
    parallel(2 * R + 1, 1, [&](int s, int e) {
      for (int k = s; k < e; k++) {
        int dy = k - R;
        for (int dx = -R; dx <= R; dx++) {
          int64_t sum = 0, n = 0;
          for (int y = std::max(0, -dy); y < std::min(a.h, b.h - dy); y += 2) {
            int x0 = std::max(0, -dx), x1 = std::min(a.w, b.w - dx);
            const uint8_t *p = a.row(y), *q = b.row(y + dy) + dx;
            int r = 0;
            for (int x = x0; x < x1; x++) r += std::abs((int)p[x] - (int)q[x]);
            sum += r; n += x1 - x0;
          }
          int64_t c = sum * 4096 / std::max<int64_t>(1, n) + (std::abs(dx) + std::abs(dy)) * 8;
          if (c < cost[k]) { cost[k] = c; bestx[k] = dx; }
        }
      }
    });
    int k = (int)(std::min_element(cost.begin(), cost.end()) - cost.begin());
    gx = bestx[k]; gy = k - R;
  }
  Flow f; // in pixels of the current level while going down
  for (int l = top; l >= -1; l--) {
    const auto &a = l < 0 ? refFull : ref[l], &b = l < 0 ? altFull : alt[l];
    int n = l < 0 ? 64 : l == 0 ? 32 : 16, step = l < 0 ? 2 : 1;
    int R = l == top ? 3 : l >= 1 ? 2 : l == 0 ? 2 : 1;
    Flow g;
    g.tile = n; g.gw = (a.w + n - 1) / n; g.gh = (a.h + n - 1) / n;
    g.x.resize(g.gw * g.gh); g.y.resize(g.gw * g.gh);
    parallel(g.gh, 1, [&](int s, int e) {
      for (int ty = s; ty < e; ty++)
        for (int tx = 0; tx < g.gw; tx++) {
          int px = tx * n, py = ty * n, cand[4][2], nc = 0;
          if (f.gw == 0) { cand[nc][0] = gx; cand[nc++][1] = gy; }
          else {
            float cx = (px + n * .5f) / 2 / f.tile - .5f, cy = (py + n * .5f) / 2 / f.tile - .5f;
            int ix = (int)std::floor(cx), iy = (int)std::floor(cy);
            int nx = clampi((int)std::lround(cx), 0, f.gw - 1), ny = clampi((int)std::lround(cy), 0, f.gh - 1);
            int ox = clampi(nx == ix ? ix + 1 : ix, 0, f.gw - 1), oy = clampi(ny == iy ? iy + 1 : iy, 0, f.gh - 1);
            int ids[3] = {ny * f.gw + nx, ny * f.gw + ox, oy * f.gw + nx};
            for (int id : ids) { cand[nc][0] = (int)std::lround(2 * f.x[id]); cand[nc++][1] = (int)std::lround(2 * f.y[id]); }
          }
          int bx = cand[0][0], by = cand[0][1], best = sad(a, b, px, py, n, bx, by, step);
          for (int c = 1; c < nc; c++) {
            if (cand[c][0] == bx && cand[c][1] == by) continue;
            int s2 = sad(a, b, px, py, n, cand[c][0], cand[c][1], step);
            if (s2 < best - n) { best = s2; bx = cand[c][0]; by = cand[c][1]; }
          }
          int ox = bx, oy = by, pen = std::max(1, n * n / step / 48);
          for (int dy = -R; dy <= R; dy++)
            for (int dx = -R; dx <= R; dx++) {
              if (!dx && !dy) continue;
              int c = sad(a, b, px, py, n, ox + dx, oy + dy, step) + pen * (std::abs(dx) + std::abs(dy));
              if (c < best) { best = c; bx = ox + dx; by = oy + dy; }
            }
          float fx = (float)bx, fy = (float)by;
          if (l < 0) {
            float c = (float)sad(a, b, px, py, n, bx, by, step);
            float xl = (float)sad(a, b, px, py, n, bx - 1, by, step), xr = (float)sad(a, b, px, py, n, bx + 1, by, step);
            float yl = (float)sad(a, b, px, py, n, bx, by - 1, step), yr = (float)sad(a, b, px, py, n, bx, by + 1, step);
            if (std::max(std::max(xl, xr), std::max(yl, yr)) < (1 << 28)) { fx += parabola(xl, c, xr); fy += parabola(yl, c, yr); }
          }
          g.x[ty * g.gw + tx] = fx; g.y[ty * g.gw + tx] = fy;
        }
    });
    // Middle value of the neighbours removes wrong guesses in flat areas.
    Flow m = g;
    for (int ty = 0; ty < g.gh; ty++)
      for (int tx = 0; tx < g.gw; tx++) {
        float vx[9], vy[9]; int k = 0;
        for (int j = -1; j <= 1; j++) for (int i = -1; i <= 1; i++) {
          int id = clampi(ty + j, 0, g.gh - 1) * g.gw + clampi(tx + i, 0, g.gw - 1);
          vx[k] = g.x[id]; vy[k++] = g.y[id];
        }
        std::nth_element(vx, vx + 4, vx + 9); std::nth_element(vy, vy + 4, vy + 9);
        m.x[ty * g.gw + tx] = vx[4]; m.y[ty * g.gw + tx] = vy[4];
      }
    f = std::move(m);
  }
  return f;
}

// Shift for every 4th pixel along a row, blended between tiles.
void flowRow(const Flow &f, float y, int n, int stepPx, float *ox, float *oy) {
  float gy = clampf((y + .5f) / f.tile - .5f, 0, f.gh - 1.f);
  int y0 = (int)gy, y1 = std::min(y0 + 1, f.gh - 1); float ty = gy - y0;
  for (int i = 0; i < n; i++) {
    float gx = clampf((i * stepPx + .5f * stepPx) / f.tile - .5f, 0, f.gw - 1.f);
    int x0 = (int)gx, x1 = std::min(x0 + 1, f.gw - 1); float tx = gx - x0;
    auto mix = [&](const std::vector<float> &v) {
      return (v[y0 * f.gw + x0] * (1 - tx) + v[y0 * f.gw + x1] * tx) * (1 - ty) + (v[y1 * f.gw + x0] * (1 - tx) + v[y1 * f.gw + x1] * tx) * ty;
    };
    ox[i] = mix(f.x); oy[i] = mix(f.y);
  }
}

inline void cubic(float t, float *w) {
  float t2 = t * t, t3 = t2 * t;
  w[0] = -.5f * t3 + t2 - .5f * t; w[1] = 1.5f * t3 - 2.5f * t2 + 1;
  w[2] = -1.5f * t3 + 2 * t2 + .5f * t; w[3] = .5f * t3 - .5f * t2;
}

// How far the lens spreads a sharp edge, in pixels. Blurring the picture a known amount
// more and watching how much the steepest edges drop gives the blur already there.
float lensBlur(const Plane<uint16_t> &p, float noise) {
  static const float g[4] = {.39905f, .24204f, .05401f, .00443f}; // blur of 1 pixel
  std::vector<float> all;
  std::vector<std::pair<float, float>> edges;
  std::vector<float> v(p.w), b(p.w);
  for (int y = 4; y < p.h - 4; y += std::max(4, p.h / 400)) {
    for (int x = 0; x < p.w; x++) {
      v[x] = p.row(y)[x] * g[0];
      for (int k = 1; k < 4; k++) v[x] += (p.row(y - k)[x] + p.row(y + k)[x]) * g[k];
    }
    for (int x = 3; x < p.w - 3; x++) { b[x] = v[x] * g[0]; for (int k = 1; k < 4; k++) b[x] += (v[x - k] + v[x + k]) * g[k]; }
    const uint16_t *r = p.row(y);
    auto d = [&](int x) { return std::fabs((float)r[x + 1] - r[x - 1]) / 2 / kScale; };
    for (int x = 6; x < p.w - 6; x++) {
      float c = d(x);
      if (c < std::max(4.f, 5 * noise) || c < d(x - 1) || c < d(x + 1) || r[x] > 250 * kScale) continue; // steepest point of an edge
      edges.emplace_back(c, std::fabs(b[x + 1] - b[x - 1]) / 2 / kScale); all.push_back(c);
    }
  }
  if (edges.size() < 200) return 0;
  float cut = percentile(all, .7f);
  std::vector<float> s;
  for (auto &e : edges) if (e.first >= cut && e.second > .1f) { float q = e.first / e.second; s.push_back(q > 1.02f ? 1 / std::sqrt(q * q - 1) : 3.f); }
  return percentile(s, .3f);
}

// Undoes a known amount of blur step by step (Richardson-Lucy), without raising grain.
void deblur(Plane<uint16_t> &p, float sigma, float strength, const std::function<float(int, int)> &grain) {
  int R = std::min(11, (int)std::ceil(3 * sigma));
  std::vector<float> g(R + 1); float sum = 0;
  for (int i = 0; i <= R; i++) { g[i] = std::exp(-.5f * i * i / (sigma * sigma)); sum += i ? 2 * g[i] : g[i]; }
  for (auto &x : g) x /= sum;
  const Plane<uint16_t> src = p;
  const int W = p.w, H = p.h, B = 96, M = 3 * R, IT = kSteps;
  parallel((H + B - 1) / B, 1, [&](int a, int z) {
    int maxH = B + 2 * M;
    std::vector<float> o((size_t)W * maxH), e, t((size_t)W * maxH), q((size_t)W * maxH), n(W), pad(W + 2 * R), lo((size_t)W * maxH), hi((size_t)W * maxH);
    for (int k = a; k < z; k++) {
      int y0 = k * B, y1 = std::min(H, y0 + B), h = y1 - y0 + 2 * M;
      for (int y = 0; y < h; y++) { const uint16_t *s = src.row(clampi(y0 - M + y, 0, H - 1)); float *d = &o[(size_t)y * W]; for (int x = 0; x < W; x++) d[x] = s[x] / kScale + 4.f; }
      e = o;
      auto blur = [&](const std::vector<float> &in, std::vector<float> &out) {
        for (int y = 0; y < h; y++) {
          float *d = &t[(size_t)y * W]; const float *s = &in[(size_t)y * W];
          for (int x = 0; x < W; x++) d[x] = s[x] * g[0];
          for (int i = 1; i <= R; i++) { const float *u = &in[(size_t)std::max(0, y - i) * W], *v = &in[(size_t)std::min(h - 1, y + i) * W]; float gi = g[i]; for (int x = 0; x < W; x++) d[x] += (u[x] + v[x]) * gi; }
        }
        for (int y = 0; y < h; y++) {
          const float *s = &t[(size_t)y * W]; float *d = &out[(size_t)y * W];
          for (int i = 0; i < R; i++) { pad[i] = s[0]; pad[W + R + i] = s[W - 1]; }
          std::copy(s, s + W, pad.begin() + R);
          const float *c = &pad[R];
          for (int x = 0; x < W; x++) d[x] = c[x] * g[0];
          for (int i = 1; i <= R; i++) { float gi = g[i]; for (int x = 0; x < W; x++) d[x] += (c[x - i] + c[x + i]) * gi; }
        }
      };
      for (int it = 0; it < IT; it++) {
        blur(e, q);
        for (int y = 0; y < h; y++) {
          int Y = clampi(y0 - M + y, 0, H - 1);
          for (int x = 0; x < W; x += 32) { float v = grain(x, Y); v = v * v + 1e-3f; for (int i = x; i < std::min(W, x + 32); i++) n[i] = v; }
          float *s = &q[(size_t)y * W]; const float *ob = &o[(size_t)y * W];
          for (int x = 0; x < W; x++) { float d = ob[x] - s[x], w = d * d / (d * d + n[x]); s[x] = 1 + w * d / std::max(1.f, s[x]); }
        }
        blur(q, q);
        for (size_t i = 0; i < (size_t)W * h; i++) e[i] = clampf(e[i] * q[i], .5f, 262.f);
      }
      // Never go far past what was really there, so edges get no white outline.
      for (int y = 0; y < h; y++) for (int x = 0; x < W; x++) {
        const float *s = &o[(size_t)y * W]; int l2 = std::max(0, x - 2), l1 = std::max(0, x - 1), r1 = std::min(W - 1, x + 1), r2 = std::min(W - 1, x + 2);
        lo[(size_t)y * W + x] = std::min({s[l2], s[l1], s[x], s[r1], s[r2]}); hi[(size_t)y * W + x] = std::max({s[l2], s[l1], s[x], s[r1], s[r2]});
      }
      for (int y = y0; y < y1; y++) {
        int j = y - y0 + M; uint16_t *d = p.row(y);
        const float *L[5], *U[5];
        for (int i = 0; i < 5; i++) { L[i] = &lo[(size_t)clampi(j - 2 + i, 0, h - 1) * W]; U[i] = &hi[(size_t)clampi(j - 2 + i, 0, h - 1) * W]; }
        for (int x = 0; x < W; x++) {
          float mn = std::min({L[0][x], L[1][x], L[2][x], L[3][x], L[4][x]}), mx = std::max({U[0][x], U[1][x], U[2][x], U[3][x], U[4][x]}), room = .07f * (mx - mn) + .5f;
          float ob = o[(size_t)j * W + x], v = clampf(e[(size_t)j * W + x], mn - room, mx + room);
          d[x] = (uint16_t)clampf((ob + (v - ob) * strength - 4.f) * kScale + .5f, 0, 65280);
        }
      }
    }
  });
}

template <class T> Plane<T> resize(const Plane<T> &s, int w, int h) { // smooth enlarging
  Plane<T> o(w, h);
  parallel(h, 16, [&](int a, int b) {
    std::vector<float> t(s.w);
    for (int y = a; y < b; y++) {
      float fy = (y + .5f) * s.h / h - .5f; int iy = (int)std::floor(fy); float wy[4]; cubic(fy - iy, wy);
      std::fill(t.begin(), t.end(), 0.f);
      for (int j = 0; j < 4; j++) { const T *r = s.row(clampi(iy - 1 + j, 0, s.h - 1)); for (int x = 0; x < s.w; x++) t[x] += r[x] * wy[j]; }
      for (int x = 0; x < w; x++) {
        float fx = (x + .5f) * s.w / w - .5f; int ix = (int)std::floor(fx); float wx[4]; cubic(fx - ix, wx); float v = 0;
        for (int j = 0; j < 4; j++) v += t[clampi(ix - 1 + j, 0, s.w - 1)] * wx[j];
        o.row(y)[x] = (T)clampf(v + .5f, 0, 65280);
      }
    }
  });
  return o;
}

struct Matched { Flow flow; Plane<float> k; float gain = 1; };

// Writes a pixel to where it belongs after turning the picture upright.
struct Placer {
  uint8_t *base; int stride, w, h, rot; bool mir;
  inline uint8_t *at(int x, int y) const {
    int X, Y;
    switch (rot) {
      case 90: X = h - 1 - y; Y = x; break;
      case 180: X = w - 1 - x; Y = h - 1 - y; break;
      case 270: X = y; Y = w - 1 - x; break;
      default: X = x; Y = y;
    }
    if (mir) X = ((rot == 90 || rot == 270) ? h : w) - 1 - X;
    return base + (size_t)Y * stride + X * 4;
  }
};

inline uint8_t to8(float v) { return (uint8_t)clampi((int)(v + .5f), 0, 255); }

} // namespace

float sharpness(const Plane<uint8_t> &full) {
  // Strength of the strongest edges, at a size where grain is averaged away but
  // blur still shows. The typical wiggle (grain) is taken off first.
  Plane<uint8_t> a = half(full), b = half(a);
  float total = 0;
  for (const auto *p : {&a, &b}) {
    std::vector<int64_t> hist(1025, 0);
    int64_t n = 0;
    for (int y = p->h / 10 + 1; y < p->h - p->h / 10 - 1; y += 2) {
      const uint8_t *r = p->row(y), *u = p->row(y - 1), *d = p->row(y + 1);
      for (int x = p->w / 10 + 1; x < p->w - p->w / 10 - 1; x++) { hist[std::min(1024, std::abs(4 * r[x] - r[x - 1] - r[x + 1] - u[x] - d[x]))]++; n++; }
    }
    if (!n) continue;
    int64_t c = 0; int med = 0;
    while (med < 1024 && (c += hist[med]) < n / 2) med++;
    double s = 0, k = 0;
    for (int i = 1024; i >= 0 && k < n * .02; i--) { s += (double)i * hist[i]; k += hist[i]; }
    float top = (float)(s / std::max(1.0, k)), g = med / .6745f * 2.4f;
    total += std::sqrt(std::max(.01f, top * top - g * g));
  }
  return total;
}

void Engine::add(const uint8_t *y, int yRow, const uint8_t *u, const uint8_t *v, int uvRow, int uvPix) {
  auto f = std::make_unique<Frame>();
  f->y = Plane<uint8_t>(w_, h_); f->u = Plane<uint8_t>(w_ / 2, h_ / 2); f->v = Plane<uint8_t>(w_ / 2, h_ / 2);
  parallel(h_, 64, [&](int a, int b) { for (int j = a; j < b; j++) memcpy(f->y.row(j), y + (size_t)j * yRow, w_); });
  parallel(h_ / 2, 64, [&](int a, int b) {
    for (int j = a; j < b; j++) {
      const uint8_t *p = u + (size_t)j * uvRow, *q = v + (size_t)j * uvRow;
      uint8_t *o = f->u.row(j), *r = f->v.row(j);
      for (int x = 0; x < w_ / 2; x++) { o[x] = p[x * uvPix]; r[x] = q[x * uvPix]; }
    }
  });
  frames_.push_back(std::move(f));
}

void Engine::addRgba(const uint8_t *px, int stride) {
  auto f = std::make_unique<Frame>();
  f->y = Plane<uint8_t>(w_, h_); f->u = Plane<uint8_t>(w_ / 2, h_ / 2); f->v = Plane<uint8_t>(w_ / 2, h_ / 2);
  parallel(h_ / 2, 32, [&](int a, int b) {
    for (int j = a; j < b; j++)
      for (int x = 0; x < w_ / 2; x++) {
        float R = 0, G = 0, B = 0;
        for (int k = 0; k < 4; k++) {
          int X = 2 * x + (k & 1), Y = 2 * j + (k >> 1);
          const uint8_t *p = px + (size_t)Y * stride + X * 4;
          f->y.row(Y)[X] = to8(.299f * p[0] + .587f * p[1] + .114f * p[2]);
          R += p[0]; G += p[1]; B += p[2];
        }
        R *= .25f; G *= .25f; B *= .25f;
        f->u.row(j)[x] = to8(128 - .168736f * R - .331264f * G + .5f * B);
        f->v.row(j)[x] = to8(128 + .5f * R - .418688f * G - .081312f * B);
      }
  });
  frames_.push_back(std::move(f));
}

Report Engine::merge() {
  const int N = count();
  rep_ = Report(); rep_.frames = N;
  if (!N) return rep_;
  // 1. The sharpest frame leads. This is what beats shaky hands.
  std::vector<float> sh(N);
  for (int i = 0; i < N; i++) sh[i] = sharpness(frames_[i]->y);
  int R = (int)(std::max_element(sh.begin(), sh.end()) - sh.begin());
  rep_.reference = R; rep_.sharpness = sh[R];
  const Frame &ref = *frames_[R];
  Pyramid rp = pyramid(ref.y);
  const Plane<uint8_t> &rq = rp[std::min<size_t>(1, rp.size() - 1)]; // quarter size
  const int qs = rp.size() > 1 ? 4 : 2;
  Plane<uint8_t> ru = half(ref.u), rv = half(ref.v);
  Plane<float> local(rq.w, rq.h); // how busy each area is
  parallel(rq.h, 32, [&](int a, int b) {
    for (int y = a; y < b; y++) for (int x = 0; x < rq.w; x++) {
      int lo = 255, hi = 0;
      for (int j = -1; j <= 1; j++) for (int i = -1; i <= 1; i++) { int v = rq.at(x + i, y + j); lo = std::min(lo, v); hi = std::max(hi, v); }
      local.row(y)[x] = (float)(hi - lo);
    }
  });
  // 2. Line up every other frame and find what moved.
  std::vector<std::unique_ptr<Matched>> m(N);
  std::vector<float> noise;
  for (int i = 0; i < N; i++) {
    if (i == R || sh[i] < .74f * sh[R]) continue; // a shaken frame would only add blur
    const Frame &alt = *frames_[i];
    Pyramid ap = pyramid(alt.y);
    auto mt = std::make_unique<Matched>();
    double sr = 0, sa = 0;
    for (auto v : rp.back().d) sr += v;
    for (auto v : ap.back().d) sa += v;
    mt->gain = clampf((float)(sr / std::max(1.0, sa)), .8f, 1.25f);
    mt->flow = align(ref.y, alt.y, rp, ap);
    { // real grain: how two lined-up frames differ
      std::vector<float> d;
      std::vector<float> fx(w_ / 8 + 1), fy(w_ / 8 + 1);
      for (int y = 8; y < h_ - 8; y += std::max(8, h_ / 120)) {
        flowRow(mt->flow, (float)y, w_ / 8, 8, fx.data(), fy.data());
        for (int x = 2; x < w_ / 8 - 2; x++) {
          float a = ref.y.row(y)[x * 8 + 4], b = alt.y.at((int)std::lround(x * 8 + 4 + fx[x]), (int)std::lround(y + fy[x]));
          if (a > 4 && a < 250) d.push_back(std::fabs(a - b * mt->gain));
        }
      }
      noise.push_back(percentile(d, .4f) / .5244f / 1.4142f);
    }
    const Plane<uint8_t> &aq = ap[std::min<size_t>(1, ap.size() - 1)];
    Plane<uint8_t> au = half(alt.u), av = half(alt.v);
    Plane<float> diff(rq.w, rq.h), cdiff(rq.w, rq.h);
    parallel(rq.h, 16, [&](int a, int b) {
      std::vector<float> fx(rq.w), fy(rq.w);
      for (int y = a; y < b; y++) {
        flowRow(mt->flow, (y + .5f) * qs, rq.w, qs, fx.data(), fy.data());
        for (int x = 0; x < rq.w; x++) {
          float X = x + fx[x] / qs, Y = y + fy[x] / qs;
          diff.row(y)[x] = bilinear(aq, X, Y) * mt->gain - rq.row(y)[x];
          float cx = X * au.w / rq.w, cy = Y * au.h / rq.h;
          int ux = std::min(ru.w - 1, x * ru.w / rq.w), uy = std::min(ru.h - 1, y * ru.h / rq.h);
          cdiff.row(y)[x] = std::fabs(bilinear(au, cx, cy) - ru.row(uy)[ux]) + std::fabs(bilinear(av, cx, cy) - rv.row(uy)[ux]);
        }
      }
    });
    box(diff, 1); box(cdiff, 1);
    std::vector<float> ds, cs;
    for (size_t k = 0; k < diff.d.size(); k += 7) { ds.push_back(std::fabs(diff.d[k])); cs.push_back(cdiff.d[k]); }
    float sd = percentile(ds, .5f) / .6745f, sc = percentile(cs, .5f);
    sd = std::min(sd, 6.f); sc = std::min(sc, 8.f);
    float t0 = std::max(3.f, 3.2f * sd), c0 = std::max(5.f, 2.5f * sc), rel = clampf(sh[i] / sh[R], .3f, 1.f);
    Plane<float> k(rq.w, rq.h);
    parallel(rq.h, 32, [&](int a, int b) {
      for (int y = a; y < b; y++) for (int x = 0; x < rq.w; x++) {
        float e = std::fabs(diff.row(y)[x]) / (t0 + .12f * local.row(y)[x]), c = cdiff.row(y)[x] / (c0 + .06f * local.row(y)[x]);
        e = std::max(e, c); e *= e; e *= e;
        k.row(y)[x] = rel * rel / (1 + e);
      }
    });
    mt->k = Plane<float>(rq.w, rq.h); // spread distrust a little so moving edges leave no ghost
    parallel(rq.h, 32, [&](int a, int b) {
      for (int y = a; y < b; y++) for (int x = 0; x < rq.w; x++) {
        float v = 9;
        for (int j = -1; j <= 1; j++) for (int q = -1; q <= 1; q++) v = std::min(v, k.at(x + q, y + j));
        mt->k.row(y)[x] = v < .06f ? 0 : v;
      }
    });
    m[i] = std::move(mt);
  }
  // 3. Average them.
  my_ = Plane<uint16_t>(w_, h_); mu_ = Plane<uint16_t>(w_ / 2, h_ / 2); mv_ = Plane<uint16_t>(w_ / 2, h_ / 2);
  weight_ = Plane<float>(rq.w, rq.h);
  std::fill(weight_.d.begin(), weight_.d.end(), 1.f);
  for (auto &mt : m) if (mt) { rep_.used++; for (size_t k = 0; k < weight_.d.size(); k++) weight_.d[k] += mt->k.d[k]; }
  rep_.used++;
  parallel(h_ / 2, 8, [&](int a, int b) {
    int n4 = w_ / 4 + 2, n2 = w_ / 2;
    std::vector<float> acc(w_), wt(w_), fx(n4), fy(n4), kr(n4), au(n2), av(n2), aw(n2);
    auto kRow = [&](const Plane<float> &k, float y) {
      for (int i = 0; i < n4; i++) kr[i] = bilinear(k, (i * 4 + 2.f) / qs - .5f, (y + .5f) / qs - .5f);
    };
    for (int hy = a; hy < b; hy++) {
      for (int y = 2 * hy; y < 2 * hy + 2; y++) {
        const uint8_t *r = ref.y.row(y);
        for (int x = 0; x < w_; x++) { acc[x] = r[x]; wt[x] = 1; }
        for (int i = 0; i < N; i++) {
          if (!m[i]) continue;
          const auto &src = frames_[i]->y;
          flowRow(m[i]->flow, (float)y, n4, 4, fx.data(), fy.data());
          kRow(m[i]->k, (float)y);
          float g = m[i]->gain;
          for (int c = 0; c * 4 < w_; c++) { // 4 pixels share one shift
            float k = kr[c];
            if (k <= 0) continue;
            float sx = c * 4 + fx[c], sy = y + fy[c];
            int ix = (int)std::floor(sx), iy = (int)std::floor(sy);
            float wx[4], wy[4]; cubic(sx - ix, wx); cubic(sy - iy, wy);
            int e = std::min(4, w_ - c * 4);
            float t[7];
            if (ix >= 1 && iy >= 1 && ix + 6 < w_ && iy + 3 < h_) {
              const uint8_t *p0 = src.row(iy - 1) + ix - 1, *p1 = p0 + w_, *p2 = p1 + w_, *p3 = p2 + w_;
              for (int q = 0; q < 7; q++) t[q] = p0[q] * wy[0] + p1[q] * wy[1] + p2[q] * wy[2] + p3[q] * wy[3];
            } else {
              for (int q = 0; q < 7; q++) { t[q] = 0; for (int j = 0; j < 4; j++) t[q] += wy[j] * src.at(ix - 1 + q, iy - 1 + j); }
            }
            for (int q = 0; q < e; q++) {
              float v = t[q] * wx[0] + t[q + 1] * wx[1] + t[q + 2] * wx[2] + t[q + 3] * wx[3];
              acc[c * 4 + q] += v * g * k; wt[c * 4 + q] += k;
            }
          }
        }
        uint16_t *o = my_.row(y);
        for (int x = 0; x < w_; x++) o[x] = (uint16_t)clampf(acc[x] / wt[x] * kScale + .5f, 0, 65280);
      }
      const uint8_t *ur = ref.u.row(hy), *vr = ref.v.row(hy);
      for (int x = 0; x < n2; x++) { au[x] = ur[x]; av[x] = vr[x]; aw[x] = 1; }
      for (int i = 0; i < N; i++) {
        if (!m[i]) continue;
        flowRow(m[i]->flow, 2.f * hy, n4, 4, fx.data(), fy.data());
        kRow(m[i]->k, 2.f * hy);
        for (int x = 0; x < n2; x++) {
          float k = kr[x / 2];
          if (k <= 0) continue;
          float sx = x + fx[x / 2] * .5f, sy = hy + fy[x / 2] * .5f;
          au[x] += bilinear(frames_[i]->u, sx, sy) * k; av[x] += bilinear(frames_[i]->v, sx, sy) * k; aw[x] += k;
        }
      }
      uint16_t *ou = mu_.row(hy), *ov = mv_.row(hy);
      for (int x = 0; x < n2; x++) {
        ou[x] = (uint16_t)clampf(au[x] / aw[x] * kScale + .5f, 0, 65280);
        ov[x] = (uint16_t)clampf(av[x] / aw[x] * kScale + .5f, 0, 65280);
      }
    }
  });
  if (!noise.empty()) rep_.noise = percentile(noise, .5f);
  else { // one frame only: judge grain from the quietest areas
    // Saved photos have soft, blotchy grain, so look at half size as well.
    auto quiet = [](const Plane<uint8_t> &q) {
      std::vector<float> d;
      for (int y = 0; y + 9 < q.h; y += std::max(8, q.h / 160))
        for (int x = 0; x + 9 < q.w; x += 12) {
          float s = 0;
          for (int j = 0; j < 8; j += 2) for (int i = 0; i < 8; i += 2) {
            const uint8_t *p = q.row(y + j) + x + i, *n = q.row(y + j + 1) + x + i;
            float v = (p[0] - p[1] - n[0] + n[1]) * .5f; s += v * v;
          }
          float mean = q.row(y + 4)[x + 4];
          if (mean > 8 && mean < 247) d.push_back(std::sqrt(s / 16));
        }
      return percentile(d, .2f);
    };
    rep_.noise = std::min(12.f, std::max(quiet(ref.y) * 1.15f, quiet(rp[0]) * 2.6f));
  }
  std::vector<float> ws(weight_.d);
  float mid = percentile(ws, .5f);
  rep_.residual = rep_.noise / std::sqrt(mid);
  rep_.agreement = N > 1 ? clampf((mid - 1) / (N - 1), 0, 1) : 1;
  ref_ = std::move(frames_[R]);
  frames_.clear();
  return rep_;
}

void Engine::enlarge(int longSide) {
  int m = std::max(w_, h_);
  if (my_.d.empty() || m >= longSide) return;
  float k = std::min(4.f, (float)longSide / m);
  int w = (int)std::lround(w_ * k / 2) * 2, h = (int)std::lround(h_ * k / 2) * 2;
  my_ = resize(my_, w, h); mu_ = resize(mu_, w / 2, h / 2); mv_ = resize(mv_, w / 2, h / 2);
  w_ = w; h_ = h; ref_.reset();
}

void Engine::renderPlain(uint8_t *rgba, int stride, int rotation, bool mirror) const {
  if (!ref_) return;
  Placer pl{rgba, stride, w_, h_, rotation, mirror};
  parallel(h_, 32, [&](int a, int b) {
    for (int y = a; y < b; y++) {
      const uint8_t *Y = ref_->y.row(y), *U = ref_->u.row(y / 2), *V = ref_->v.row(y / 2);
      for (int x = 0; x < w_; x++) {
        float l = Y[x], u = U[x / 2] - 128.f, v = V[x / 2] - 128.f;
        uint8_t *o = pl.at(x, y);
        o[0] = to8(l + 1.402f * v); o[1] = to8(l - .344136f * u - .714136f * v); o[2] = to8(l + 1.772f * u); o[3] = 255;
      }
    }
  });
}

void Engine::render(const Settings &s, uint8_t *rgba, int stride, int rotation, bool mirror) {
  if (my_.d.empty()) return;
  const int W = w_, H = h_;
  const float qx = (float)weight_.w / W, qy = (float)weight_.h / H;
  const float noise = rep_.noise, clean = s.clean;
  // Grain still left at a pixel, from how many frames reached it.
  auto left = [&](float x, float y) { return noise / std::sqrt(std::max(1.f, bilinear(weight_, (x + .5f) * qx - .5f, (y + .5f) * qy - .5f))); };

  auto dark = [](float v) { return 1 + .9f * std::max(0.f, 1 - v / (70 * kScale)); }; // shadows are grainier

  // 1. Remove remaining grain while keeping edges.
  Plane<uint16_t> den(W, H);
  auto smoothLuma = [&](const Plane<uint16_t> &in, Plane<uint16_t> &out, int st, float amount) {
    parallel(H, 16, [&](int a, int b) {
      for (int y = a; y < b; y++) {
        const uint16_t *r[5];
        for (int j = -2; j <= 2; j++) r[j + 2] = in.row(clampi(y + j * st, 0, H - 1));
        uint16_t *o = out.row(y);
        static const float g[3] = {1.f, .7f, .25f};
        for (int bx = 0; bx < W; bx += 16) {
          float sg = left(bx + 8.f, (float)y) * std::pow(dark(r[2][std::min(W - 1, bx + 8)]), 1 + s.crystal) * amount * kScale, inv = 1.f / std::max(1.f, sg * sg);
          int e = std::min(W, bx + 16);
          if (sg < .25f * kScale) { memcpy(o + bx, r[2] + bx, (e - bx) * 2); continue; }
          if (bx < 2 * st || e + 2 * st >= W) {
            for (int x = bx; x < e; x++) {
              float c = r[2][x], S = 0, Q = 0;
              for (int j = 0; j < 5; j++) for (int i = -2; i <= 2; i++) {
                float v = r[j][clampi(x + i * st, 0, W - 1)], d = v - c, k = g[std::abs(j - 2)] * g[std::abs(i)] / (1 + d * d * inv * (1 + d * d * inv));
                S += v * k; Q += k;
              }
              o[x] = (uint16_t)(S / Q + .5f);
            }
            continue;
          }
          float S[16] = {0}, Q[16] = {0};
          for (int j = 0; j < 5; j++) for (int i = -2; i <= 2; i++) {
            const uint16_t *p = r[j] + bx + i * st, *c = r[2] + bx;
            float gg = g[std::abs(j - 2)] * g[std::abs(i)];
            for (int x = 0; x < e - bx; x++) {
              float v = p[x], d = v - c[x], t = d * d * inv, k = gg / (1 + t * (1 + t));
              S[x] += v * k; Q[x] += k;
            }
          }
          for (int x = 0; x < e - bx; x++) o[bx + x] = (uint16_t)(S[x] / Q[x] + .5f);
        }
      }
    });
  };
  float res = rep_.residual;
  if (clean > 0 && res > .3f) {
    if (res * clean > 1.1f) { Plane<uint16_t> t(W, H); smoothLuma(my_, t, 2, (1.7f + .3f * s.crystal) * clean); smoothLuma(t, den, 1, (1.6f + .4f * s.crystal) * clean); }
    else smoothLuma(my_, den, 1, (2.f + .6f * s.crystal) * clean);
  } else den.d = my_.d;

  // 1b. Undo the softness of the lens, measured from this very photo.
  if (s.crystal > 0) {
    float keep = 1 - .55f * std::min(1.f, clean), blur = lensBlur(den, res * keep);
    if (blur > 1.5f) blur = std::max(blur, 2 * lensBlur(half(den), res * keep * .6f)); // very soft or zoomed: judge it from further back
    rep_.softness = blur;
    float undo = std::sqrt(std::max(0.f, std::min(blur, 3.6f) * std::min(blur, 3.6f) - .42f * .42f));
    if (undo > .35f) deblur(den, undo, s.crystal, [&](int x, int y) { return (left(x + 16.f, (float)y) * keep + .2f) * std::pow(dark(den.row(y)[std::min(W - 1, x + 16)]), 1.6f) * kGate; });
  }

  // 2. Colour speckle goes further, because eyes do not miss fine colour detail.
  Plane<uint16_t> cu = mu_, cv = mv_, hy = half(den);
  if (clean > 0) {
    Plane<uint16_t> tu(cu.w, cu.h), tv(cu.w, cu.h);
    float sc = std::max(.8f, res) * kScale * clean;
    for (int st : {1, 2, 4}) {
      if (st == 4 && res < .8f) break;
      float ic = 1.f / (sc * sc * 9.f), iy = 1.f / std::pow(std::max(5.f * kScale, 5 * sc), 2.f);
      parallel(cu.h, 16, [&](int a, int b) {
        for (int y = a; y < b; y++) for (int x = 0; x < cu.w; x++) {
          float U = cu.row(y)[x], V = cv.row(y)[x], L = hy.row(y)[x], su = 0, sv = 0, q = 0;
          for (int j = -1; j <= 1; j++) {
            int Y = clampi(y + j * st, 0, cu.h - 1);
            const uint16_t *pu = cu.row(Y), *pv = cv.row(Y), *pl = hy.row(Y);
            for (int i = -1; i <= 1; i++) {
              int X = clampi(x + i * st, 0, cu.w - 1);
              float du = pu[X] - U, dv = pv[X] - V, dl = pl[X] - L, k = 1.f / (1 + (du * du + dv * dv) * ic + dl * dl * iy);
              if (i && j) k *= .7f;
              su += pu[X] * k; sv += pv[X] * k; q += k;
            }
          }
          tu.row(y)[x] = (uint16_t)(su / q + .5f); tv.row(y)[x] = (uint16_t)(sv / q + .5f);
        }
      });
      std::swap(cu.d, tu.d); std::swap(cv.d, tv.d);
    }
  }

  // 3. Study the light: smooth brightness map that still follows edges.
  Plane<uint16_t> e8 = half(half(hy));
  const int sw = e8.w, sh = e8.h;
  Plane<float> I(sw, sh), II(sw, sh);
  std::vector<float> hist(1024, 0.f);
  for (size_t i = 0; i < I.d.size(); i++) { I.d[i] = e8.d[i] / 65280.f; II.d[i] = I.d[i] * I.d[i]; }
  auto pct = [&](float p) { double c = 0, t = I.d.size() * p; for (int i = 0; i < 1024; i++) { c += hist[i]; if (c >= t) return i / 1023.f; } return 1.f; };
  int gr = std::max(2, std::min(sw, sh) / 24);
  Plane<float> mI = I, mII = II;
  box(mI, gr); box(mII, gr);
  Plane<float> A(sw, sh), B(sw, sh);
  for (size_t i = 0; i < I.d.size(); i++) {
    float var = std::max(0.f, mII.d[i] - mI.d[i] * mI.d[i]);
    A.d[i] = var / (var + .006f); B.d[i] = mI.d[i] * (1 - A.d[i]);
  }
  box(A, gr); box(B, gr);

  // A cheap or greasy lens lays a pale veil over everything. Find it from the darkest
  // spots nearby and take part of it away.
  Plane<float> veil(sw, sh);
  if (s.crystal > 0) {
    int R = std::max(3, std::min(sw, sh) / 14);
    Plane<float> t(sw, sh);
    parallel(sh, 16, [&](int a, int b) { for (int y = a; y < b; y++) for (int x = 0; x < sw; x++) { float m = 1; for (int i = -R; i <= R; i += 2) m = std::min(m, I.at(x + i, y)); t.row(y)[x] = m; } });
    parallel(sh, 16, [&](int a, int b) { for (int y = a; y < b; y++) for (int x = 0; x < sw; x++) { float m = 1; for (int j = -R; j <= R; j += 2) m = std::min(m, t.at(x, y + j)); veil.row(y)[x] = std::min(.11f, m * .45f) * s.crystal; } });
    box(veil, R); box(veil, R);
  }
  for (size_t i = 0; i < I.d.size(); i++) hist[clampi((int)((I.d[i] - veil.d[i]) / (1 - veil.d[i]) * 1023), 0, 1023)]++;

  float lo = pct(.004f), midL = std::max(.02f, pct(.5f)), hi = pct(.997f);
  float black = std::min(lo * .7f, .07f) * (1 - .5f * s.fade), white = std::max(hi, s.night > 0 ? .45f : .72f);
  white = std::min(1.f, white + .02f);
  float m0 = clampf((midL - black) / (white - black), .02f, .95f);
  float want = s.night > 0 ? .36f : .43f + .04f * s.crystal;
  float gam = std::log(want) / std::log(m0);
  float strength = .5f + .5f * s.hdr + .25f * s.night;
  gam = 1 + (gam - 1) * std::min(1.f, strength);
  // Never lift so far that hidden grain comes back; more merged frames allow more.
  float floorG = s.night > 0 ? .40f : clampf(.80f - .28f * s.hdr + .03f * res, .5f, .9f);
  gam = clampf(gam, floorG, 1.12f);
  float sc = .07f + .22f * s.contrast + (gam < .8f ? -.04f : 0);
  auto curve = [&](float v) {
    v = (v - black) / (white - black);
    if (v <= 0) return v * .3f;
    float soft = v > 1 ? 1 : v;
    float g = std::pow(soft, gam);
    float S = g * g * (3 - 2 * g);
    return clampf(g + (S - g) * sc * 2, 0, 1);
  };
  std::vector<float> lut(1025);
  for (int i = 0; i <= 1024; i++) lut[i] = curve(i / 1024.f);
  auto tone = [&](float v) { v = clampf(v, 0, 1) * 1024; int i = std::min(1023, (int)v); return lut[i] + (lut[i + 1] - lut[i]) * (v - i); };

  // Take out part of a colour cast, judged from things that should be white or grey.
  float castU = 0, castV = 0;
  if (s.crystal > 0) {
    double su = 0, sv = 0, n = 0; int64_t all = 0;
    for (int y = 0; y < cu.h; y += 4) for (int x = 0; x < cu.w; x += 4) {
      float l = hy.at(x, y) / 65280.f, u = cu.row(y)[x] / 65280.f - 128.f / 255, v = cv.row(y)[x] / 65280.f - 128.f / 255; all++;
      if (l > .3f && l < .93f && u * u + v * v < .065f * .065f) { su += u; sv += v; n++; }
    }
    if (n > all * .04) { castU = clampf((float)(su / n) * .6f, -.025f, .025f) * s.crystal; castV = clampf((float)(sv / n) * .6f, -.025f, .025f) * s.crystal; }
  }

  // 4. Put it together: light, detail, sharpness and colour in one pass.
  Plane<uint16_t> &hb = hy; // half-size blur for the wider detail band
  Placer pl{rgba, stride, W, H, rotation, mirror};
  const float fineAmt = (1.9f - .9f * s.crystal) * s.clarity, wideAmt = 1.0f * s.clarity, loc = 1 + (.32f + .12f * s.crystal) * s.clarity;
  const float sat = .82f + .56f * s.colour;
  parallel(H, 16, [&](int ra, int rb) {
    std::vector<float> v1(W + 4), wide(W), ab(W), hr(hb.w + 2);
    for (int y = ra; y < rb; y++) {
      const uint16_t *r[5];
      for (int j = -2; j <= 2; j++) r[j + 2] = den.row(clampi(y + j, 0, H - 1));
      for (int x = 0; x < W; x++) v1[x + 2] = (r[0][x] + 4.f * r[1][x] + 6.f * r[2][x] + 4.f * r[3][x] + r[4][x]) / 16;
      v1[0] = v1[1] = v1[2]; v1[W + 2] = v1[W + 3] = v1[W + 1];
      { // wide blur: 3 rows of the half-size picture, stretched back
        float fy = (y + .5f) * .5f - .5f; int iy = (int)std::floor(fy); float ty = fy - iy;
        const uint16_t *q[4];
        for (int j = 0; j < 4; j++) q[j] = hb.row(clampi(iy - 1 + j, 0, hb.h - 1));
        float k0 = .25f * (1 - ty), k1 = .5f * (1 - ty) + .25f * ty, k2 = .25f * (1 - ty) + .5f * ty, k3 = .25f * ty;
        for (int x = 0; x < hb.w; x++) hr[x + 1] = q[0][x] * k0 + q[1][x] * k1 + q[2][x] * k2 + q[3][x] * k3;
        hr[0] = hr[1]; hr[hb.w + 1] = hr[hb.w];
        float p0 = hr[0], p1 = (hr[0] + 2 * hr[1] + hr[2]) * .25f;
        (void)p0;
        for (int x = 0; x < W; x++) {
          int hx = std::min(x >> 1, hb.w - 1);
          float c = (hr[hx] + 2 * hr[hx + 1] + hr[std::min(hx + 2, hb.w + 1)]) * .25f;
          int nx = clampi((x & 1) ? hx + 1 : hx - 1, 0, hb.w - 1);
          float n = (hr[nx] + 2 * hr[nx + 1] + hr[std::min(nx + 2, hb.w + 1)]) * .25f;
          wide[x] = c * .75f + n * .25f;
        }
        (void)p1;
      }
      float sy = (y + .5f) / 8 - .5f;
      for (int x = 0; x < W; x += 8) { // smooth light map, edge-following
        float a0 = bilinear(A, (x + .5f) / 8 - .5f, sy), b0 = bilinear(B, (x + .5f) / 8 - .5f, sy);
        float a1 = bilinear(A, (x + 8.5f) / 8 - .5f, sy), b1 = bilinear(B, (x + 8.5f) / 8 - .5f, sy);
        for (int i = 0; i < 8 && x + i < W; i++) {
          float t = i / 8.f;
          ab[x + i] = (a0 + (a1 - a0) * t) * (r[2][x + i] / 65280.f) + b0 + (b1 - b0) * t;
        }
      }
      float fcy = (y + .5f) * .5f - .5f; int cy0 = clampi((int)std::floor(fcy), 0, cu.h - 1), cy1 = std::min(cy0 + 1, cu.h - 1); float cty = clampf(fcy - cy0, 0, 1);
      const uint16_t *u0 = cu.row(cy0), *u1 = cu.row(cy1), *w0 = cv.row(cy0), *w1 = cv.row(cy1);
      float sg = 1, vl = 0;
      for (int x = 0; x < W; x++) {
        if ((x & 15) == 0) sg = left(x + 8.f, (float)y) * (1 - .55f * clean) + .25f;
        float L = r[2][x];
        float b1 = (v1[x] + 4 * v1[x + 1] + 6 * v1[x + 2] + 4 * v1[x + 3] + v1[x + 4]) / 16;
        float d1 = (L - b1) / kScale, d2 = (b1 - wide[x]) / kScale;
        // Small wiggles are grain, big ones are detail: only detail is sharpened.
        float dk = s.crystal > 0 ? dark(L) * dark(L) : dark(L), n1 = sg * .8f * dk, n2 = sg * .6f * dk;
        d1 *= d1 * d1 / (d1 * d1 + n1 * n1); d2 *= d2 * d2 / (d2 * d2 + n2 * n2);
        int xl = std::max(0, x - 1), xr = std::min(W - 1, x + 1);
        float mn = std::min({(float)r[1][x], (float)r[3][x], (float)r[2][xl], (float)r[2][xr], L, (float)r[1][xl], (float)r[3][xr], (float)r[1][xr], (float)r[3][xl]});
        float mx = std::max({(float)r[1][x], (float)r[3][x], (float)r[2][xl], (float)r[2][xr], L, (float)r[1][xl], (float)r[3][xr], (float)r[1][xr], (float)r[3][xl]});
        float busy = s.crystal > 0 ? 1 / (1 + .5f * s.crystal * smooth(12, 70, (mx - mn) / kScale)) : 1; // strong edges need no more help
        float add = (fineAmt * d1 + wideAmt * d2) * busy;
        float room = 2.5f + .10f * (mx - mn) / kScale; // no bright halos round edges
        float Ls = clampf(L / kScale + add, mn / kScale - room, mx / kScale + room) / 255.f;
        float base = clampf(ab[x], 0, 1), Y0 = L / 65280.f;
        if (s.crystal > 0) { if ((x & 15) == 0) vl = bilinear(veil, (x + 8.f) / 8 - .5f, sy); float q = 1 / (1 - vl); base = std::max(0.f, (base - vl) * q); Ls = (Ls - vl) * q; Y0 = std::max(0.f, (Y0 - vl) * q); }
        float tb = tone(base), slope = tb / std::max(base, .02f);
        float det = (Ls - base) * loc * clampf(slope, .55f, 2.2f);
        float out = tb + det;
        if (out > .92f) out = .92f + .08f * std::tanh((out - .92f) / .08f); // gentle highlights
        if (out < 0) out = 0;
        float fcx = (x + .5f) * .5f - .5f; int cx0 = clampi((int)std::floor(fcx), 0, cu.w - 1), cx1 = std::min(cx0 + 1, cu.w - 1); float ctx = clampf(fcx - cx0, 0, 1);
        float u = ((u0[cx0] * (1 - ctx) + u0[cx1] * ctx) * (1 - cty) + (u1[cx0] * (1 - ctx) + u1[cx1] * ctx) * cty) / 65280.f - 128.f / 255;
        float v = ((w0[cx0] * (1 - ctx) + w0[cx1] * ctx) * (1 - cty) + (w1[cx0] * (1 - ctx) + w1[cx1] * ctx) * cty) / 65280.f - 128.f / 255;
        u -= castU * std::min(1.f, Y0 * 2.5f); v -= castV * std::min(1.f, Y0 * 2.5f);
        float ratio = clampf(out / std::max(Y0, .02f), .5f, 2.6f), cm = std::sqrt(u * u + v * v);
        float skin = (v > .02f && u < .01f) ? 1 - smooth(.35f, 1.1f, std::fabs(v / (std::fabs(u) + .02f) - 1.35f)) : 0; // skin stays natural
        if (s.crystal > 0 && out > .72f) out -= skin * s.crystal * .35f * (out - .72f); // no shiny, burnt faces
        float vib = 1 + (sat - 1) * (1 - smooth(.10f, .32f, cm)) * (sat > 1 ? 1 - .6f * skin : 1);
        float k = std::pow(ratio, .7f) * vib * (1 - s.mono) / (1 - vl);
        k *= smooth(-.02f, .07f, out); // no colour grain in black
        u *= k; v *= k;
        out = out * (1 - .10f * s.fade) + .055f * s.fade;
        u -= .035f * s.warmth * (.3f + out) * (1 - s.mono * .6f); v += .028f * s.warmth * (.3f + out) * (1 - s.mono * .6f);
        float R = out + 1.402f * v, G = out - .344136f * u - .714136f * v, Bl = out + 1.772f * u;
        float top = std::max(R, std::max(G, Bl)); // keep hue when a channel runs out
        if (top > 1) { float q = (1 - out) / std::max(1e-4f, top - out); q = clampf(q, 0, 1); q = .5f + .5f * q; R = out + (R - out) * q; G = out + (G - out) * q; Bl = out + (Bl - out) * q; }
        uint8_t *o = pl.at(x, y);
        o[0] = to8(R * 255); o[1] = to8(G * 255); o[2] = to8(Bl * 255); o[3] = 255;
      }
    }
  });
}

void portrait(uint8_t *rgba, int stride, int w, int h, const uint8_t *mask, int mw, int mh, float strength, int light, Face face) {
  const int S = 4, sw = std::max(1, w / S), sh = std::max(1, h / S);
  Plane<uint8_t> m0(mw, mh);
  memcpy(m0.d.data(), mask, (size_t)mw * mh);
  Plane<float> c[3], wt(sw, sh), g(sw, sh), p(sw, sh);
  for (auto &q : c) q = Plane<float>(sw, sh);
  parallel(sh, 16, [&](int a, int b) {
    for (int y = a; y < b; y++) for (int x = 0; x < sw; x++) {
      float s[3] = {0, 0, 0};
      for (int j = 0; j < S; j++) for (int i = 0; i < S; i++) {
        const uint8_t *q = rgba + (size_t)(y * S + j) * stride + (x * S + i) * 4;
        for (int k = 0; k < 3; k++) s[k] += q[k];
      }
      float l = 0;
      for (int k = 0; k < 3; k++) { s[k] /= 255.f * S * S; }
      l = .3f * s[0] + .59f * s[1] + .11f * s[2];
      g.row(y)[x] = l;
      p.row(y)[x] = bilinear(m0, (x + .5f) * mw / sw - .5f, (y + .5f) * mh / sh - .5f) / 255.f;
      for (int k = 0; k < 3; k++) c[k].row(y)[x] = s[k] * s[k];
    }
  });
  { // pull the cut-out onto the real edges (hair, shoulders)
    int r = std::max(2, std::min(sw, sh) / 90);
    Plane<float> mg = g, mp = p, gg(sw, sh), gp(sw, sh);
    for (size_t i = 0; i < g.d.size(); i++) { gg.d[i] = g.d[i] * g.d[i]; gp.d[i] = g.d[i] * p.d[i]; }
    box(mg, r); box(mp, r); box(gg, r); box(gp, r);
    for (size_t i = 0; i < g.d.size(); i++) {
      float a = (gp.d[i] - mg.d[i] * mp.d[i]) / (gg.d[i] - mg.d[i] * mg.d[i] + 1e-3f);
      gg.d[i] = a; gp.d[i] = mp.d[i] - a * mg.d[i];
    }
    box(gg, r); box(gp, r);
    for (size_t i = 0; i < g.d.size(); i++) p.d[i] = smooth(.25f, .75f, gg.d[i] * g.d[i] + gp.d[i]);
  }
  // Work out the light: G brightens the person, bg the background.
  Plane<float> G(sw, sh);
  std::fill(G.d.begin(), G.d.end(), 1.f);
  float bg = 1, warm[3] = {1, 1, 1};
  if (light != NONE) {
    if (face.r <= 0) { // no face found: assume the head is at the top of the person
      int top = -1; double sx = 0, n = 0;
      for (int y = 0; y < sh && (top < 0 || y < top + sh / 6); y++) for (int x = 0; x < sw; x++) if (p.row(y)[x] > .6f) { if (top < 0) top = y; sx += x; n++; }
      if (n > 0) { face.x = (float)(sx / n) * S; face.r = h * .11f; face.y = top * S + face.r; }
    }
    const float fx = face.x / S, fy = face.y / S, fr = std::max(4.f, face.r / S);
    Plane<float> lf(sw, sh), ma = p; std::vector<float> inside;
    for (size_t i = 0; i < g.d.size(); i++) lf.d[i] = g.d[i] * p.d[i];
    int r = std::max(2, (int)(fr * .35f));
    box(lf, r); box(lf, r); box(ma, r); box(ma, r);
    for (size_t i = 0; i < g.d.size(); i++) { lf.d[i] = ma.d[i] > .02f ? lf.d[i] / ma.d[i] : 0; }
    for (int y = std::max(0, (int)(fy - fr)); y < std::min((float)sh, fy + fr); y++) for (int x = std::max(0, (int)(fx - fr * .8f)); x < std::min((float)sw, fx + fr * .8f); x++) if (p.row(y)[x] > .6f) inside.push_back(lf.row(y)[x]);
    const float M = std::max(.03f, percentile(inside, .6f)); // the face's own brightness is the guide, never a fixed one
    parallel(sh, 16, [&](int a, int b) {
      for (int y = a; y < b; y++) for (int x = 0; x < sw; x++) {
        float dx = (x - fx) / fr, dy = (y - fy) / fr, key = std::exp(-(dx * dx + dy * dy * .7f) / 5.f);
        float side = clampf(-dx / 1.6f - dy * .15f, -1, 1), l = std::max(.02f, lf.row(y)[x]);
        float close = std::exp(-(dx * dx + dy * dy * .7f) / 9.f);
        auto fill = [&](float e) { return 1 + (clampf(std::pow(M / l, e), .92f, 1.6f) - 1) * close; }; // open shadows on the face only
        float v = 1;
        switch (light) {
          case NATURAL: v = fill(.45f) * (1.04f + .22f * key) * (1 + .09f * side); break;
          case STUDIO: v = fill(.7f) * (.92f + .62f * key) * (1 + .12f * side); break;
          case SIDE: v = (.95f + .35f * key) * (side > 0 ? 1 + .35f * side : 1 + .6f * side); break;
          case STAGE: v = fill(.4f) * (.62f + .85f * key) * (1 + .18f * side); break;
          case GOLDEN: v = fill(.35f) * (1.02f + .24f * key) * (1 + .22f * side); break;
        }
        G.row(y)[x] = v;
      }
    });
    box(G, std::max(1, r / 2));
    bg = light == NATURAL ? 1.03f : light == STUDIO ? .55f : light == SIDE ? .42f : light == STAGE ? .012f : 1.f;
    if (light == GOLDEN) { warm[0] = 1.13f; warm[1] = 1.01f; warm[2] = .80f; }
  }
  // Blur the background only, so the person's colours never leak into it.
  for (int y = 0; y < sh; y++) for (int x = 0; x < sw; x++) {
    float q = 1 - p.row(y)[x]; q = q * q + 1e-4f;
    float l = c[1].row(y)[x], boost = 1 + 3 * smooth(.75f, 1.f, l); // lights bloom into discs
    wt.row(y)[x] = q * boost;
    for (auto &k : c) k.row(y)[x] *= q * boost;
  }
  const bool blurred = strength > .01f;
  int R = blurred ? std::max(1, (int)std::lround(std::min(sw, sh) * .028f * strength)) : 0;
  std::vector<int> half_(2 * R + 1);
  for (int j = -R; j <= R; j++) half_[j + R] = (int)std::sqrt((float)R * R - j * j + .5f);
  auto disc = [&](Plane<float> &q) { // round lens-like blur using row totals
    Plane<float> t(sw, sh);
    std::vector<float> pre((size_t)(sw + 1) * sh, 0.f);
    parallel(sh, 16, [&](int a, int b) { for (int y = a; y < b; y++) { double s = 0; float *o = &pre[(size_t)y * (sw + 1)]; for (int x = 0; x < sw; x++) { s += q.row(y)[x]; o[x + 1] = (float)s; } } });
    parallel(sh, 8, [&](int a, int b) {
      for (int y = a; y < b; y++) for (int j = -R; j <= R; j++) {
        const float *o = &pre[(size_t)clampi(y + j, 0, sh - 1) * (sw + 1)]; int k = half_[j + R]; float *d = t.row(y);
        for (int x = 0; x < sw; x++) d[x] += o[std::min(sw, x + k + 1)] - o[std::max(0, x - k)];
      }
    });
    q = std::move(t);
  };
  if (blurred) { for (auto &k : c) disc(k); disc(wt); }
  parallel(h, 16, [&](int a, int b) {
    for (int y = a; y < b; y++) for (int x = 0; x < w; x++) {
      float X = (x + .5f) / S - .5f, Y = (y + .5f) / S - .5f, k = bilinear(p, X, Y);
      if (k > .995f && light == NONE) continue;
      float n = blurred && k <= .995f ? std::max(1e-9f, bilinear(wt, X, Y)) : 1, on = light == NONE ? 1 : bilinear(G, X, Y);
      uint8_t *o = rgba + (size_t)y * stride + x * 4;
      float v[3], top = 0;
      for (int q = 0; q < 3; q++) { // light adds up in squared (about linear) values
        float f = o[q] / 255.f, back = blurred && k <= .995f ? std::max(0.f, bilinear(c[q], X, Y) / n) : f * f;
        v[q] = std::sqrt((f * f * on * k + back * bg * (1 - k)) * warm[q]);
        if (light == NONE) v[q] = f * k + std::sqrt(back) * (1 - k);
        top = std::max(top, v[q]);
      }
      if (light != NONE && top > .86f) { float t = .86f + .14f * std::tanh((top - .86f) / .14f), z = t / top; for (float &q : v) q *= z; } // no burnt skin
      for (int q = 0; q < 3; q++) o[q] = to8(v[q] * 255);
    }
  });
}

} // namespace aniwa
