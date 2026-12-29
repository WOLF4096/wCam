#include <jni.h>
#include <vector>
#include <cstdint>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <algorithm>

// Baseline JPEG encoder with selectable chroma subsampling (4:4:4 / 4:2:2 / 4:2:0)
// and optional chroma noise reduction. Pure C++ so we don't depend on Skia's fixed
// (and non-configurable) JPEG subsampling.

namespace {

static const int ZIGZAG[64] = {
     0,  1,  8, 16,  9,  2,  3, 10,
    17, 24, 32, 25, 18, 11,  4,  5,
    12, 19, 26, 33, 40, 48, 41, 34,
    27, 20, 13,  6,  7, 14, 21, 28,
    35, 42, 49, 56, 57, 50, 43, 36,
    29, 22, 15, 23, 30, 37, 44, 51,
    58, 59, 52, 45, 38, 31, 39, 46,
    53, 60, 61, 54, 47, 55, 62, 63
};

static const unsigned char STD_LUM_QUANT[64] = {
    16, 11, 10, 16, 24, 40, 51, 61,
    12, 12, 14, 19, 26, 58, 60, 55,
    14, 13, 16, 24, 40, 57, 69, 56,
    14, 17, 22, 29, 51, 87, 80, 62,
    18, 22, 37, 56, 68, 109, 103, 77,
    24, 35, 55, 64, 81, 104, 113, 92,
    49, 64, 78, 87, 103, 121, 120, 101,
    72, 92, 95, 98, 112, 100, 103, 99
};

static const unsigned char STD_CHR_QUANT[64] = {
    17, 18, 24, 47, 99, 99, 99, 99,
    18, 21, 26, 66, 99, 99, 99, 99,
    24, 26, 56, 99, 99, 99, 99, 99,
    47, 66, 99, 99, 99, 99, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99
};

static const unsigned char DC_LUM_BITS[16] = {
    0, 1, 5, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0, 0, 0
};
static const unsigned char DC_LUM_VALS[12] = {
    0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11
};
static const unsigned char DC_CHR_BITS[16] = {
    0, 3, 1, 1, 1, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0
};
static const unsigned char DC_CHR_VALS[12] = {
    0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11
};

static const unsigned char AC_LUM_BITS[16] = {
    0, 2, 1, 3, 3, 2, 4, 3, 5, 5, 4, 4, 0, 0, 1, 0x7d
};
static const unsigned char AC_LUM_VALS[162] = {
    0x01, 0x02, 0x03, 0x00, 0x04, 0x11, 0x05, 0x12, 0x21, 0x31, 0x41, 0x06, 0x13, 0x51, 0x61, 0x07,
    0x22, 0x71, 0x14, 0x32, 0x81, 0x91, 0xa1, 0x08, 0x23, 0x42, 0xb1, 0xc1, 0x15, 0x52, 0xd1, 0xf0,
    0x24, 0x33, 0x62, 0x72, 0x82, 0x09, 0x0a, 0x16, 0x17, 0x18, 0x19, 0x1a, 0x25, 0x26, 0x27, 0x28,
    0x29, 0x2a, 0x34, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3a, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48, 0x49,
    0x4a, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5a, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69,
    0x6a, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7a, 0x83, 0x84, 0x85, 0x86, 0x87, 0x88, 0x89,
    0x8a, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9a, 0xa2, 0xa3, 0xa4, 0xa5, 0xa6, 0xa7,
    0xa8, 0xa9, 0xaa, 0xb2, 0xb3, 0xb4, 0xb5, 0xb6, 0xb7, 0xb8, 0xb9, 0xba, 0xc2, 0xc3, 0xc4, 0xc5,
    0xc6, 0xc7, 0xc8, 0xc9, 0xca, 0xd2, 0xd3, 0xd4, 0xd5, 0xd6, 0xd7, 0xd8, 0xd9, 0xda, 0xe1, 0xe2,
    0xe3, 0xe4, 0xe5, 0xe6, 0xe7, 0xe8, 0xe9, 0xea, 0xf1, 0xf2, 0xf3, 0xf4, 0xf5, 0xf6, 0xf7, 0xf8,
    0xf9, 0xfa
};

static const unsigned char AC_CHR_BITS[16] = {
    0, 2, 1, 2, 4, 4, 3, 4, 7, 5, 4, 4, 0, 1, 2, 0x77
};
static const unsigned char AC_CHR_VALS[162] = {
    0x00, 0x01, 0x02, 0x03, 0x11, 0x04, 0x05, 0x21, 0x31, 0x06, 0x12, 0x41, 0x51, 0x07, 0x61, 0x71,
    0x13, 0x22, 0x32, 0x81, 0x08, 0x14, 0x42, 0x91, 0xa1, 0xb1, 0xc1, 0x09, 0x23, 0x33, 0x52, 0xf0,
    0x15, 0x62, 0x72, 0xd1, 0x0a, 0x16, 0x24, 0x34, 0xe1, 0x25, 0xf1, 0x17, 0x18, 0x19, 0x1a, 0x26,
    0x27, 0x28, 0x29, 0x2a, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3a, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48,
    0x49, 0x4a, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5a, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68,
    0x69, 0x6a, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7a, 0x82, 0x83, 0x84, 0x85, 0x86, 0x87,
    0x88, 0x89, 0x8a, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9a, 0xa2, 0xa3, 0xa4, 0xa5,
    0xa6, 0xa7, 0xa8, 0xa9, 0xaa, 0xb2, 0xb3, 0xb4, 0xb5, 0xb6, 0xb7, 0xb8, 0xb9, 0xba, 0xc2, 0xc3,
    0xc4, 0xc5, 0xc6, 0xc7, 0xc8, 0xc9, 0xca, 0xd2, 0xd3, 0xd4, 0xd5, 0xd6, 0xd7, 0xd8, 0xd9, 0xda,
    0xe2, 0xe3, 0xe4, 0xe5, 0xe6, 0xe7, 0xe8, 0xe9, 0xea, 0xf2, 0xf3, 0xf4, 0xf5, 0xf6, 0xf7, 0xf8,
    0xf9, 0xfa
};

struct HuffTable {
    uint16_t code[256];
    uint8_t size[256];
};

static HuffTable g_dc_lum;
static HuffTable g_ac_lum;
static HuffTable g_dc_chr;
static HuffTable g_ac_chr;
static bool g_huff_init = false;

static void build_huff(HuffTable& t, const unsigned char* bits, const unsigned char* vals, int nvals) {
    memset(t.size, 0, sizeof(t.size));
    memset(t.code, 0, sizeof(t.code));
    int code = 0;
    int k = 0;
    for (int len = 1; len <= 16; ++len) {
        for (int i = 0; i < bits[len - 1]; ++i) {
            if (k >= nvals) return;
            int sym = vals[k++];
            t.code[sym] = (uint16_t)code;
            t.size[sym] = (uint8_t)len;
            ++code;
        }
        code <<= 1;
    }
}

static void init_huffman() {
    if (g_huff_init) return;
    build_huff(g_dc_lum, DC_LUM_BITS, DC_LUM_VALS, 12);
    build_huff(g_ac_lum, AC_LUM_BITS, AC_LUM_VALS, 162);
    build_huff(g_dc_chr, DC_CHR_BITS, DC_CHR_VALS, 12);
    build_huff(g_ac_chr, AC_CHR_BITS, AC_CHR_VALS, 162);
    g_huff_init = true;
}

static float g_cos[8][8];
static bool g_cos_init = false;

static void init_cos() {
    if (g_cos_init) return;
    const float PI = 3.14159265358979323846f;
    for (int u = 0; u < 8; ++u) {
        float alpha = (u == 0) ? 0.7071067811865476f : 1.0f;
        for (int x = 0; x < 8; ++x) {
            g_cos[u][x] = 0.5f * alpha * cosf((2.0f * x + 1.0f) * (float)u * PI / 16.0f);
        }
    }
    g_cos_init = true;
}

struct BitWriter {
    std::vector<uint8_t> out;
    uint32_t bitBuf = 0;
    int bitCnt = 0;

    void put(uint32_t code, int len) {
        if (len <= 0) return;
        bitBuf = (bitBuf << len) | (code & ((1u << len) - 1u));
        bitCnt += len;
        while (bitCnt >= 8) {
            bitCnt -= 8;
            uint8_t b = (uint8_t)((bitBuf >> bitCnt) & 0xFF);
            out.push_back(b);
            if (b == 0xFF) out.push_back(0x00);
        }
        // Drop already-written high bits so they don't pollute the next put().
        bitBuf &= (1u << bitCnt) - 1u;
    }

    void flush_bits() {
        if (bitCnt > 0) {
            int pad = 8 - bitCnt;
            put((1u << pad) - 1u, pad);
        }
    }
};

static void put_u16(std::vector<uint8_t>& out, int v) {
    out.push_back((uint8_t)((v >> 8) & 0xFF));
    out.push_back((uint8_t)(v & 0xFF));
}

// Compute 2D DCT-II for one 8x8 block (input centered around 0, output natural order).
static void fdct8x8(const float in[64], float out[64]) {
    float tmp[64];
    for (int y = 0; y < 8; ++y) {
        const float* row = in + y * 8;
        float* trow = tmp + y * 8;
        for (int u = 0; u < 8; ++u) {
            const float* c = g_cos[u];
            float s = 0.0f;
            for (int x = 0; x < 8; ++x) s += row[x] * c[x];
            trow[u] = s;
        }
    }
    for (int v = 0; v < 8; ++v) {
        const float* c = g_cos[v];
        for (int u = 0; u < 8; ++u) {
            float s = 0.0f;
            for (int y = 0; y < 8; ++y) s += tmp[y * 8 + u] * c[y];
            out[v * 8 + u] = s;
        }
    }
}

static inline int bitlen(int v) {
    int a = v < 0 ? -v : v;
    int n = 0;
    while (a > 0) { ++n; a >>= 1; }
    return n;
}

static void encode_block(BitWriter& bw, const uint8_t* plane, int pw, int ph,
                         int x0, int y0, const int* qtable, bool chroma,
                         int& prevDc) {
    float block[64];
    for (int y = 0; y < 8; ++y) {
        int py = y0 + y;
        if (py >= ph) py = ph - 1;
        const uint8_t* row = plane + py * pw;
        for (int x = 0; x < 8; ++x) {
            int px = x0 + x;
            if (px >= pw) px = pw - 1;
            block[y * 8 + x] = (float)row[px] - 128.0f;
        }
    }
    float dct[64];
    fdct8x8(block, dct);

    int coef[64];
    for (int k = 0; k < 64; ++k) {
        int idx = ZIGZAG[k];
        float q = dct[idx] / (float)qtable[idx];
        coef[k] = (int)lroundf(q);
    }

    const HuffTable& dcT = chroma ? g_dc_chr : g_dc_lum;
    const HuffTable& acT = chroma ? g_ac_chr : g_ac_lum;

    // DC
    int diff = coef[0] - prevDc;
    prevDc = coef[0];
    int cat = bitlen(diff);
    bw.put(dcT.code[cat], dcT.size[cat]);
    if (cat > 0) {
        int bits = diff >= 0 ? diff : diff + (1 << cat) - 1;
        bw.put((uint32_t)bits, cat);
    }

    // AC
    int run = 0;
    for (int k = 1; k < 64; ++k) {
        int v = coef[k];
        if (v == 0) { ++run; continue; }
        while (run >= 16) {
            bw.put(acT.code[0xF0], acT.size[0xF0]);
            run -= 16;
        }
        int c = bitlen(v);
        int sym = (run << 4) | c;
        bw.put(acT.code[sym], acT.size[sym]);
        int bits = v >= 0 ? v : v + (1 << c) - 1;
        bw.put((uint32_t)bits, c);
        run = 0;
    }
    if (run > 0) {
        bw.put(acT.code[0x00], acT.size[0x00]);
    }
}

// Simple box-blur based chroma noise reduction on a planar 8-bit channel.
static void denoise_chroma_plane(std::vector<uint8_t>& plane, int w, int h, int strength) {
    if (strength <= 0 || w <= 1 || h <= 1) return;
    int radius = 1 + (strength * 3) / 100; // 10 -> 1, 100 -> 4
    float weight = std::min(1.0f, (float)strength / 70.0f);
    std::vector<uint8_t> tmp((size_t)w * h);
    int win = radius * 2 + 1;
    // horizontal
    for (int y = 0; y < h; ++y) {
        const uint8_t* row = plane.data() + (size_t)y * w;
        uint8_t* dst = tmp.data() + (size_t)y * w;
        for (int x = 0; x < w; ++x) {
            int sum = 0;
            for (int dx = -radius; dx <= radius; ++dx) {
                int xx = x + dx;
                if (xx < 0) xx = 0;
                if (xx >= w) xx = w - 1;
                sum += row[xx];
            }
            dst[x] = (uint8_t)((sum + win / 2) / win);
        }
    }
    // vertical + blend
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            int sum = 0;
            for (int dy = -radius; dy <= radius; ++dy) {
                int yy = y + dy;
                if (yy < 0) yy = 0;
                if (yy >= h) yy = h - 1;
                sum += tmp[(size_t)yy * w + x];
            }
            float blurred = (float)((sum + win / 2) / win);
            float orig = (float)plane[(size_t)y * w + x];
            float mixed = orig * (1.0f - weight) + blurred * weight;
            plane[(size_t)y * w + x] = (uint8_t)std::max(0.0f, std::min(255.0f, mixed + 0.5f));
        }
    }
}

static void scale_quant_table(const unsigned char* base, int* out, int quality) {
    int q = quality;
    if (q < 1) q = 1;
    if (q > 100) q = 100;
    int scale = (q < 50) ? (5000 / q) : (200 - q * 2);
    for (int i = 0; i < 64; ++i) {
        int v = (base[i] * scale + 50) / 100;
        if (v < 1) v = 1;
        if (v > 255) v = 255;
        out[i] = v;
    }
}

static std::vector<uint8_t> encode_jpeg_impl(const int* pixels, int w, int h,
                                              int quality, int subsampling, int denoise) {
    init_huffman();
    init_cos();

    // subsampling: 0 = 4:4:4, 1 = 4:2:2, 2 = 4:2:0
    int downH = (subsampling == 0) ? 1 : 2;
    int downV = (subsampling == 2) ? 2 : 1;
    int cw = (w + downH - 1) / downH;
    int ch = (h + downV - 1) / downV;

    std::vector<uint8_t> yPlane((size_t)w * h);
    std::vector<uint8_t> cbPlane((size_t)cw * ch);
    std::vector<uint8_t> crPlane((size_t)cw * ch);

    for (int cy = 0; cy < ch; ++cy) {
        for (int cx = 0; cx < cw; ++cx) {
            int sumCb = 0, sumCr = 0, cnt = 0;
            for (int dy = 0; dy < downV; ++dy) {
                int y = cy * downV + dy;
                if (y >= h) continue;
                for (int dx = 0; dx < downH; ++dx) {
                    int x = cx * downH + dx;
                    if (x >= w) continue;
                    int argb = pixels[(size_t)y * w + x];
                    float r = (float)((argb >> 16) & 0xFF);
                    float g = (float)((argb >> 8) & 0xFF);
                    float b = (float)(argb & 0xFF);
                    float yy = 0.299f * r + 0.587f * g + 0.114f * b;
                    yPlane[(size_t)y * w + x] = (uint8_t)std::max(0.0f, std::min(255.0f, yy + 0.5f));
                    float cb = -0.168736f * r - 0.331264f * g + 0.5f * b + 128.0f;
                    float cr = 0.5f * r - 0.418688f * g - 0.081312f * b + 128.0f;
                    sumCb += (int)lroundf(cb);
                    sumCr += (int)lroundf(cr);
                    ++cnt;
                }
            }
            if (cnt <= 0) cnt = 1;
            int cbv = sumCb / cnt;
            int crv = sumCr / cnt;
            cbPlane[(size_t)cy * cw + cx] = (uint8_t)std::max(0, std::min(255, cbv));
            crPlane[(size_t)cy * cw + cx] = (uint8_t)std::max(0, std::min(255, crv));
        }
    }

    if (denoise > 0) {
        denoise_chroma_plane(cbPlane, cw, ch, denoise);
        denoise_chroma_plane(crPlane, cw, ch, denoise);
    }

    int yQ[64], cQ[64];
    scale_quant_table(STD_LUM_QUANT, yQ, quality);
    scale_quant_table(STD_CHR_QUANT, cQ, quality);

    BitWriter bw;
    // SOI
    bw.out.push_back(0xFF); bw.out.push_back(0xD8);
    // APP0 JFIF
    bw.out.push_back(0xFF); bw.out.push_back(0xE0);
    put_u16(bw.out, 16);
    const unsigned char jfif[14] = {'J','F','I','F',0,1,1,0,0,1,0,1,0,0};
    bw.out.insert(bw.out.end(), jfif, jfif + 14);

    // DQT
    bw.out.push_back(0xFF); bw.out.push_back(0xDB);
    put_u16(bw.out, 2 + 65 * 2);
    bw.out.push_back(0x00);
    for (int i = 0; i < 64; ++i) bw.out.push_back((uint8_t)yQ[ZIGZAG[i]]);
    bw.out.push_back(0x01);
    for (int i = 0; i < 64; ++i) bw.out.push_back((uint8_t)cQ[ZIGZAG[i]]);

    // SOF0
    bw.out.push_back(0xFF); bw.out.push_back(0xC0);
    put_u16(bw.out, 8 + 3 * 3);
    bw.out.push_back(8);
    put_u16(bw.out, h);
    put_u16(bw.out, w);
    bw.out.push_back(3);
    int yH = (subsampling == 0) ? 1 : 2;
    int yV = (subsampling == 2) ? 2 : 1;
    bw.out.push_back(1); bw.out.push_back((uint8_t)((yH << 4) | yV)); bw.out.push_back(0);
    bw.out.push_back(2); bw.out.push_back(0x11); bw.out.push_back(1);
    bw.out.push_back(3); bw.out.push_back(0x11); bw.out.push_back(1);

    // DHT
    auto write_dht = [&](uint8_t tc_th, const unsigned char* bits, const unsigned char* vals, int nvals) {
        bw.out.push_back(0xFF); bw.out.push_back(0xC4);
        put_u16(bw.out, 2 + 1 + 16 + nvals);
        bw.out.push_back(tc_th);
        bw.out.insert(bw.out.end(), bits, bits + 16);
        bw.out.insert(bw.out.end(), vals, vals + nvals);
    };
    write_dht(0x00, DC_LUM_BITS, DC_LUM_VALS, 12);
    write_dht(0x10, AC_LUM_BITS, AC_LUM_VALS, 162);
    write_dht(0x01, DC_CHR_BITS, DC_CHR_VALS, 12);
    write_dht(0x11, AC_CHR_BITS, AC_CHR_VALS, 162);

    // SOS
    bw.out.push_back(0xFF); bw.out.push_back(0xDA);
    put_u16(bw.out, 6 + 2 * 3);
    bw.out.push_back(3);
    bw.out.push_back(1); bw.out.push_back(0x00);
    bw.out.push_back(2); bw.out.push_back(0x11);
    bw.out.push_back(3); bw.out.push_back(0x11);
    bw.out.push_back(0); bw.out.push_back(63); bw.out.push_back(0);

    int mcuW = 8 * yH;
    int mcuH = 8 * yV;
    int mcuCols = (w + mcuW - 1) / mcuW;
    int mcuRows = (h + mcuH - 1) / mcuH;
    int prevY = 0, prevCb = 0, prevCr = 0;

    for (int my = 0; my < mcuRows; ++my) {
        for (int mx = 0; mx < mcuCols; ++mx) {
            for (int by = 0; by < yV; ++by) {
                for (int bx = 0; bx < yH; ++bx) {
                    encode_block(bw, yPlane.data(), w, h,
                                 mx * mcuW + bx * 8, my * mcuH + by * 8,
                                 yQ, false, prevY);
                }
            }
            encode_block(bw, cbPlane.data(), cw, ch, mx * 8, my * 8, cQ, true, prevCb);
            encode_block(bw, crPlane.data(), cw, ch, mx * 8, my * 8, cQ, true, prevCr);
        }
    }

    bw.flush_bits();
    bw.out.push_back(0xFF); bw.out.push_back(0xD9);
    return bw.out;
}

} // namespace

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_example_wcam_camera_DemosaicEngine_nativeEncodeJpeg(
        JNIEnv* env, jobject thiz,
        jintArray pixels, jint width, jint height,
        jint quality, jint subsampling, jint denoise) {
    if (pixels == nullptr || width <= 0 || height <= 0) return nullptr;
    jint* px = env->GetIntArrayElements(pixels, nullptr);
    if (px == nullptr) return nullptr;
    std::vector<uint8_t> data;
    try {
        data = encode_jpeg_impl(px, width, height, quality, subsampling, denoise);
    } catch (...) {
        env->ReleaseIntArrayElements(pixels, px, JNI_ABORT);
        return nullptr;
    }
    env->ReleaseIntArrayElements(pixels, px, JNI_ABORT);
    jbyteArray arr = env->NewByteArray((jsize)data.size());
    if (arr != nullptr) {
        env->SetByteArrayRegion(arr, 0, (jsize)data.size(), (const jbyte*)data.data());
    }
    return arr;
}
