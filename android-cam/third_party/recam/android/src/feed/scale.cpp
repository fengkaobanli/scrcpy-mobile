#include "scale.hpp"

#include <string.h>
#include <vector>
#include <utility>
#if defined(__ARM_NEON)
#include <arm_neon.h>
#endif

namespace recam {

namespace {

struct HorizTable {
    int32_t              sw = 0;
    int32_t              dw = 0;
    int32_t              pixelStride = 0;
    std::vector<int32_t> x0;
    std::vector<int32_t> x1;
    std::vector<uint8_t> w0;
    std::vector<uint8_t> w1;
};

struct ScaleScratch {
    static constexpr int kTableCacheSize = 8;
    HorizTable           tables[kTableCacheSize];
    int                  nextEvict = 0;

    std::vector<uint8_t> row0;
    std::vector<uint8_t> row1;
    std::vector<uint8_t> uvRow0U;
    std::vector<uint8_t> uvRow0V;
    std::vector<uint8_t> uvRow1U;
    std::vector<uint8_t> uvRow1V;
    std::vector<uint8_t> deintU;
    std::vector<uint8_t> deintV;

    const HorizTable& get_table(int32_t sw, int32_t dw, int32_t pixelStride)
    {
        for (int i = 0; i < kTableCacheSize; ++i) {
            if (tables[i].sw == sw && tables[i].dw == dw &&
                tables[i].pixelStride == pixelStride) {
                return tables[i];
            }
        }
        HorizTable& t = tables[nextEvict];
        nextEvict = (nextEvict + 1) % kTableCacheSize;
        t.sw = sw;
        t.dw = dw;
        t.pixelStride = pixelStride;
        t.x0.resize(static_cast<size_t>(dw));
        t.x1.resize(static_cast<size_t>(dw));
        t.w0.resize(static_cast<size_t>(dw));
        t.w1.resize(static_cast<size_t>(dw));

        const uint32_t xr = dw > 1 ? (static_cast<uint32_t>(sw - 1) << 16) / (dw - 1) : 0;
        for (int32_t x = 0; x < dw; ++x) {
            const uint32_t sx = static_cast<uint32_t>(x) * xr;
            const int32_t idx0 = static_cast<int32_t>(sx >> 16);
            const int32_t idx1 = idx0 + 1 < sw ? idx0 + 1 : idx0;
            const uint8_t frac8 = static_cast<uint8_t>((sx & 65535u) >> 8);
            t.x0[static_cast<size_t>(x)] = idx0 * pixelStride;
            t.x1[static_cast<size_t>(x)] = idx1 * pixelStride;
            t.w1[static_cast<size_t>(x)] = frac8;
            t.w0[static_cast<size_t>(x)] = static_cast<uint8_t>(255u - frac8);
        }
        return t;
    }
};

thread_local ScaleScratch g_scratch;

inline void deinterleave_row_uv(const uint8_t* uvIn, uint8_t* dst0, uint8_t* dst1, int32_t count)
{
    int32_t x = 0;
#if defined(__ARM_NEON)
    for (; x + 16 <= count; x += 16) {
        const uint8x16x2_t pair = vld2q_u8(uvIn + x * 2);
        vst1q_u8(dst0 + x, pair.val[0]);
        vst1q_u8(dst1 + x, pair.val[1]);
    }
    for (; x + 8 <= count; x += 8) {
        const uint8x8x2_t pair = vld2_u8(uvIn + x * 2);
        vst1_u8(dst0 + x, pair.val[0]);
        vst1_u8(dst1 + x, pair.val[1]);
    }
#endif
    for (; x < count; ++x) {
        dst0[x] = uvIn[x * 2];
        dst1[x] = uvIn[x * 2 + 1];
    }
}

inline void interp_row_horiz(const uint8_t* in, uint8_t* out, const HorizTable& tbl)
{
    const int32_t dw = tbl.dw;
    const int32_t* x0 = tbl.x0.data();
    const int32_t* x1 = tbl.x1.data();
    const uint8_t* w0 = tbl.w0.data();
    const uint8_t* w1 = tbl.w1.data();

    int32_t x = 0;
#if defined(__ARM_NEON)
    for (; x + 8 <= dw; x += 8) {
        const uint8_t aBuf[8] = {
            in[x0[x + 0]], in[x0[x + 1]], in[x0[x + 2]], in[x0[x + 3]],
            in[x0[x + 4]], in[x0[x + 5]], in[x0[x + 6]], in[x0[x + 7]],
        };
        const uint8_t bBuf[8] = {
            in[x1[x + 0]], in[x1[x + 1]], in[x1[x + 2]], in[x1[x + 3]],
            in[x1[x + 4]], in[x1[x + 5]], in[x1[x + 6]], in[x1[x + 7]],
        };
        const uint8x8_t va = vld1_u8(aBuf);
        const uint8x8_t vb = vld1_u8(bBuf);
        const uint8x8_t vw0 = vld1_u8(w0 + x);
        const uint8x8_t vw1 = vld1_u8(w1 + x);
        // Exact 8-bit lerp: a * (256 - w1) + b * w1 = a * (255 - w1) + a + b * w1.
        uint16x8_t acc = vmull_u8(va, vw0);
        acc = vaddw_u8(acc, va);
        acc = vmlal_u8(acc, vb, vw1);
        vst1_u8(out + x, vrshrn_n_u16(acc, 8));
    }
#endif
    for (; x < dw; ++x) {
        const uint32_t a = in[x0[x]];
        const uint32_t b = in[x1[x]];
        const uint32_t fw1 = w1[x];
        out[x] = static_cast<uint8_t>((a * (256u - fw1) + b * fw1 + 128u) >> 8);
    }
}

inline void blend_rows_vertical(const uint8_t* top, const uint8_t* bot,
                                uint8_t* out, int32_t dw, uint32_t fy)
{
    const uint32_t w1u = (fy + 128u) >> 8;
    if (w1u == 0) {
        memcpy(out, top, static_cast<size_t>(dw));
        return;
    }
    if (w1u >= 256u) {
        memcpy(out, bot, static_cast<size_t>(dw));
        return;
    }
    const uint8_t w1 = static_cast<uint8_t>(w1u);
    const uint8_t w0 = static_cast<uint8_t>(256u - w1u);

    int32_t x = 0;
#if defined(__ARM_NEON)
    const uint8x8_t vw0 = vdup_n_u8(w0);
    const uint8x8_t vw1 = vdup_n_u8(w1);
    for (; x + 16 <= dw; x += 16) {
        const uint8x16_t a = vld1q_u8(top + x);
        const uint8x16_t b = vld1q_u8(bot + x);
        uint16x8_t lo = vmull_u8(vget_low_u8(a), vw0);
        lo = vmlal_u8(lo, vget_low_u8(b), vw1);
        uint16x8_t hi = vmull_u8(vget_high_u8(a), vw0);
        hi = vmlal_u8(hi, vget_high_u8(b), vw1);
        vst1q_u8(out + x, vcombine_u8(vrshrn_n_u16(lo, 8), vrshrn_n_u16(hi, 8)));
    }
    for (; x + 8 <= dw; x += 8) {
        const uint8x8_t a = vld1_u8(top + x);
        const uint8x8_t b = vld1_u8(bot + x);
        uint16x8_t acc = vmull_u8(a, vw0);
        acc = vmlal_u8(acc, b, vw1);
        vst1_u8(out + x, vrshrn_n_u16(acc, 8));
    }
#endif
    for (; x < dw; ++x) {
        out[x] = static_cast<uint8_t>((top[x] * w0 + bot[x] * w1 + 128u) >> 8);
    }
}

// Bilinear interpolation using persistent thread-local buffers and ARM64 NEON.
void resample(const SrcPlane& s, int32_t sw, int32_t sh,
              uint8_t* dst, int32_t dw, int32_t dh)
{
    const uint32_t yr = dh > 1 ? (static_cast<uint32_t>(sh - 1) << 16) / (dh - 1) : 0;
    const HorizTable* tbl = (sw == dw && s.pixelStride == 1)
        ? nullptr
        : &g_scratch.get_table(sw, dw, s.pixelStride);

    g_scratch.row0.resize(static_cast<size_t>(dw));
    g_scratch.row1.resize(static_cast<size_t>(dw));
    uint8_t* rows[2] = { g_scratch.row0.data(), g_scratch.row1.data() };
    int32_t rowIndex[2] = { -1, -1 };

    auto horizontal = [&](int32_t y, int slot) {
        if (rowIndex[slot] == y) return;
        const uint8_t* in = s.data + static_cast<size_t>(y) * s.rowStride;
        uint8_t* out = rows[slot];
        if (!tbl) {
            memcpy(out, in, static_cast<size_t>(dw));
        } else {
            interp_row_horiz(in, out, *tbl);
        }
        rowIndex[slot] = y;
    };

    for (int32_t y = 0; y < dh; ++y) {
        const uint32_t sy = static_cast<uint32_t>(y) * yr;
        const int32_t y0 = static_cast<int32_t>(sy >> 16);
        const int32_t y1 = y0 + 1 < sh ? y0 + 1 : y0;
        const uint32_t fy = sy & 65535u;
        if (rowIndex[1] == y0) {
            std::swap(rows[0], rows[1]);
            std::swap(rowIndex[0], rowIndex[1]);
        }
        horizontal(y0, 0);
        uint8_t* out = dst + static_cast<size_t>(y) * dw;
        if (!fy || y0 == y1) {
            memcpy(out, rows[0], static_cast<size_t>(dw));
            continue;
        }
        horizontal(y1, 1);
        blend_rows_vertical(rows[0], rows[1], out, dw, fy);
    }
}

void deinterleave_semiplanar_uv(const uint8_t* uvData, int32_t uvRowStride,
                                uint8_t* dst0, uint8_t* dst1, int32_t cw, int32_t ch)
{
    for (int32_t y = 0; y < ch; ++y) {
        const uint8_t* in = uvData + static_cast<size_t>(y) * uvRowStride;
        deinterleave_row_uv(in,
                            dst0 + static_cast<size_t>(y) * cw,
                            dst1 + static_cast<size_t>(y) * cw,
                            cw);
    }
}

// Single-pass NEON deinterleave + bilinear resample for NV12 / NV21 chroma planes.
void resample_semiplanar_uv(const uint8_t* uvData, int32_t uvRowStride,
                            int32_t sw, int32_t sh,
                            uint8_t* dst0, uint8_t* dst1,
                            int32_t dw, int32_t dh)
{
    const uint32_t yr = dh > 1 ? (static_cast<uint32_t>(sh - 1) << 16) / (dh - 1) : 0;
    const HorizTable* tbl = (sw == dw) ? nullptr : &g_scratch.get_table(sw, dw, 1);

    g_scratch.uvRow0U.resize(static_cast<size_t>(dw));
    g_scratch.uvRow0V.resize(static_cast<size_t>(dw));
    g_scratch.uvRow1U.resize(static_cast<size_t>(dw));
    g_scratch.uvRow1V.resize(static_cast<size_t>(dw));
    if (tbl) {
        g_scratch.deintU.resize(static_cast<size_t>(sw));
        g_scratch.deintV.resize(static_cast<size_t>(sw));
    }

    uint8_t* rows0[2] = { g_scratch.uvRow0U.data(), g_scratch.uvRow1U.data() };
    uint8_t* rows1[2] = { g_scratch.uvRow0V.data(), g_scratch.uvRow1V.data() };
    int32_t rowIndex[2] = { -1, -1 };

    auto horizontal = [&](int32_t y, int slot) {
        if (rowIndex[slot] == y) return;
        const uint8_t* in = uvData + static_cast<size_t>(y) * uvRowStride;
        if (!tbl) {
            deinterleave_row_uv(in, rows0[slot], rows1[slot], dw);
        } else {
            deinterleave_row_uv(in, g_scratch.deintU.data(), g_scratch.deintV.data(), sw);
            interp_row_horiz(g_scratch.deintU.data(), rows0[slot], *tbl);
            interp_row_horiz(g_scratch.deintV.data(), rows1[slot], *tbl);
        }
        rowIndex[slot] = y;
    };

    for (int32_t y = 0; y < dh; ++y) {
        const uint32_t sy = static_cast<uint32_t>(y) * yr;
        const int32_t y0 = static_cast<int32_t>(sy >> 16);
        const int32_t y1 = y0 + 1 < sh ? y0 + 1 : y0;
        const uint32_t fy = sy & 65535u;
        if (rowIndex[1] == y0) {
            std::swap(rows0[0], rows0[1]);
            std::swap(rows1[0], rows1[1]);
            std::swap(rowIndex[0], rowIndex[1]);
        }
        horizontal(y0, 0);
        uint8_t* out0 = dst0 + static_cast<size_t>(y) * dw;
        uint8_t* out1 = dst1 + static_cast<size_t>(y) * dw;
        if (!fy || y0 == y1) {
            memcpy(out0, rows0[0], static_cast<size_t>(dw));
            memcpy(out1, rows1[0], static_cast<size_t>(dw));
            continue;
        }
        horizontal(y1, 1);
        blend_rows_vertical(rows0[0], rows0[1], out0, dw, fy);
        blend_rows_vertical(rows1[0], rows1[1], out1, dw, fy);
    }
}

void copy_plane(const SrcPlane& s, uint8_t* dst, int32_t w, int32_t h)
{
    if (s.pixelStride == 1 && s.rowStride == w) {
        memcpy(dst, s.data, static_cast<size_t>(w) * h);
        return;
    }
    for (int32_t y = 0; y < h; y++) {
        const uint8_t* in = s.data + static_cast<size_t>(y) * s.rowStride;
        uint8_t* out = dst + static_cast<size_t>(y) * w;
        if (s.pixelStride == 1) {
            memcpy(out, in, static_cast<size_t>(w));
        } else {
            for (int32_t x = 0; x < w; x++) out[x] = in[x * s.pixelStride];
        }
    }
}

}  // namespace

bool scale_to_i420(const SrcFrame& src, uint8_t* dst, uint32_t dstW, uint32_t dstH)
{
    if (!dst || !src.y.data || !src.cb.data || !src.cr.data) return false;
    if (src.width < 2 || src.height < 2 || src.width > 16384 || src.height > 16384 ||
        dstW < 2 || dstH < 2 || dstW > 16384 || dstH > 16384 ||
        ((src.width | src.height | dstW | dstH) & 1)) return false;
    for (const auto& plane : {src.y, src.cb, src.cr})
        if (plane.rowStride <= 0 || plane.pixelStride < 1 || plane.pixelStride > 4) return false;
    if (static_cast<int64_t>(src.y.rowStride) < static_cast<int64_t>(src.width - 1) * src.y.pixelStride + 1 ||
        static_cast<int64_t>(src.cb.rowStride) < static_cast<int64_t>(src.width / 2 - 1) * src.cb.pixelStride + 1 ||
        static_cast<int64_t>(src.cr.rowStride) < static_cast<int64_t>(src.width / 2 - 1) * src.cr.pixelStride + 1)
        return false;

    const int32_t dw = static_cast<int32_t>(dstW), dh = static_cast<int32_t>(dstH);
    const int32_t dcw = dw / 2, dch = dh / 2;

    uint8_t* y = dst;
    uint8_t* u = y + static_cast<size_t>(dw) * dh;
    uint8_t* v = u + static_cast<size_t>(dcw) * dch;

    const bool isNv12 = (src.cb.pixelStride == 2 && src.cr.pixelStride == 2 &&
                         src.cb.rowStride == src.cr.rowStride && src.cr.data == src.cb.data + 1);
    const bool isNv21 = (src.cb.pixelStride == 2 && src.cr.pixelStride == 2 &&
                         src.cb.rowStride == src.cr.rowStride && src.cb.data == src.cr.data + 1);

    if (dw == src.width && dh == src.height) {
        copy_plane(src.y, y, dw, dh);
        if (isNv12) {
            deinterleave_semiplanar_uv(src.cb.data, src.cb.rowStride, u, v, dcw, dch);
        } else if (isNv21) {
            deinterleave_semiplanar_uv(src.cr.data, src.cr.rowStride, v, u, dcw, dch);
        } else {
            copy_plane(src.cb, u, dcw, dch);
            copy_plane(src.cr, v, dcw, dch);
        }
        return true;
    }

    // Centre-crop, not letterbox: black bars would announce the substitution.
    int32_t cw = src.width, ch = src.height;
    if (static_cast<int64_t>(src.width) * dh > static_cast<int64_t>(dw) * src.height)
        cw = static_cast<int32_t>(static_cast<int64_t>(src.height) * dw / dh);
    else
        ch = static_cast<int32_t>(static_cast<int64_t>(src.width) * dh / dw);

    // Even, so the crop lands on a chroma sample rather than between two.
    cw &= ~1; ch &= ~1;
    if (cw < 2 || ch < 2) return false;
    const int32_t cx = ((src.width - cw) / 2) & ~1;
    const int32_t cy = ((src.height - ch) / 2) & ~1;

    SrcPlane py = src.y, pu = src.cb, pv = src.cr;
    py.data += static_cast<size_t>(cy) * py.rowStride + static_cast<size_t>(cx) * py.pixelStride;
    pu.data += static_cast<size_t>(cy / 2) * pu.rowStride + static_cast<size_t>(cx / 2) * pu.pixelStride;
    pv.data += static_cast<size_t>(cy / 2) * pv.rowStride + static_cast<size_t>(cx / 2) * pv.pixelStride;

    if (cw == dw && ch == dh) {
        copy_plane(py, y, dw, dh);
        if (isNv12) {
            deinterleave_semiplanar_uv(pu.data, pu.rowStride, u, v, dcw, dch);
        } else if (isNv21) {
            deinterleave_semiplanar_uv(pv.data, pv.rowStride, v, u, dcw, dch);
        } else {
            copy_plane(pu, u, dcw, dch);
            copy_plane(pv, v, dcw, dch);
        }
        return true;
    }

    resample(py, cw, ch, y, dw, dh);
    if (isNv12) {
        resample_semiplanar_uv(pu.data, pu.rowStride, cw / 2, ch / 2, u, v, dcw, dch);
    } else if (isNv21) {
        resample_semiplanar_uv(pv.data, pv.rowStride, cw / 2, ch / 2, v, u, dcw, dch);
    } else {
        resample(pu, cw / 2, ch / 2, u, dcw, dch);
        resample(pv, cw / 2, ch / 2, v, dcw, dch);
    }
    return true;
}

}  // namespace recam
