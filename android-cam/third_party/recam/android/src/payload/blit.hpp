// Packed I420 to driver-described planes with optional rotation and mirroring.
// No heap allocations or shared row cache. Uses ARM64 NEON for contiguous burst
// writes to avoid Write-Combining penalties on Non-Cached Gralloc camera buffers.
#pragma once
#include "framesource.hpp"
#include <stddef.h>
#include <string.h>
#if defined(__ARM_NEON)
#include <arm_neon.h>
#endif

namespace recam {

inline void write_plane_row(uint8_t* dst, const uint8_t* src, uint32_t count, int stride) {
    if (stride == 1) {
        memcpy(dst, src, count);
        return;
    }
    for (uint32_t x = 0; x < count; ++x) dst[x * stride] = src[x];
}

inline void write_plane_row_reversed(uint8_t* dst, const uint8_t* src, uint32_t count, int stride) {
    if (stride == 1) {
        uint32_t x = 0;
#if defined(__ARM_NEON)
        for (; x + 16 <= count; x += 16) {
            uint8x16_t v = vld1q_u8(src + count - 16 - x);
            v = vrev64q_u8(v);
            v = vextq_u8(v, v, 8);
            vst1q_u8(dst + x, v);
        }
        for (; x + 8 <= count; x += 8) {
            uint8x8_t v = vld1_u8(src + count - 8 - x);
            v = vrev64_u8(v);
            vst1_u8(dst + x, v);
        }
#endif
        for (; x < count; ++x) dst[x] = src[count - 1 - x];
    } else {
        for (uint32_t x = 0; x < count; ++x) dst[x * stride] = src[count - 1 - x];
    }
}

// Single-pass contiguous UV interleave write (NV12: c0=U,c1=V; NV21: c0=V,c1=U).
// Eliminates strided 1-byte writes and two-pass WC bus flushes on Gralloc buffers.
inline void write_uv_interleaved_row(uint8_t* dstUv, const uint8_t* c0, const uint8_t* c1,
                                     uint32_t count, bool flipX) {
    uint32_t x = 0;
    if (!flipX) {
#if defined(__ARM_NEON)
        for (; x + 16 <= count; x += 16) {
            uint8x16x2_t uv;
            uv.val[0] = vld1q_u8(c0 + x);
            uv.val[1] = vld1q_u8(c1 + x);
            vst2q_u8(dstUv + x * 2, uv);
        }
        for (; x + 8 <= count; x += 8) {
            uint8x8x2_t uv;
            uv.val[0] = vld1_u8(c0 + x);
            uv.val[1] = vld1_u8(c1 + x);
            vst2_u8(dstUv + x * 2, uv);
        }
#endif
        for (; x < count; ++x) {
            const uint16_t packed = static_cast<uint16_t>(c0[x]) |
                                    (static_cast<uint16_t>(c1[x]) << 8);
            memcpy(dstUv + x * 2, &packed, sizeof(packed));
        }
    } else {
#if defined(__ARM_NEON)
        for (; x + 16 <= count; x += 16) {
            uint8x16_t v0 = vld1q_u8(c0 + count - 16 - x);
            uint8x16_t v1 = vld1q_u8(c1 + count - 16 - x);
            v0 = vrev64q_u8(v0);
            v0 = vextq_u8(v0, v0, 8);
            v1 = vrev64q_u8(v1);
            v1 = vextq_u8(v1, v1, 8);
            uint8x16x2_t uv;
            uv.val[0] = v0;
            uv.val[1] = v1;
            vst2q_u8(dstUv + x * 2, uv);
        }
        for (; x + 8 <= count; x += 8) {
            uint8x8_t v0 = vrev64_u8(vld1_u8(c0 + count - 8 - x));
            uint8x8_t v1 = vrev64_u8(vld1_u8(c1 + count - 8 - x));
            uint8x8x2_t uv;
            uv.val[0] = v0;
            uv.val[1] = v1;
            vst2_u8(dstUv + x * 2, uv);
        }
#endif
        for (; x < count; ++x) {
            const uint32_t rx = count - 1 - x;
            const uint16_t packed = static_cast<uint16_t>(c0[rx]) |
                                    (static_cast<uint16_t>(c1[rx]) << 8);
            memcpy(dstUv + x * 2, &packed, sizeof(packed));
        }
    }
}

inline void blend_rows_vertical_stack(const uint8_t* r0, const uint8_t* r1,
                                      uint8_t* out, uint32_t dw, uint32_t fraction) {
    const uint32_t w1u = (fraction + 128u) >> 8;
    if (w1u == 0) {
        memcpy(out, r0, dw);
        return;
    }
    if (w1u >= 256u) {
        memcpy(out, r1, dw);
        return;
    }
    const uint8_t w1 = static_cast<uint8_t>(w1u);
    const uint8_t w0 = static_cast<uint8_t>(256u - w1u);
    uint32_t x = 0;
#if defined(__ARM_NEON)
    const uint8x8_t vw0 = vdup_n_u8(w0);
    const uint8x8_t vw1 = vdup_n_u8(w1);
    for (; x + 16 <= dw; x += 16) {
        const uint8x16_t a = vld1q_u8(r0 + x);
        const uint8x16_t b = vld1q_u8(r1 + x);
        uint16x8_t lo = vmull_u8(vget_low_u8(a), vw0);
        lo = vmlal_u8(lo, vget_low_u8(b), vw1);
        uint16x8_t hi = vmull_u8(vget_high_u8(a), vw0);
        hi = vmlal_u8(hi, vget_high_u8(b), vw1);
        vst1q_u8(out + x, vcombine_u8(vrshrn_n_u16(lo, 8), vrshrn_n_u16(hi, 8)));
    }
    for (; x + 8 <= dw; x += 8) {
        const uint8x8_t a = vld1_u8(r0 + x);
        const uint8x8_t b = vld1_u8(r1 + x);
        uint16x8_t acc = vmull_u8(a, vw0);
        acc = vmlal_u8(acc, b, vw1);
        vst1_u8(out + x, vrshrn_n_u16(acc, 8));
    }
#endif
    for (; x < dw; ++x) {
        out[x] = static_cast<uint8_t>((r0[x] * w0 + r1[x] * w1 + 128u) >> 8);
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
    // Cached stack scratch avoids byte-by-byte writes directly into WC Gralloc memory.
    uint8_t rows[2][kCameraMaxDimension];
    uint8_t blendedRow[kCameraMaxDimension];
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
                ((static_cast<int>(in[b]) - in[a]) * static_cast<int>(sx & 65535u) >> 16));
        }
        indices[slot] = static_cast<int>(y);
    };
    for (uint32_t dy = 0; dy < dh; ++dy) {
        const uint32_t effY = flipY ? (dh - 1 - dy) : dy;
        const uint32_t sy = effY * yr;
        const uint32_t a = sy >> 16, b = a + 1 < sh ? a + 1 : a;
        const uint32_t fraction = sy & 65535u;
        if (indices[top ^ 1] == static_cast<int>(a)) top ^= 1;
        horizontal(a, top);
        uint8_t* out = dst.data + static_cast<size_t>(dy) * dst.rowStride;
        const uint8_t* finalRow = rows[top];
        if (fraction && a != b) {
            horizontal(b, top ^ 1);
            blend_rows_vertical_stack(rows[top], rows[top ^ 1], blendedRow, dw, fraction);
            finalRow = blendedRow;
        }
        if (!flipX) write_plane_row(out, finalRow, dw, dst.pixelStride);
        else        write_plane_row_reversed(out, finalRow, dw, dst.pixelStride);
    }
}

// Single-pass NV12/NV21 UV blit (both 1:1 and scaled) with contiguous NEON vst2q_u8 writes.
inline void blit_uv_semiplanar(const uint8_t* c0, const uint8_t* c1, uint32_t sw, uint32_t sh,
                               uint8_t* dstUv, int32_t dstRowStride, uint32_t dw, uint32_t dh,
                               bool flipX, bool flipY) {
    if (sw == dw && sh == dh) {
        for (uint32_t y = 0; y < dh; ++y) {
            const uint32_t sy = flipY ? (sh - 1 - y) : y;
            uint8_t* out = dstUv + static_cast<size_t>(y) * dstRowStride;
            write_uv_interleaved_row(out,
                                     c0 + static_cast<size_t>(sy) * sw,
                                     c1 + static_cast<size_t>(sy) * sw,
                                     dw, flipX);
        }
        return;
    }

    constexpr uint32_t kMaxChromaDim = kCameraMaxDimension / 2;
    uint8_t rows0[2][kMaxChromaDim];
    uint8_t rows1[2][kMaxChromaDim];
    uint8_t blended0[kMaxChromaDim];
    uint8_t blended1[kMaxChromaDim];
    int indices[2] = {-1, -1};
    unsigned top = 0;
    const uint32_t xr = dw > 1 ? ((sw - 1) << 16) / (dw - 1) : 0;
    const uint32_t yr = dh > 1 ? ((sh - 1) << 16) / (dh - 1) : 0;
    auto horizontal = [&](uint32_t y, unsigned slot) {
        if (indices[slot] == static_cast<int>(y)) return;
        const uint8_t* in0 = c0 + static_cast<size_t>(y) * sw;
        const uint8_t* in1 = c1 + static_cast<size_t>(y) * sw;
        for (uint32_t x = 0, sx = 0; x < dw; ++x, sx += xr) {
            const uint32_t a = sx >> 16, b = a + 1 < sw ? a + 1 : a;
            const int fx = static_cast<int>(sx & 65535u);
            rows0[slot][x] = static_cast<uint8_t>(in0[a] + ((static_cast<int>(in0[b]) - in0[a]) * fx >> 16));
            rows1[slot][x] = static_cast<uint8_t>(in1[a] + ((static_cast<int>(in1[b]) - in1[a]) * fx >> 16));
        }
        indices[slot] = static_cast<int>(y);
    };

    for (uint32_t dy = 0; dy < dh; ++dy) {
        const uint32_t effY = flipY ? (dh - 1 - dy) : dy;
        const uint32_t sy = effY * yr;
        const uint32_t a = sy >> 16, b = a + 1 < sh ? a + 1 : a;
        const uint32_t fraction = sy & 65535u;
        if (indices[top ^ 1] == static_cast<int>(a)) top ^= 1;
        horizontal(a, top);
        uint8_t* out = dstUv + static_cast<size_t>(dy) * dstRowStride;
        const uint8_t* f0 = rows0[top];
        const uint8_t* f1 = rows1[top];
        if (fraction && a != b) {
            horizontal(b, top ^ 1);
            blend_rows_vertical_stack(rows0[top], rows0[top ^ 1], blended0, dw, fraction);
            blend_rows_vertical_stack(rows1[top], rows1[top ^ 1], blended1, dw, fraction);
            f0 = blended0;
            f1 = blended1;
        }
        write_uv_interleaved_row(out, f0, f1, dw, flipX);
    }
}

// Rotates src by 90 deg CW (clockwise=true) or 270 deg CW (clockwise=false) with
// optional output flipX/flipY, staging each row on stack before contiguous WC write.
inline void blit_plane_rot90(const uint8_t* src, uint32_t sw, uint32_t sh,
                             const FrameTarget::Plane& dst, uint32_t dw, uint32_t dh,
                             bool clockwise, bool flipX, bool flipY) {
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

    uint8_t rowBuf[kCameraMaxDimension];
    for (uint32_t dy = 0; dy < dh; ++dy) {
        const uint32_t y1 = flipY ? (dh - 1 - dy) : dy;
        const uint32_t ry = offY + ((y1 * yr + 32768u) >> 16);
        const uint32_t sx = clockwise
            ? (ry < sw ? ry : (sw - 1))
            : (ry < sw ? (sw - 1 - ry) : 0);
        for (uint32_t dx = 0; dx < dw; ++dx) {
            const uint32_t x1 = flipX ? (dw - 1 - dx) : dx;
            const uint32_t rx = offX + ((x1 * xr + 32768u) >> 16);
            const uint32_t sy = clockwise
                ? (rx < sh ? (sh - 1 - rx) : 0)
                : (rx < sh ? rx : (sh - 1));
            rowBuf[dx] = src[static_cast<size_t>(sy) * sw + sx];
        }
        uint8_t* out = dst.data + static_cast<size_t>(dy) * dst.rowStride;
        write_plane_row(out, rowBuf, dw, dst.pixelStride);
    }
}

// Single-pass 90/270 rotated UV blit into NV12/NV21 using contiguous NEON vst2q_u8.
inline void blit_uv_semiplanar_rot90(const uint8_t* c0, const uint8_t* c1, uint32_t sw, uint32_t sh,
                                     uint8_t* dstUv, int32_t dstRowStride, uint32_t dw, uint32_t dh,
                                     bool clockwise, bool flipX, bool flipY) {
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

    constexpr uint32_t kMaxChromaDim = kCameraMaxDimension / 2;
    uint8_t row0[kMaxChromaDim];
    uint8_t row1[kMaxChromaDim];
    for (uint32_t dy = 0; dy < dh; ++dy) {
        const uint32_t y1 = flipY ? (dh - 1 - dy) : dy;
        const uint32_t ry = offY + ((y1 * yr + 32768u) >> 16);
        const uint32_t sx = clockwise
            ? (ry < sw ? ry : (sw - 1))
            : (ry < sw ? (sw - 1 - ry) : 0);
        for (uint32_t dx = 0; dx < dw; ++dx) {
            const uint32_t x1 = flipX ? (dw - 1 - dx) : dx;
            const uint32_t rx = offX + ((x1 * xr + 32768u) >> 16);
            const uint32_t sy = clockwise
                ? (rx < sh ? (sh - 1 - rx) : 0)
                : (rx < sh ? rx : (sh - 1));
            const size_t idx = static_cast<size_t>(sy) * sw + sx;
            row0[dx] = c0[idx];
            row1[dx] = c1[idx];
        }
        uint8_t* out = dstUv + static_cast<size_t>(dy) * dstRowStride;
        write_uv_interleaved_row(out, row0, row1, dw, false);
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

    const bool isNv12 = (t.cb.pixelStride == 2 && t.cr.pixelStride == 2 &&
                         t.cb.rowStride == t.cr.rowStride && t.cr.data == t.cb.data + 1);
    const bool isNv21 = (t.cb.pixelStride == 2 && t.cr.pixelStride == 2 &&
                         t.cb.rowStride == t.cr.rowStride && t.cb.data == t.cr.data + 1);

    if (rq == 0) {
        blit_plane(src, w, h, t.y, t.width, t.height, fx, fy);
        if (isNv12) {
            blit_uv_semiplanar(u, v, w / 2, h / 2, t.cb.data, t.cb.rowStride,
                               t.width / 2, t.height / 2, fx, fy);
        } else if (isNv21) {
            blit_uv_semiplanar(v, u, w / 2, h / 2, t.cr.data, t.cr.rowStride,
                               t.width / 2, t.height / 2, fx, fy);
        } else {
            blit_plane(u, w / 2, h / 2, t.cb, t.width / 2, t.height / 2, fx, fy);
            blit_plane(v, w / 2, h / 2, t.cr, t.width / 2, t.height / 2, fx, fy);
        }
        return true;
    }

    const bool cw = (rq == 1);
    blit_plane_rot90(src, w, h, t.y, t.width, t.height, cw, fx, fy);
    if (isNv12) {
        blit_uv_semiplanar_rot90(u, v, w / 2, h / 2, t.cb.data, t.cb.rowStride,
                                 t.width / 2, t.height / 2, cw, fx, fy);
    } else if (isNv21) {
        blit_uv_semiplanar_rot90(v, u, w / 2, h / 2, t.cr.data, t.cr.rowStride,
                                 t.width / 2, t.height / 2, cw, fx, fy);
    } else {
        blit_plane_rot90(u, w / 2, h / 2, t.cb, t.width / 2, t.height / 2, cw, fx, fy);
        blit_plane_rot90(v, w / 2, h / 2, t.cr, t.width / 2, t.height / 2, cw, fx, fy);
    }
    return true;
}

inline bool blit_i420(const uint8_t* src, uint32_t w, uint32_t h, const FrameTarget& t) {
    return blit_i420_transformed(src, w, h, t, 0, false, false);
}

} // namespace recam
