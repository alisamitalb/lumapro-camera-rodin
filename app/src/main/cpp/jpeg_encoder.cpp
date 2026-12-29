#include "jpeg_encoder.h"

#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstring>
#include <thread>

namespace lumapro {

namespace {

constexpr size_t kOutBufSize = 65536;

// Standard ITU-T T.81 Annex K ZigZag order
constexpr uint8_t kZigZag[64] = {
     0,  1,  8, 16,  9,  2,  3, 10,
    17, 24, 32, 25, 18, 11,  4,  5,
    12, 19, 26, 33, 40, 48, 41, 34,
    27, 20, 13,  6,  7, 14, 21, 28,
    35, 42, 49, 56, 57, 50, 43, 36,
    29, 22, 15, 23, 30, 37, 44, 51,
    58, 59, 52, 45, 38, 31, 39, 46,
    53, 60, 61, 54, 47, 55, 62, 63
};

// Standard ITU-T T.81 Annex K Quantization Tables (natural order)
constexpr uint8_t kStdQuantY[64] = {
    16, 11, 10, 16,  24,  40,  51,  61,
    12, 12, 14, 19,  26,  58,  60,  55,
    14, 13, 16, 24,  40,  57,  69,  56,
    14, 17, 22, 29,  51,  87,  80,  62,
    18, 22, 37, 56,  68, 109, 103,  77,
    24, 35, 55, 64,  81, 104, 113,  92,
    49, 64, 78, 87, 103, 121, 120, 101,
    72, 92, 95, 98, 112, 100, 103,  99
};

constexpr uint8_t kStdQuantC[64] = {
    17, 18, 24, 47, 99, 99, 99, 99,
    18, 21, 26, 66, 99, 99, 99, 99,
    24, 26, 56, 99, 99, 99, 99, 99,
    47, 66, 99, 99, 99, 99, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99
};

// Standard ITU-T T.81 Annex K Huffman Tables
constexpr uint8_t kBitsDcY[16] = {0,1,5,1,1,1,1,1,1,0,0,0,0,0,0,0};
constexpr uint8_t kValsDcY[12] = {0,1,2,3,4,5,6,7,8,9,10,11};

constexpr uint8_t kBitsDcC[16] = {0,3,1,1,1,1,1,1,1,1,1,0,0,0,0,0};
constexpr uint8_t kValsDcC[12] = {0,1,2,3,4,5,6,7,8,9,10,11};

constexpr uint8_t kBitsAcY[16] = {0,2,1,3,3,2,4,3,5,5,4,4,0,0,1,0x7d};
constexpr uint8_t kValsAcY[162] = {
    0x01, 0x02, 0x03, 0x00, 0x04, 0x11, 0x05, 0x12,
    0x21, 0x31, 0x41, 0x06, 0x13, 0x51, 0x61, 0x07,
    0x22, 0x71, 0x14, 0x32, 0x81, 0x91, 0xa1, 0x08,
    0x23, 0x42, 0xb1, 0xc1, 0x15, 0x52, 0xd1, 0xf0,
    0x24, 0x33, 0x62, 0x72, 0x82, 0x09, 0x0a, 0x16,
    0x17, 0x18, 0x19, 0x1a, 0x25, 0x26, 0x27, 0x28,
    0x29, 0x2a, 0x34, 0x35, 0x36, 0x37, 0x38, 0x39,
    0x3a, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48, 0x49,
    0x4a, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59,
    0x5a, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69,
    0x6a, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79,
    0x7a, 0x83, 0x84, 0x85, 0x86, 0x87, 0x88, 0x89,
    0x8a, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98,
    0x99, 0x9a, 0xa2, 0xa3, 0xa4, 0xa5, 0xa6, 0xa7,
    0xa8, 0xa9, 0xaa, 0xb2, 0xb3, 0xb4, 0xb5, 0xb6,
    0xb7, 0xb8, 0xb9, 0xba, 0xc2, 0xc3, 0xc4, 0xc5,
    0xc6, 0xc7, 0xc8, 0xc9, 0xca, 0xd2, 0xd3, 0xd4,
    0xd5, 0xd6, 0xd7, 0xd8, 0xd9, 0xda, 0xe1, 0xe2,
    0xe3, 0xe4, 0xe5, 0xe6, 0xe7, 0xe8, 0xe9, 0xea,
    0xf1, 0xf2, 0xf3, 0xf4, 0xf5, 0xf6, 0xf7, 0xf8,
    0xf9, 0xfa
};

constexpr uint8_t kBitsAcC[16] = {0,2,1,2,4,4,3,4,7,5,4,4,0,1,2,0x77};
constexpr uint8_t kValsAcC[162] = {
    0x00, 0x01, 0x02, 0x03, 0x11, 0x04, 0x05, 0x21,
    0x31, 0x06, 0x12, 0x41, 0x51, 0x07, 0x61, 0x71,
    0x13, 0x22, 0x32, 0x81, 0x08, 0x14, 0x42, 0x91,
    0xa1, 0xb1, 0xc1, 0x09, 0x23, 0x33, 0x52, 0xf0,
    0x15, 0x62, 0x72, 0xd1, 0x0a, 0x16, 0x24, 0x34,
    0xe1, 0x25, 0xf1, 0x17, 0x18, 0x19, 0x1a, 0x26,
    0x27, 0x28, 0x29, 0x2a, 0x35, 0x36, 0x37, 0x38,
    0x39, 0x3a, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48,
    0x49, 0x4a, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58,
    0x59, 0x5a, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68,
    0x69, 0x6a, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78,
    0x79, 0x7a, 0x82, 0x83, 0x84, 0x85, 0x86, 0x87,
    0x88, 0x89, 0x8a, 0x92, 0x93, 0x94, 0x95, 0x96,
    0x97, 0x98, 0x99, 0x9a, 0xa2, 0xa3, 0xa4, 0xa5,
    0xa6, 0xa7, 0xa8, 0xa9, 0xaa, 0xb2, 0xb3, 0xb4,
    0xb5, 0xb6, 0xb7, 0xb8, 0xb9, 0xba, 0xc2, 0xc3,
    0xc4, 0xc5, 0xc6, 0xc7, 0xc8, 0xc9, 0xca, 0xd2,
    0xd3, 0xd4, 0xd5, 0xd6, 0xd7, 0xd8, 0xd9, 0xda,
    0xe2, 0xe3, 0xe4, 0xe5, 0xe6, 0xe7, 0xe8, 0xe9,
    0xea, 0xf2, 0xf3, 0xf4, 0xf5, 0xf6, 0xf7, 0xf8,
    0xf9, 0xfa
};

constexpr float kAanScale[8] = {
    1.0f, 1.387039845f, 1.306562965f, 1.175875602f,
    1.0f, 0.785694958f, 0.541196100f, 0.275899379f
};

// Fast Arai-Agui-Nakajima 8x8 Separable Forward DCT (in-place on float[64])
inline void fdctAan8x8(float* d) {
    // Rows
    for (int r = 0; r < 8; ++r) {
        float* p = d + r * 8;
        float t0 = p[0] + p[7], t7 = p[0] - p[7];
        float t1 = p[1] + p[6], t6 = p[1] - p[6];
        float t2 = p[2] + p[5], t5 = p[2] - p[5];
        float t3 = p[3] + p[4], t4 = p[3] - p[4];

        float t10 = t0 + t3, t13 = t0 - t3;
        float t11 = t1 + t2, t12 = t1 - t2;

        p[0] = t10 + t11;
        p[4] = t10 - t11;
        float z1 = (t12 + t13) * 0.707106781f;
        p[2] = t13 + z1;
        p[6] = t13 - z1;

        t10 = t4 + t5;
        t11 = t5 + t6;
        t12 = t6 + t7;
        float z5 = (t10 - t12) * 0.382683433f;
        float z2 = 0.541196100f * t10 + z5;
        float z4 = 1.306562965f * t12 + z5;
        float z3 = t11 * 0.707106781f;
        float z11 = t7 + z3;
        float z13 = t7 - z3;
        p[5] = z13 + z2;
        p[3] = z13 - z2;
        p[1] = z11 + z4;
        p[7] = z11 - z4;
    }
    // Columns
    for (int c = 0; c < 8; ++c) {
        float* p = d + c;
        float t0 = p[0] + p[56], t7 = p[0] - p[56];
        float t1 = p[8] + p[48], t6 = p[8] - p[48];
        float t2 = p[16] + p[40], t5 = p[16] - p[40];
        float t3 = p[24] + p[32], t4 = p[24] - p[32];

        float t10 = t0 + t3, t13 = t0 - t3;
        float t11 = t1 + t2, t12 = t1 - t2;

        p[0]  = t10 + t11;
        p[32] = t10 - t11;
        float z1 = (t12 + t13) * 0.707106781f;
        p[16] = t13 + z1;
        p[48] = t13 - z1;

        t10 = t4 + t5;
        t11 = t5 + t6;
        t12 = t6 + t7;
        float z5 = (t10 - t12) * 0.382683433f;
        float z2 = 0.541196100f * t10 + z5;
        float z4 = 1.306562965f * t12 + z5;
        float z3 = t11 * 0.707106781f;
        float z11 = t7 + z3;
        float z13 = t7 - z3;
        p[40] = z13 + z2;
        p[24] = z13 - z2;
        p[8]  = z11 + z4;
        p[56] = z11 - z4;
    }
}

inline int bitCategory(int v) {
    unsigned int a = static_cast<unsigned int>(v < 0 ? -v : v);
    int bits = 0;
    while (a > 0) {
        ++bits;
        a >>= 1;
    }
    return bits;
}

} // namespace

StreamingJpegEncoder::StreamingJpegEncoder() {
    outBuf_.resize(kOutBufSize);
    initHuffmanTables();
}

StreamingJpegEncoder::~StreamingJpegEncoder() = default;

void StreamingJpegEncoder::initQuantTables(int quality) {
    int q = std::clamp(quality, 1, 100);
    int scale = (q < 50) ? (5000 / q) : (200 - q * 2);

    for (int i = 0; i < 64; ++i) {
        int qy = (static_cast<int>(kStdQuantY[i]) * scale + 50) / 100;
        int qc = (static_cast<int>(kStdQuantC[i]) * scale + 50) / 100;
        qTableY_[i] = static_cast<uint8_t>(std::clamp(qy, 1, 255));
        qTableC_[i] = static_cast<uint8_t>(std::clamp(qc, 1, 255));
    }

    for (int row = 0; row < 8; ++row) {
        for (int col = 0; col < 8; ++col) {
            int i = row * 8 + col;
            float denom = 8.0f * kAanScale[row] * kAanScale[col];
            aanScaleY_[i] = 1.0f / (denom * static_cast<float>(qTableY_[i]));
            aanScaleC_[i] = 1.0f / (denom * static_cast<float>(qTableC_[i]));
        }
    }
}

void StreamingJpegEncoder::buildHuffTable(const uint8_t* bits, const uint8_t* vals, HuffCode* table) {
    uint16_t code = 0;
    int valIdx = 0;
    for (int len = 1; len <= 16; ++len) {
        int count = bits[len - 1];
        for (int i = 0; i < count; ++i) {
            uint8_t sym = vals[valIdx++];
            table[sym].code = code;
            table[sym].bits = static_cast<uint8_t>(len);
            ++code;
        }
        code <<= 1;
    }
}

void StreamingJpegEncoder::initHuffmanTables() {
    for (auto& c : huffDcY_) c = HuffCode{};
    for (auto& c : huffAcY_) c = HuffCode{};
    for (auto& c : huffDcC_) c = HuffCode{};
    for (auto& c : huffAcC_) c = HuffCode{};
    buildHuffTable(kBitsDcY, kValsDcY, huffDcY_);
    buildHuffTable(kBitsAcY, kValsAcY, huffAcY_);
    buildHuffTable(kBitsDcC, kValsDcC, huffDcC_);
    buildHuffTable(kBitsAcC, kValsAcC, huffAcC_);
}

bool StreamingJpegEncoder::flushOutBuffer() {
    if (outPos_ == 0) return !ioError_;
    const uint8_t* ptr = outBuf_.data();
    size_t rem = outPos_;
    while (rem > 0) {
        ssize_t n = ::write(fd_, ptr, rem);
        if (n <= 0) {
            ioError_ = true;
            outPos_ = 0;
            return false;
        }
        ptr += n;
        rem -= static_cast<size_t>(n);
        totalBytesWritten_ += static_cast<size_t>(n);
    }
    outPos_ = 0;
    return true;
}

inline void StreamingJpegEncoder::emitByte(uint8_t b) {
    if (outPos_ >= kOutBufSize) {
        if (!flushOutBuffer()) return;
    }
    outBuf_[outPos_++] = b;
}

inline void StreamingJpegEncoder::emitByteStuffed(uint8_t b) {
    emitByte(b);
    if (b == 0xFF) emitByte(0x00);
}

inline void StreamingJpegEncoder::emitWord(uint16_t w) {
    emitByte(static_cast<uint8_t>((w >> 8) & 0xFF));
    emitByte(static_cast<uint8_t>(w & 0xFF));
}

inline void StreamingJpegEncoder::emitBits(uint32_t code, int numBits) {
    if (numBits <= 0 || numBits > 24) return;
    uint64_t mask = (1ULL << numBits) - 1ULL;
    bitBuf_ = (bitBuf_ << numBits) | (static_cast<uint64_t>(code) & mask);
    bitCount_ += numBits;
    while (bitCount_ >= 8) {
        bitCount_ -= 8;
        emitByteStuffed(static_cast<uint8_t>((bitBuf_ >> bitCount_) & 0xFF));
    }
    bitBuf_ &= (1ULL << bitCount_) - 1ULL;
}

void StreamingJpegEncoder::flushBits() {
    if (bitCount_ > 0) {
        emitBits((1U << (8 - bitCount_)) - 1U, 8 - bitCount_);
    }
    bitBuf_ = 0;
    bitCount_ = 0;
}

void StreamingJpegEncoder::writeHeaders() {
    // SOI
    emitWord(0xFFD8);

    // APP0 (JFIF 1.01)
    emitWord(0xFFE0);
    emitWord(16);
    emitByte('J'); emitByte('F'); emitByte('I'); emitByte('F'); emitByte(0);
    emitByte(1); emitByte(1); // version 1.1
    emitByte(0);              // no density units
    emitWord(1); emitWord(1); // 1x1 pixel aspect
    emitByte(0); emitByte(0); // no thumbnail

    // DQT (Y = table 0, C = table 1, emitted in ZigZag order)
    auto emitDqt = [&](uint8_t tableId, const uint8_t* qNat) {
        emitWord(0xFFDB);
        emitWord(67);
        emitByte(tableId);
        for (int i = 0; i < 64; ++i) emitByte(qNat[kZigZag[i]]);
    };
    emitDqt(0, qTableY_);
    emitDqt(1, qTableC_);

    // SOF0 (Baseline DCT, 8-bit, 3 components, 4:4:4 sampling 1x1)
    emitWord(0xFFC0);
    emitWord(17);
    emitByte(8);
    emitWord(static_cast<uint16_t>(height_));
    emitWord(static_cast<uint16_t>(width_));
    emitByte(3);
    emitByte(1); emitByte(0x11); emitByte(0); // Y : 1x1, Q0
    emitByte(2); emitByte(0x11); emitByte(1); // Cb: 1x1, Q1
    emitByte(3); emitByte(0x11); emitByte(1); // Cr: 1x1, Q1

    // DHT (DC0, AC0, DC1, AC1)
    auto emitDht = [&](uint8_t tcTh, const uint8_t* bits, const uint8_t* vals, int valCount) {
        emitWord(0xFFC4);
        emitWord(static_cast<uint16_t>(2 + 1 + 16 + valCount));
        emitByte(tcTh);
        for (int i = 0; i < 16; ++i) emitByte(bits[i]);
        for (int i = 0; i < valCount; ++i) emitByte(vals[i]);
    };
    emitDht(0x00, kBitsDcY, kValsDcY, 12);
    emitDht(0x10, kBitsAcY, kValsAcY, 162);
    emitDht(0x01, kBitsDcC, kValsDcC, 12);
    emitDht(0x11, kBitsAcC, kValsAcC, 162);

    // SOS (Start of Scan)
    emitWord(0xFFDA);
    emitWord(12);
    emitByte(3);
    emitByte(1); emitByte(0x00); // Y : DC0, AC0
    emitByte(2); emitByte(0x11); // Cb: DC1, AC1
    emitByte(3); emitByte(0x11); // Cr: DC1, AC1
    emitByte(0); emitByte(63); emitByte(0);
}

bool StreamingJpegEncoder::begin(int fd, int width, int height, int quality) {
    if (fd < 0 || width <= 0 || height <= 0 || width > 65535 || height > 65535) return false;
    fd_ = fd;
    width_ = width;
    height_ = height;
    rowsWritten_ = 0;
    active_ = true;
    ioError_ = false;
    prevDcY_ = 0;
    prevDcCb_ = 0;
    prevDcCr_ = 0;
    bitBuf_ = 0;
    bitCount_ = 0;
    outPos_ = 0;
    totalBytesWritten_ = 0;

    rowCarry_.resize(static_cast<size_t>(width) * 4 * 8);
    rowCarryCount_ = 0;

    int mcusX = (width + 7) / 8;
    bandBlocks_.resize(static_cast<size_t>(mcusX) * 3 * 64);

    initQuantTables(quality);
    writeHeaders();
    return !ioError_;
}

void StreamingJpegEncoder::encodeQuantBlock(
    const int16_t* qBlock,
    int& prevDc,
    const HuffCode* dcHuff,
    const HuffCode* acHuff) {
    // DC coefficient (baseline JPEG DC diff clamped to [-2047, 2047] -> cat <= 11)
    int dc = std::clamp<int>(qBlock[0], -2047, 2047);
    int diff = std::clamp(dc - prevDc, -2047, 2047);
    prevDc += diff;
    int cat = std::min(11, bitCategory(diff));
    emitBits(dcHuff[cat].code, dcHuff[cat].bits);
    if (cat > 0) {
        uint32_t mag = (diff > 0) ? static_cast<uint32_t>(diff) : static_cast<uint32_t>(diff + (1 << cat) - 1);
        emitBits(mag, cat);
    }

    // AC coefficients in ZigZag order (baseline JPEG AC clamped to [-1023, 1023] -> acCat <= 10)
    int lastNonZero = 63;
    while (lastNonZero > 0 && qBlock[lastNonZero] == 0) --lastNonZero;

    int zeroRun = 0;
    for (int i = 1; i <= lastNonZero; ++i) {
        int val = std::clamp<int>(qBlock[i], -1023, 1023);
        if (val == 0) {
            ++zeroRun;
            if (zeroRun == 16) {
                emitBits(acHuff[0xF0].code, acHuff[0xF0].bits); // ZRL
                zeroRun = 0;
            }
        } else {
            int acCat = std::min(10, bitCategory(val));
            uint8_t sym = static_cast<uint8_t>((zeroRun << 4) | acCat);
            emitBits(acHuff[sym].code, acHuff[sym].bits);
            uint32_t mag = (val > 0) ? static_cast<uint32_t>(val) : static_cast<uint32_t>(val + (1 << acCat) - 1);
            emitBits(mag, acCat);
            zeroRun = 0;
        }
    }
    if (lastNonZero < 63) {
        emitBits(acHuff[0x00].code, acHuff[0x00].bits); // EOB
    }
}

bool StreamingJpegEncoder::encodeBand8(const uint8_t* bandRgba, int validRows) {
    if (ioError_) return false;
    const int mcusX = (width_ + 7) / 8;
    const size_t rowBytes = static_cast<size_t>(width_) * 4;

    auto processMcuRange = [&](int mcuStart, int mcuEnd) {
        float yBlk[64], cbBlk[64], crBlk[64];
        for (int mx = mcuStart; mx < mcuEnd; ++mx) {
            const int xBase = mx * 8;
            for (int dy = 0; dy < 8; ++dy) {
                int sy = std::min(dy, validRows - 1);
                const uint8_t* rowPtr = bandRgba + static_cast<size_t>(sy) * rowBytes;
                for (int dx = 0; dx < 8; ++dx) {
                    int sx = std::min(xBase + dx, width_ - 1);
                    const uint8_t* px = rowPtr + static_cast<size_t>(sx) * 4;
                    float r = static_cast<float>(px[0]);
                    float g = static_cast<float>(px[1]);
                    float b = static_cast<float>(px[2]);
                    int k = dy * 8 + dx;
                    yBlk[k]  =  0.2990f * r + 0.5870f * g + 0.1140f * b - 128.0f;
                    cbBlk[k] = -0.168736f * r - 0.331264f * g + 0.5000f * b;
                    crBlk[k] =  0.5000f * r - 0.418688f * g - 0.081312f * b;
                }
            }

            fdctAan8x8(yBlk);
            fdctAan8x8(cbBlk);
            fdctAan8x8(crBlk);

            int16_t* dst = bandBlocks_.data() + static_cast<size_t>(mx) * 3 * 64;
            int16_t* qY  = dst;
            int16_t* qCb = dst + 64;
            int16_t* qCr = dst + 128;

            for (int zi = 0; zi < 64; ++zi) {
                int nat = kZigZag[zi];
                qY[zi]  = static_cast<int16_t>(std::lrintf(yBlk[nat]  * aanScaleY_[nat]));
                qCb[zi] = static_cast<int16_t>(std::lrintf(cbBlk[nat] * aanScaleC_[nat]));
                qCr[zi] = static_cast<int16_t>(std::lrintf(crBlk[nat] * aanScaleC_[nat]));
            }
        }
    };

    // Parallelize RGB->YCbCr + AAN FDCT + quantization across 4 cores for large strips (>= 128 MCUs wide)
    if (mcusX >= 128) {
        constexpr int kThreads = 4;
        std::thread workers[kThreads - 1];
        int chunk = (mcusX + kThreads - 1) / kThreads;
        for (int t = 0; t < kThreads - 1; ++t) {
            int s = t * chunk;
            int e = std::min(mcusX, s + chunk);
            workers[t] = std::thread(processMcuRange, s, e);
        }
        processMcuRange((kThreads - 1) * chunk, mcusX);
        for (int t = 0; t < kThreads - 1; ++t) {
            if (workers[t].joinable()) workers[t].join();
        }
    } else {
        processMcuRange(0, mcusX);
    }

    // Sequential Huffman bit-packing across all MCUs in the 8-row band
    for (int mx = 0; mx < mcusX; ++mx) {
        const int16_t* src = bandBlocks_.data() + static_cast<size_t>(mx) * 3 * 64;
        encodeQuantBlock(src,       prevDcY_,  huffDcY_, huffAcY_);
        encodeQuantBlock(src + 64,  prevDcCb_, huffDcC_, huffAcC_);
        encodeQuantBlock(src + 128, prevDcCr_, huffDcC_, huffAcC_);
    }

    return !ioError_;
}

bool StreamingJpegEncoder::writeRgbaStrip(const uint8_t* rgbaPixels, int numRows) {
    if (!active_ || ioError_ || !rgbaPixels || numRows <= 0) return false;
    const size_t rowBytes = static_cast<size_t>(width_) * 4;
    int offset = 0;

    // Clamp excess rows if caller accidentally passes more than remaining height
    int remaining = height_ - rowsWritten_;
    if (remaining <= 0) return true;
    if (numRows > remaining) numRows = remaining;

    while (offset < numRows) {
        if (rowCarryCount_ > 0) {
            int take = std::min(8 - rowCarryCount_, numRows - offset);
            std::memcpy(
                rowCarry_.data() + static_cast<size_t>(rowCarryCount_) * rowBytes,
                rgbaPixels + static_cast<size_t>(offset) * rowBytes,
                static_cast<size_t>(take) * rowBytes);
            rowCarryCount_ += take;
            offset += take;
            rowsWritten_ += take;
            if (rowCarryCount_ == 8) {
                if (!encodeBand8(rowCarry_.data(), 8)) return false;
                rowCarryCount_ = 0;
            }
        } else if (numRows - offset >= 8) {
            if (!encodeBand8(rgbaPixels + static_cast<size_t>(offset) * rowBytes, 8)) return false;
            offset += 8;
            rowsWritten_ += 8;
        } else {
            int take = numRows - offset;
            std::memcpy(rowCarry_.data(), rgbaPixels + static_cast<size_t>(offset) * rowBytes,
                        static_cast<size_t>(take) * rowBytes);
            rowCarryCount_ = take;
            offset += take;
            rowsWritten_ += take;
        }
    }
    return !ioError_;
}

bool StreamingJpegEncoder::finish() {
    if (!active_) return false;
    active_ = false;
    if (rowCarryCount_ > 0) {
        if (!encodeBand8(rowCarry_.data(), rowCarryCount_)) return false;
        rowCarryCount_ = 0;
    }
    flushBits();
    emitWord(0xFFD9); // EOI
    return flushOutBuffer();
}

} // namespace lumapro
