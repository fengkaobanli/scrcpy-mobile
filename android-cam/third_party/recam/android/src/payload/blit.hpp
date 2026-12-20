// Packed I420 to driver-described planes with optional rotation and mirroring.
// No heap allocations or shared row cache.
#pragma once
#include "framesource.hpp"
#include <stddef.h>
#include <string.h>

namespace recam {

inline void write_plane_row(uint8_t* dst, const uint8_t* src, uint32_t count, int stride) {
    if (stride == 1) memcpy(dst, src, count);
    else for (uint32_t x = 0; x < count; ++x) dst[x * stride] = src[x];
}

inline void write_plane_row_reversed(uint8_t* dst, const uint8_t* src, uint32_t count, int stride) {
    if (stride == 1) {
        for (uint32_t x = 0; x < count; ++x) dst[x] = src[count - 1 - x];
    } else {
        for (uint32_t x = 0; x < count; ++x) dst[x * stride] = src[count - 1 - x];
    }
}

inline void blit_plane(const uint8_t* src, uint32_t sw, uint32_t sh,
                       const FrameTarget::Plane& dst, uint32_t dw, uint32_t dh,
                       bool flipX = false, bool flipY = false) {
    if (sw == dw && sh == dh) {
        for (uint32_t y = 0; y < dh; ++y) {
            const uint32_t sy = flipY ? (sh - 1 - y) : y;
            uint8_t* out = dst.data + static_cast<size_t>(y) * dst.rowStride;
            const uint8_t* in = src + static_cast<size_t>(sy) * sw;
            if (!flipX) write_plane_row(out, in, dw, dst.pixelStride);
            else        write_plane_row_reversed(out, in, dw, dst.pixelStride);
        }
        return;
    }
    // At most 16 KiB of scratch per callback, reused for all three planes.
    uint8_t rows[2][kCameraMaxDimension];
    int indices[2] = {-1, -1};
    unsigned top = 0;
    const uint32_t xr = dw > 1 ? ((sw - 1) << 16) / (dw - 1) : 0;
    const uint32_t yr = dh > 1 ? ((sh - 1) << 16) / (dh - 1) : 0;
    auto horizontal = [&](uint32_t y, unsigned slot) {
        if (indices[slot] == static_cast<int>(y)) return;
        const uint8_t* in = src + static_cast<size_t>(y) * sw;
        for (uint32_t x = 0, sx = 0; x < dw; ++x, sx += xr) {
            const uint32_t a = sx >> 16, b = a + 1 < sw ? a + 1 : a;
            rows[slot][x] = static_cast<uint8_t>(in[a] +
                ((static_cast<int>(in[b]) - in[a]) * static_cast<int>(sx & 65535) >> 16));
        }
        indices[slot] = static_cast<int>(y);
    };
    for (uint32_t dy = 0; dy < dh; ++dy) {
        const uint32_t effY = flipY ? (dh - 1 - dy) : dy;
        const uint32_t sy = effY * yr;
        const uint32_t a = sy >> 16, b = a + 1 < sh ? a + 1 : a;
        const int fraction = static_cast<int>(sy & 65535);
        if (indices[top ^ 1] == static_cast<int>(a)) top ^= 1;
        horizontal(a, top);
        uint8_t* out = dst.data + static_cast<size_t>(dy) * dst.rowStride;
        if (!fraction || a == b) {
            if (!flipX) write_plane_row(out, rows[top], dw, dst.pixelStride);
            else        write_plane_row_reversed(out, rows[top], dw, dst.pixelStride);
            continue;
        }
        horizontal(b, top ^ 1);
        const uint8_t* r0 = rows[top];
        const uint8_t* r1 = rows[top ^ 1];
        if (!flipX) {
            for (uint32_t x = 0; x < dw; ++x)
                out[x * dst.pixelStride] = static_cast<uint8_t>(r0[x] +
                    ((static_cast<int>(r1[x]) - r0[x]) * fraction >> 16));
        } else {
            for (uint32_t x = 0; x < dw; ++x) {
                const uint32_t rx = dw - 1 - x;
                out[x * dst.pixelStride] = static_cast<uint8_t>(r0[rx] +
                    ((static_cast<int>(r1[rx]) - r0[rx]) * fraction >> 16));
            }
        }
    }
}

// Rotates src by 90 deg CW (clockwise=true) or 270 deg CW (clockwise=false) with
// optional output flipX/flipY, resampling into dst (dw x dh) with zero heap allocations.
inline void blit_plane_rot90(const uint8_t* src, uint32_t sw, uint32_t sh,
                             const FrameTarget::Plane& dst, uint32_t dw, uint32_t dh,
                             bool clockwise, bool flipX, bool flipY) {
    // After 90/270 rotation, source dimensions map as (rotW = sh, rotH = sw).
    // Center-crop in rotated space to preserve aspect ratio into (dw, dh).
    uint32_t rotW = sh, rotH = sw;
    uint32_t cropW = rotW, cropH = rotH;
    if (static_cast<uint64_t>(rotW) * dh > static_cast<uint64_t>(dw) * rotH) {
        cropW = static_cast<uint32_t>(static_cast<uint64_t>(rotH) * dw / dh);
    } else {
        cropH = static_cast<uint32_t>(static_cast<uint64_t>(rotW) * dh / dw);
    }
    if (cropW < 1) cropW = 1;
    if (cropH < 1) cropH = 1;
    const uint32_t offX = (rotW - cropW) / 2;
    const uint32_t offY = (rotH - cropH) / 2;

    const uint32_t xr = dw > 1 ? ((cropW - 1) << 16) / (dw - 1) : 0;
    const uint32_t yr = dh > 1 ? ((cropH - 1) << 16) / (dh - 1) : 0;

    for (uint32_t dy = 0; dy < dh; ++dy) {
        const uint32_t y1 = flipY ? (dh - 1 - dy) : dy;
        const uint32_t ry = offY + ((y1 * yr + 32768u) >> 16);
        uint8_t* out = dst.data + static_cast<size_t>(dy) * dst.rowStride;
        const int stride = dst.pixelStride;
        for (uint32_t dx = 0; dx < dw; ++dx) {
            const uint32_t x1 = flipX ? (dw - 1 - dx) : dx;
            const uint32_t rx = offX + ((x1 * xr + 32768u) >> 16);
            uint32_t sx, sy;
            if (clockwise) {
                // 90 deg CW: (rx, ry) came from (sx = ry, sy = sh - 1 - rx)
                sx = ry < sw ? ry : (sw - 1);
                sy = rx < sh ? (sh - 1 - rx) : 0;
            } else {
                // 270 deg CW: (rx, ry) came from (sx = sw - 1 - ry, sy = rx)
                sx = ry < sw ? (sw - 1 - ry) : 0;
                sy = rx < sh ? rx : (sh - 1);
            }
            out[dx * stride] = src[static_cast<size_t>(sy) * sw + sx];
        }
    }
}

inline bool blit_i420_transformed(const uint8_t* src, uint32_t w, uint32_t h,
                                  const FrameTarget& t, int rotQuarters,
                                  bool flipX, bool flipY) {
    if (!src || !camera_geometry_supported(w, h) || !t.valid()) return false;
    const uint8_t* u = src + static_cast<size_t>(w) * h;
    const uint8_t* v = u + static_cast<size_t>(w / 2) * (h / 2);

    int rq = rotQuarters & 3;
    bool fx = flipX;
    bool fy = flipY;
    // 180 deg rotation is algebraically identical to flipping both X and Y.
    if (rq == 2) {
        rq = 0;
        fx = !fx;
        fy = !fy;
    }

    if (rq == 0) {
        blit_plane(src, w,     h,     t.y,  t.width,     t.height,     fx, fy);
        blit_plane(u,   w / 2, h / 2, t.cb, t.width / 2, t.height / 2, fx, fy);
        blit_plane(v,   w / 2, h / 2, t.cr, t.width / 2, t.height / 2, fx, fy);
        return true;
    }

    const bool cw = (rq == 1);
    blit_plane_rot90(src, w,     h,     t.y,  t.width,     t.height,     cw, fx, fy);
    blit_plane_rot90(u,   w / 2, h / 2, t.cb, t.width / 2, t.height / 2, cw, fx, fy);
    blit_plane_rot90(v,   w / 2, h / 2, t.cr, t.width / 2, t.height / 2, cw, fx, fy);
    return true;
}

inline bool blit_i420(const uint8_t* src, uint32_t w, uint32_t h, const FrameTarget& t) {
    return blit_i420_transformed(src, w, h, t, 0, false, false);
}

} // namespace recam
