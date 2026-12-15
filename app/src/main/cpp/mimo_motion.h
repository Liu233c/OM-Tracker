#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <limits>

// Between model callbacks, match a small textured patch on the NEW pixels. Coordinates
// are in the same 360 x 640 viewfinder as the Mimo graph. Never extend a model deadline.
class MotionPatch {
    struct Box { float x, y, w, h; };
    struct Sample { uint32_t frame; Box box; };
    struct Point { int dx, dy, luma; };
    static constexpr int W = 360, H = 640, N = 17 * 17;
    std::array<Point, N> points{};
    std::array<Sample, 16> history{};
    Box box{};
    Box lastVisible{};
    bool recovering = false;
    // Some models return a stable feature inside the user's selection (a lid or a face).
    // Keep its offset and size relative to the full selection across short occlusions.
    struct Part { Box selection, detection; };
    Part part{};
    bool calibrated = false;
    struct Color { float r, g, b; };
    Color reference{};
    bool usable = false;
    bool precise = false;
    bool blank = false;
    int halfW = 0, halfH = 0;

    static int value(const uint8_t* rgb, int x, int y) {
        const auto* p = rgb + (y * W + x) * 3;
        return (p[0] + 2 * p[1] + p[2]) >> 2;
    }

    static Color centerColor(const uint8_t* rgb, const Box& b) {
        int r = 0, g = 0, blue = 0;
        for (int i = -3; i <= 3; i++) {
            const int y = std::clamp(int(b.y + i * b.h * .1f), 0, H - 1);
            for (int j = -3; j <= 3; j++) {
                const int x = std::clamp(int(b.x + j * b.w * .1f), 0, W - 1);
                const auto* p = rgb + (y * W + x) * 3;
                r += p[0];
                g += p[1];
                blue += p[2];
            }
        }
        return {r / 49.f, g / 49.f, blue / 49.f};
    }

    Box alignSelection(Box detected, uint32_t source) {
        const auto& old = history[source % history.size()];
        if (!calibrated && old.frame == source) {
            calibrated = true;
            const Box& selected = old.box;
            const float rw = detected.w / selected.w, rh = detected.h / selected.h;
            if (rw * rh < .55f && rw > .12f && rh > .12f &&
                std::abs(detected.x - selected.x) + detected.w / 2 <= .61f * selected.w &&
                std::abs(detected.y - selected.y) + detected.h / 2 <= .61f * selected.h) {
                part = {selected, detected};
            }
        }
        const auto& initial = part.detection;
        if (initial.w == 0) return detected;
        const float sx = detected.w / initial.w, sy = detected.h / initial.h;
        if (sx > 2.f * sy || sy > 2.f * sx) return detected;
        // A few pixels of variation on a thin feature otherwise expands the patch
        // into the background. Dampen the scale change for partial detections.
        const float scale = std::clamp(std::sqrt(std::sqrt(sx * sy)), .75f, 1.35f);
        return {detected.x + (part.selection.x - initial.x) * scale,
                detected.y + (part.selection.y - initial.y) * scale,
                part.selection.w * scale, part.selection.h * scale};
    }

    bool inside(int x, int y) const {
        return x >= halfW && x < W - halfW && y >= halfH && y < H - halfH;
    }

    void remember(uint32_t frame, const uint8_t* rgb) {
        history[frame % history.size()] = {frame, box};
        lastVisible = box;
        recovering = false;
        usable = false;
        halfW = int(box.w * .58f);
        halfH = int(box.h * .58f);
        const int x = std::lround(box.x), y = std::lround(box.y);
        if (halfW < 8 || halfH < 8 || !inside(x, y)) return;
        int sum = 0, squares = 0, k = 0;
        for (int j = -8; j <= 8; ++j) {
            for (int i = -8; i <= 8; ++i) {
                // Stagger the grid to avoid aliasing on parallel edges and repeated stripes.
                const int dx = halfW * (16 * i + (j * 7 % 9)) / 136;
                const int dy = halfH * (16 * j + (i * 5 % 9)) / 136;
                const int c = value(rgb, x + dx, y + dy);
                sum += c;
                squares += c * c;
                points[k++] = {dx, dy, c};
            }
        }
        const float mean = float(sum) / N;
        usable = float(squares) / N - mean * mean > 16 * 16;
    }

    // Each accepted frame replaces the patch. Rounding the displacement to an
    // integer on every frame would discard a whole sequence of slow movements.
    // Refine the winning match with a single local optical flow step. Remove
    // the mean brightness change and reject texture with an ambiguous direction.
    void refine(const uint8_t* rgb, int x, int y) {
        if (!inside(x - 1, y - 1) || !inside(x + 1, y + 1)) return;
        float xx = 0, yy = 0, xy = 0, xt = 0, yt = 0;
        float sx = 0, sy = 0, st = 0;
        for (const auto& p : points) {
            const int u = x + p.dx, v = y + p.dy;
            const float gx = .5f * (value(rgb, u + 1, v) - value(rgb, u - 1, v));
            const float gy = .5f * (value(rgb, u, v + 1) - value(rgb, u, v - 1));
            const float dt = p.luma - value(rgb, u, v);
            sx += gx; sy += gy; st += dt;
            xx += gx * gx; yy += gy * gy; xy += gx * gy;
            xt += gx * dt; yt += gy * dt;
        }
        xx -= sx * sx / N; yy -= sy * sy / N; xy -= sx * sy / N;
        xt -= sx * st / N; yt -= sy * st / N;
        const float det = xx * yy - xy * xy;
        const float trace = xx + yy;
        if (det <= trace * std::max(9.f * N, .025f * trace)) return;
        const float dx = (yy * xt - xy * yt) / det;
        const float dy = (xx * yt - xy * xt) / det;
        if (std::abs(dx) > .75f || std::abs(dy) > .75f) return;
        // Central differences overestimate the remaining motion on sharp edges.
        constexpr float gain = .85f;
        box.x += std::clamp(gain * dx, -.5f, .5f);
        box.y += std::clamp(gain * dy, -.5f, .5f);
    }

    bool match(const uint8_t* rgb) {
        int cx = std::lround(box.x), cy = std::lround(box.y);
        int best = std::numeric_limits<int>::max(), bx = cx, by = cy;
        auto search = [&](int x0, int y0, int radius, int step) {
            for (int y = y0 - radius; y <= y0 + radius; y += step) {
                for (int x = x0 - radius; x <= x0 + radius; x += step) {
                    if (!inside(x, y)) continue;
                    int cost = 8 * (std::abs(x - cx) + std::abs(y - cy));
                    for (const auto& p : points) {
                        cost += std::abs(value(rgb, x + p.dx, y + p.dy) - p.luma);
                        if (cost >= best) break;
                    }
                    if (cost < best) { best = cost; bx = x; by = y; }
                }
            }
        };
        search(cx, cy, 16, 2);
        search(bx, by, 1, 1);
        if (best > 18 * N) {
            int lo = 255, hi = 0;
            for (const auto& p : points) {
                const int v = value(rgb, cx + p.dx, cy + p.dy);
                lo = std::min(lo, v);
                hi = std::max(hi, v);
            }
            blank = hi - lo < 12;
            return false;
        }
        box.x += bx - cx;
        box.y += by - cy;
        refine(rgb, bx, by);
        precise = best < N * 2;
        blank = false;
        return true;
    }

public:
    void seed(uint32_t frame, const uint8_t* rgb, const float* b) {
        box = {b[0] * W, b[1] * H, b[2] * W, b[3] * H};
        reference = centerColor(rgb, box);
        remember(frame, rgb);
    }

    void lose() {
        history.fill({});
        recovering |= usable;
        blank = usable = false;
    }

    // A correction belongs to the submitted image. Apply only its residual to the latest
    // position, so a delayed callback cannot undo motion already seen in newer pixels.
    int update(uint32_t frame, const uint8_t* rgb, uint32_t source, const float* model, float* out) {
        bool moved = usable && match(rgb);
        if (blank && !model) {
            lose();
            return -1;
        }
        if (model) {
            const Box detection = alignSelection(
                {model[0] * W, model[1] * H, model[2] * W, model[3] * H}, source);
            const auto& old = history[source % history.size()];
            if (moved && source != frame && old.frame == source) {
                const float dx = detection.x - old.box.x, dy = detection.y - old.box.y;
                if (std::abs(dx) < box.w * .45f && std::abs(dy) < box.h * .45f) {
                    const bool drift = std::abs(dx) > box.w * .1f || std::abs(dy) > box.h * .1f;
                    const float positionGain = drift && part.detection.w > 0 ? .65f : (precise ? .025f : .15f);
                    const float sizeGain = precise ? .04f : .25f;
                    box.x += positionGain * dx;
                    box.y += positionGain * dy;
                    box.w += sizeGain * (detection.w - box.w);
                    box.h += sizeGain * (detection.h - box.h);
                } else moved = false;
            } else moved = false;
            // Test the last visible texture around the model's reacquisition on this
            // frame. Do not initialize a new template from an old location on a pan.
            if (!moved && recovering &&
                std::abs(detection.w - lastVisible.w) < .45f * lastVisible.w &&
                std::abs(detection.h - lastVisible.h) < .45f * lastVisible.h) {
                box = {detection.x, detection.y, lastVisible.w, lastVisible.h};
                moved = inside(std::lround(box.x), std::lround(box.y)) && match(rgb);
            }
            if (!moved) box = detection;
        } else if (!moved) return 0;
        if (blank) {
            lose();
            return -1;
        }
        // A textured background may still give an excellent motion match while a delayed
        // model result says locked. Never learn a sudden, large change as the new subject.
        const auto color = centerColor(rgb, box);
        const float change = std::abs(color.r - reference.r) + std::abs(color.g - reference.g) +
                             std::abs(color.b - reference.b);
        if (change > 3 * 55.f) {
            lose();
            return -1;
        }
        if (model) {
            reference.r += .10f * (color.r - reference.r);
            reference.g += .10f * (color.g - reference.g);
            reference.b += .10f * (color.b - reference.b);
        }
        remember(frame, rgb);
        out[0] = box.x / W;
        out[1] = box.y / H;
        out[2] = box.w / W;
        out[3] = box.h / H;
        return moved ? 2 : 1;
    }
};
