#include "mimo_motion.h"
#include <cstdio>

// Host-only regression. Exercise MotionPatch on generated pixels, without DJI binaries.
namespace {
constexpr int W = 360, H = 640;
std::array<uint8_t, W * H * 3> image;
using Rect = std::array<float, 4>;

Rect draw(float x, float y, int brightness) {
    image.fill(55);
    for (int j = std::max(0, int(y) - 28); j <= std::min(H - 1, int(y) + 28); ++j) {
        for (int i = std::max(0, int(x) - 28); i <= std::min(W - 1, int(x) + 28); ++i) {
            const float dx = i - x, dy = j - y;
            const float r = std::sqrt(dx * dx + dy * dy);
            const float texture = 75 + 36 * std::cos(dx * .51f) + 30 * std::sin(dy * .42f);
            const float luma = 55 + brightness + texture * std::clamp(23.f - r, 0.f, 1.f);
            std::fill_n(image.data() + (j * W + i) * 3, 3, uint8_t(std::lround(luma)));
        }
    }
    return {x / W, y / H, 48.f / W, 48.f / H};
}

bool replay(float vx, float vy) {
    MotionPatch patch;
    Rect delayed{}, result{};
    float peak = 0, sum = 0;
    for (unsigned i = 0; i <= 120; ++i) {
        const float t = static_cast<float>(std::min(i, 120 - i));
        const auto truth = draw(180 + t * vx, 320 + t * vy, (i / 6) % 2 * 2);
        if (i == 0) patch.seed(1, image.data(), truth.data());
        else {
            // A new model observation every third frame, two frames old.
            const int status = patch.update(i + 1, image.data(), i - 1,
                i % 3 == 2 ? delayed.data() : nullptr, result.data());
            if (status != 2) return false;
            const float error = std::hypot((result[0] - truth[0]) * W, (result[1] - truth[1]) * H);
            peak = std::max(peak, error);
            sum += error;
        }
        if (i % 3 == 0) delayed = truth;
    }
    std::printf("step %.2f, %.2f   mean %.3f   peak %.3f px\n", vx, vy, sum / 120, peak);
    image.fill(55);
    const int blank = patch.update(122, image.data(), 0, nullptr, result.data());
    return blank == -1 && peak < (vx == 0 && vy == 0 ? .25f : 1.f);
}

bool stationaryAtEdgeOrOnStripes() {
    for (int mode = 0; mode < 3; ++mode) {
        MotionPatch patch;
        Rect result{};
        // A 48 px box samples up to 27 px from its center. The extra pixel
        // required for derivatives can lie outside the image at either edge.
        const int x = mode == 0 ? 27 : mode == 1 ? W - 28 : W / 2;
        const int y = mode == 0 ? 27 : mode == 1 ? H - 28 : H / 2;
        for (int frame = 1; frame <= 12; ++frame) {
            const auto truth = draw(float(x), float(y), frame % 2);
            if (mode == 2) {
                // A one-dimensional pattern cannot constrain two-axis flow.
                for (int j = y - 30; j <= y + 30; ++j) {
                    for (int i = x - 30; i <= x + 30; ++i) {
                        const float phase = .5f * i + .06f * (frame % 2);
                        std::fill_n(image.data() + (j * W + i) * 3, 3, uint8_t(120 + 80 * std::sin(phase)));
                    }
                }
            }
            if (frame == 1) patch.seed(frame, image.data(), truth.data());
            else if (patch.update(frame, image.data(), 0, nullptr, result.data()) != 2 ||
                     std::abs(result[0] * W - x) > .001f || std::abs(result[1] * H - y) > .001f) return false;
        }
    }
    return true;
}
}

int main() {
    bool ok = replay(0, 0);
    ok &= stationaryAtEdgeOrOnStripes();
    for (float s : {-1.f, 1.f}) {
        ok &= replay(0, s * .18f);
        ok &= replay(s * .30f, -s * .22f);
        ok &= replay(s * 1.0f, s * .1f);
    }
    return ok ? 0 : 1;
}
