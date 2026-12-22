// Exact ports of spektrafilm fast_gaussian_filter.py algorithms (see spatial.h).
#include "spatial.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <condition_variable>
#include <deque>
#include <memory>
#include <mutex>
#include <thread>

namespace fc {

// Internal: run fn(begin,end) over [0,n) in dynamic tiles on the persistent
// pool (defined below). Scheduling only — per-tile math is the caller's.
void parallelRange(int n, const std::function<void(int, int)>& fn, int tile = 24);

namespace {

int reflectIdx(int i, int n) {
  if (0 <= i && i < n) return i;
  if (-n <= i && i < 0) return -i - 1;
  if (n <= i && i < 2 * n) return 2 * n - 1 - i;
  int period = 2 * n;
  i %= period;
  if (i < 0) i += period;
  if (i >= n) i = period - 1 - i;
  return i;
}

struct Kernel { std::vector<float> k; int radius = 0; };

Kernel gaussianKernel1d(float sigma, float truncate) {
  Kernel out;
  out.radius = (int)(truncate * sigma + 0.5f);
  int size = 2 * out.radius + 1;
  out.k.resize(size);
  float total = 0.f;
  for (int i = 0; i < size; ++i) {
    float x = (float)(i - out.radius);
    float v = std::exp(-0.5f * (x / sigma) * (x / sigma));
    out.k[i] = v; total += v;
  }
  for (float& v : out.k) v /= total;
  return out;
}

void yvvCoeffs(float sigma, float& B, float& B1, float& B2, float& B3) {
  float q;
  if (sigma >= 2.5f) q = 0.98711f * sigma - 0.96330f;
  else q = 3.97156f - 4.14554f * std::sqrt(1.0f - 0.26891f * sigma);
  float q2 = q * q, q3 = q2 * q;
  float b0 = 1.57825f + 2.44413f * q + 1.4281f * q2 + 0.422205f * q3;
  float b1 = 2.44413f * q + 2.85619f * q2 + 1.26661f * q3;
  float b2 = -(1.4281f * q2 + 1.26661f * q3);
  float b3 = 0.422205f * q3;
  B = 1.0f - (b1 + b2 + b3) / b0;
  B1 = b1 / b0; B2 = b2 / b0; B3 = b3 / b0;
}

struct FirCtx {
  const Image3* in;
  Image3* out;
  std::vector<float>* tmp;
  int c;
  Kernel ker;
  int phase;  // 0=vertical into tmp, 1=horizontal tmp->out
};

void firRows(int y0, int y1, void* vctx) {
  auto* ctx = (FirCtx*)vctx;
  const Image3& in = *ctx->in;
  const int w = in.w, h = in.h, r = ctx->ker.radius, c = ctx->c;
  if (ctx->phase == 0) {
    for (int y = y0; y < y1; ++y)
      for (int x = 0; x < w; ++x) {
        float s = 0.f;
        for (int k = -r; k <= r; ++k) s += in.at(x, reflectIdx(y + k, h), c) * ctx->ker.k[k + r];
        (*ctx->tmp)[(size_t)y * w + x] = s;
      }
  } else {
    Image3& out = *ctx->out;
    const std::vector<float>& tmp = *ctx->tmp;
    for (int y = y0; y < y1; ++y)
      for (int x = 0; x < w; ++x) {
        float s = 0.f;
        for (int k = -r; k <= r; ++k) s += tmp[(size_t)y * w + reflectIdx(x + k, w)] * ctx->ker.k[k + r];
        out.at(x, y, c) = s;
      }
  }
}

void firChannel(const Image3& in, Image3& out, int c, float sigma) {
  if (sigma <= 0.f) {  // copy channel
    parallelBlocks(in.h, [&](int y0, int y1) {
      for (int y = y0; y < y1; ++y)
        for (int x = 0; x < in.w; ++x) {
          size_t i = ((size_t)y * in.w + x) * 3 + c;
          out.px[i] = in.px[i];
        }
    });
    return;
  }
  FirCtx ctx{&in, &out, nullptr, c, gaussianKernel1d(sigma, 3.0f), 0};
  std::vector<float> tmp((size_t)in.w * in.h);
  ctx.tmp = &tmp;
  parallelRows(in.h, firRows, &ctx);
  ctx.phase = 1;
  parallelRows(in.h, firRows, &ctx);
}

void iirHorizontal(const Image3& in, Image3& mid, int c, float B, float B1, float B2, float B3) {
  const int w = in.w, h = in.h;
  auto fn = [](int y0, int y1, void* v) {
    struct C { const Image3* in; Image3* mid; int c; float B, B1, B2, B3; };
    auto* ctx = (C*)v;
    for (int y = y0; y < y1; ++y) {
      float x0 = ctx->in->at(0, y, ctx->c);
      float w1 = x0, w2 = x0, w3 = x0;
      for (int x = 0; x < ctx->in->w; ++x) {
        float wv = ctx->B * ctx->in->at(x, y, ctx->c) + ctx->B1 * w1 + ctx->B2 * w2 + ctx->B3 * w3;
        ctx->mid->at(x, y, ctx->c) = wv;
        w3 = w2; w2 = w1; w1 = wv;
      }
      float xn = ctx->mid->at(ctx->in->w - 1, y, ctx->c);
      float y1v = xn, y2v = xn, y3v = xn;
      for (int x = ctx->in->w - 1; x >= 0; --x) {
        float yv = ctx->B * ctx->mid->at(x, y, ctx->c) + ctx->B1 * y1v + ctx->B2 * y2v + ctx->B3 * y3v;
        ctx->mid->at(x, y, ctx->c) = yv;
        y3v = y2v; y2v = y1v; y1v = yv;
      }
    }
  };
  struct Ctx { const Image3* in; Image3* mid; int c; float B, B1, B2, B3; };
  Ctx ctx{&in, &mid, c, B, B1, B2, B3};
  parallelRows(h, fn, &ctx);
  (void)w;
}

// Persistent tile pool (beta.34): replaces spawn-per-pass thread creation
// (~140 spawns/develop before) with nt-1 workers + caller participation and
// dynamic 24-row tiles. Scheduling-only change: every tile executes the
// caller's fn on its rows/cols exactly as the spawn-per-pass version did, so
// results are bit-identical. The singleton is intentionally leaked (never
// destroyed) so worker threads are never joined/destroyed at process exit.
struct TileJob {
  const std::function<void(int)>* cell = nullptr;
  int nTiles = 0;
  std::atomic<int> next{0};
  std::atomic<int> done{0};
  std::mutex m;
  std::condition_variable cv;
  bool finished = false;
};

struct TilePool {
  unsigned nt = 1;
  std::deque<std::shared_ptr<TileJob>> queue;
  mutable std::mutex m;
  std::condition_variable cv;
  TilePool() {
    nt = std::min(8u, std::thread::hardware_concurrency() ?: 4u);
    for (unsigned i = 1; i < nt; ++i) {
      std::thread([this] { workerLoop(); }).detach();
    }
  }
  void runTiles(const std::shared_ptr<TileJob>& job) {
    while (true) {
      int t = job->next.fetch_add(1, std::memory_order_relaxed);
      if (t >= job->nTiles) break;
      (*job->cell)(t);
      if (job->done.fetch_add(1, std::memory_order_relaxed) + 1 == job->nTiles) {
        {
          std::lock_guard<std::mutex> lk(job->m);
          job->finished = true;
        }
        job->cv.notify_all();
        std::lock_guard<std::mutex> lk(m);
        for (auto it = queue.begin(); it != queue.end(); ++it) {
          if (*it == job) { queue.erase(it); break; }
        }
      }
    }
  }
  void workerLoop() {
    while (true) {
      std::shared_ptr<TileJob> job;
      {
        std::unique_lock<std::mutex> lk(m);
        cv.wait(lk, [&] { return !queue.empty(); });
        job = queue.front();
      }
      runTiles(job);
    }
  }
  void submitAndRun(const std::shared_ptr<TileJob>& job) {
    {
      std::lock_guard<std::mutex> lk(m);
      queue.push_back(job);
    }
    cv.notify_all();
    runTiles(job);  // caller participates (also makes nested calls deadlock-free)
    std::unique_lock<std::mutex> lk(job->m);
    job->cv.wait(lk, [&] { return job->finished; });
  }
};

TilePool& tilePoolSingleton() {
  static TilePool* p = new TilePool();  // leaked on purpose (see above)
  return *p;
}

void iirVertical(Image3& img, int c, float B, float B1, float B2, float B3) {
  const int w = img.w, h = img.h;
  auto colRange = [&](int x0, int x1) {
    for (int x = x0; x < x1; ++x) {
      float s1 = img.at(x, 0, c), s2 = s1, s3 = s1;
      for (int y = 0; y < h; ++y) {
        float wv = B * img.at(x, y, c) + B1 * s1 + B2 * s2 + B3 * s3;
        img.at(x, y, c) = wv; s3 = s2; s2 = s1; s1 = wv;
      }
      float xn = img.at(x, h - 1, c);
      float t1 = xn, t2 = xn, t3 = xn;
      for (int y = h - 1; y >= 0; --y) {
        float yv = B * img.at(x, y, c) + B1 * t1 + B2 * t2 + B3 * t3;
        img.at(x, y, c) = yv; t3 = t2; t2 = t1; t1 = yv;
      }
    }
  };
  if (w < 128) { colRange(0, w); return; }
  parallelRange(w, [&](int x0, int x1) { colRange(x0, x1); });
}

void iirChannel(const Image3& in, Image3& out, int c, float sigma) {
  float B, B1, B2, B3;
  yvvCoeffs(sigma, B, B1, B2, B3);
  iirHorizontal(in, out, c, B, B1, B2, B3);
  iirVertical(out, c, B, B1, B2, B3);
}

}  // namespace

void parallelRange(int n, const std::function<void(int, int)>& fn, int tile) {
  if (n <= 0) return;
  TilePool& pool = tilePoolSingleton();
  if (pool.nt <= 1 || n < 64) { fn(0, n); return; }
  const int nTiles = (n + tile - 1) / tile;
  auto job = std::make_shared<TileJob>();
  job->nTiles = nTiles;
  std::function<void(int)> cell = [&](int t) { fn(t * tile, std::min(n, (t + 1) * tile)); };
  job->cell = &cell;
  pool.submitAndRun(job);
}

void parallelBlocks(int h, const std::function<void(int, int)>& fn) {
  struct Ctx { const std::function<void(int, int)>* fn; };
  Ctx ctx{&fn};
  parallelRows(h, [](int y0, int y1, void* v) { (*(Ctx*)v).fn->operator()(y0, y1); }, &ctx);
}

void parallelRows(int h, void (*fn)(int, int, void*), void* ctx) {
  if (h < 64) { fn(0, h, ctx); return; }
  parallelRange(h, [&](int y0, int y1) { fn(y0, y1, ctx); }, 24);
}

void gaussianFilter(const Image3& in, Image3& out, const float sigma[3]) {
  for (int c = 0; c < 3; ++c) {
    float s = sigma[c];
    if (s <= 0.f) {
      parallelBlocks(in.h, [&](int y0, int y1) {
        for (int y = y0; y < y1; ++y)
          for (int x = 0; x < in.w; ++x) {
            size_t i = ((size_t)y * in.w + x) * 3 + c;
            out.px[i] = in.px[i];
          }
      });
    } else if (s >= 3.0f) {
      iirChannel(in, out, c, s);
    } else {
      firChannel(in, out, c, s);
    }
  }
}

void exponentialFilter(const Image3& in, Image3& out, const float decay[3]) {
  // Reference 3-Gaussian fits (amplitudes sum to 1): _EXPONENTIAL_GAUSSIAN_FITS[3]
  static const float kAmp[3] = {0.1633f, 0.6496f, 0.1870f};
  static const float kRatio[3] = {0.5360f, 1.5236f, 2.7684f};
  Image3 tmp(in.w, in.h);
  std::fill(out.px.begin(), out.px.end(), 0.f);
  for (int k = 0; k < 3; ++k) {
    float sig[3] = {kRatio[k] * decay[0], kRatio[k] * decay[1], kRatio[k] * decay[2]};
    gaussianFilter(in, tmp, sig);
    parallelBlocks(out.h, [&](int y0, int y1) {
      const size_t rowElems = (size_t)out.w * 3;
      for (size_t i = (size_t)y0 * rowElems; i < (size_t)y1 * rowElems; ++i) out.px[i] += kAmp[k] * tmp.px[i];
    });
  }
}

void unsharpMask(const Image3& in, Image3& out, float sigma, float amount) {
  if (sigma <= 0.f || amount <= 0.f) { out.px = in.px; return; }
  Image3 blurred(in.w, in.h);
  float sig[3] = {sigma, sigma, sigma};
  gaussianFilter(in, blurred, sig);
  parallelBlocks(in.h, [&](int y0, int y1) {
    const size_t rowElems = (size_t)in.w * 3;
    for (size_t i = (size_t)y0 * rowElems; i < (size_t)y1 * rowElems; ++i)
      out.px[i] = in.px[i] + amount * (in.px[i] - blurred.px[i]);
  });
}

}  // namespace fc
