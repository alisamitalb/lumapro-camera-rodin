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

inline void StreamingJpegEncoder::emitBytes(const uint8_t* data, size_t len) {
    for (size_t i = 0; i < len; ++i) emitByte(data[i]);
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

namespace {

inline void putLe16(std::vector<uint8_t>& buf, uint16_t v) {
    buf.push_back(static_cast<uint8_t>(v & 0xFF));
    buf.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
}

inline void putLe32(std::vector<uint8_t>& buf, uint32_t v) {
    buf.push_back(static_cast<uint8_t>(v & 0xFF));
    buf.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
    buf.push_back(static_cast<uint8_t>((v >> 16) & 0xFF));
    buf.push_back(static_cast<uint8_t>((v >> 24) & 0xFF));
}

inline void putBe16(std::vector<uint8_t>& buf, uint16_t v) {
    buf.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
    buf.push_back(static_cast<uint8_t>(v & 0xFF));
}

inline void putBe32(std::vector<uint8_t>& buf, uint32_t v) {
    buf.push_back(static_cast<uint8_t>((v >> 24) & 0xFF));
    buf.push_back(static_cast<uint8_t>((v >> 16) & 0xFF));
    buf.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
    buf.push_back(static_cast<uint8_t>(v & 0xFF));
}

inline void patchBe32(uint8_t* dst, uint32_t v) {
    dst[0] = static_cast<uint8_t>((v >> 24) & 0xFF);
    dst[1] = static_cast<uint8_t>((v >> 16) & 0xFF);
    dst[2] = static_cast<uint8_t>((v >> 8) & 0xFF);
    dst[3] = static_cast<uint8_t>(v & 0xFF);
}

bool pwriteAll(int fd, off_t offset, const uint8_t* data, size_t len) {
    size_t done = 0;
    while (done < len) {
        ssize_t n = ::pwrite(fd, data + done, len - done, offset + static_cast<off_t>(done));
        if (n <= 0) return false;
        done += static_cast<size_t>(n);
    }
    return true;
}

bool writeAll(int fd, const uint8_t* data, size_t len) {
    size_t done = 0;
    while (done < len) {
        ssize_t n = ::write(fd, data + done, len - done);
        if (n <= 0) return false;
        done += static_cast<size_t>(n);
    }
    return true;
}

} // namespace

void StreamingJpegEncoder::writeExifApp1(const JpegExifInfo& exif) {
    // Compact Little-Endian TIFF Exif APP1 written inline (avoids 150-300ms full-file ExifInterface rewrite
    // and guarantees appended Ultra HDR Gainmap & MPF markers after EOI are NEVER truncated!)
    std::vector<uint8_t> tiff;
    tiff.reserve(512);

    // TIFF Header: "II", 42, offset to IFD0 = 8
    tiff.push_back('I'); tiff.push_back('I');
    putLe16(tiff, 42);
    putLe32(tiff, 8);

    std::string makeStr = exif.make.empty() ? "Xiaomi" : exif.make;
    std::string modelStr = exif.model.empty() ? "POCO X7 Pro" : exif.model;
    std::string swStr = exif.software.empty() ? "LumaPro v15.0.0-alpha2" : exif.software;
    std::string dtStr = (exif.dateTime.size() >= 19) ? exif.dateTime.substr(0, 19) : "2026:12:29 12:00:00";

    // IFD0: 6 entries (Make, Model, Orientation, Software, DateTime, ExifIFDPointer)
    constexpr uint16_t kIfd0Count = 6;
    const uint32_t ifd0Offset = 8;
    const uint32_t ifd0Size = 2 + kIfd0Count * 12 + 4;
    const uint32_t ifd0DataStart = ifd0Offset + ifd0Size;

    auto padEven = [](size_t n) -> size_t { return (n + 1) & ~static_cast<size_t>(1); };
    const uint32_t makeOff  = ifd0DataStart;
    const uint32_t modelOff = makeOff  + static_cast<uint32_t>(padEven(makeStr.size() + 1));
    const uint32_t swOff    = modelOff + static_cast<uint32_t>(padEven(modelStr.size() + 1));
    const uint32_t dtOff    = swOff    + static_cast<uint32_t>(padEven(swStr.size() + 1));
    const uint32_t exifIfdOff = dtOff  + static_cast<uint32_t>(padEven(dtStr.size() + 1));

    // Exif SubIFD: 6 entries (ExposureTime, FNumber, ISOSpeedRatings, DateTimeOriginal, FocalLength, ColorSpace)
    constexpr uint16_t kExifCount = 6;
    const uint32_t exifIfdSize = 2 + kExifCount * 12 + 4;
    const uint32_t expRatOff   = exifIfdOff + exifIfdSize;
    const uint32_t fnRatOff    = expRatOff + 8;
    const uint32_t flRatOff    = fnRatOff + 8;

    auto putIfdEntry = [&](uint16_t tag, uint16_t type, uint32_t count, uint32_t valOrOff) {
        putLe16(tiff, tag);
        putLe16(tiff, type);
        putLe32(tiff, count);
        putLe32(tiff, valOrOff);
    };

    // Write IFD0
    putLe16(tiff, kIfd0Count);
    putIfdEntry(0x010F, 2, static_cast<uint32_t>(makeStr.size() + 1), makeOff);
    putIfdEntry(0x0110, 2, static_cast<uint32_t>(modelStr.size() + 1), modelOff);
    putIfdEntry(0x0112, 3, 1, 1); // Orientation = 1 (Normal)
    putIfdEntry(0x0131, 2, static_cast<uint32_t>(swStr.size() + 1), swOff);
    putIfdEntry(0x0132, 2, static_cast<uint32_t>(dtStr.size() + 1), dtOff);
    putIfdEntry(0x8769, 4, 1, exifIfdOff);
    putLe32(tiff, 0); // next IFD = 0

    auto appendAsciiPadded = [&](const std::string& s) {
        for (char ch : s) tiff.push_back(static_cast<uint8_t>(ch));
        tiff.push_back(0);
        if ((s.size() + 1) & 1) tiff.push_back(0);
    };
    appendAsciiPadded(makeStr);
    appendAsciiPadded(modelStr);
    appendAsciiPadded(swStr);
    appendAsciiPadded(dtStr);

    // Write Exif SubIFD
    putLe16(tiff, kExifCount);
    putIfdEntry(0x829A, 5, 1, expRatOff); // ExposureTime RATIONAL
    putIfdEntry(0x829D, 5, 1, fnRatOff);  // FNumber RATIONAL
    putIfdEntry(0x8827, 3, 1, static_cast<uint32_t>(std::clamp(exif.iso, 1, 65535))); // ISOSpeedRatings
    putIfdEntry(0x9003, 2, static_cast<uint32_t>(dtStr.size() + 1), dtOff); // DateTimeOriginal
    putIfdEntry(0x920A, 5, 1, flRatOff);  // FocalLength RATIONAL
    putIfdEntry(0xA001, 3, 1, 1);         // ColorSpace = sRGB
    putLe32(tiff, 0);

    // Rationals: ExposureTime (ns / 1e9 -> us / 1e6), FNumber (f * 100 / 100), FocalLength (mm * 100 / 100)
    uint32_t expUs = static_cast<uint32_t>(std::clamp<int64_t>(exif.exposureNs / 1000LL, 1LL, 30000000LL));
    putLe32(tiff, expUs);
    putLe32(tiff, 1000000U);

    uint32_t fnNum = static_cast<uint32_t>(std::clamp<int>(static_cast<int>(std::lrintf(exif.aperture * 100.0f)), 50, 3200));
    putLe32(tiff, fnNum);
    putLe32(tiff, 100U);

    uint32_t flNum = static_cast<uint32_t>(std::clamp<int>(static_cast<int>(std::lrintf(exif.focalLengthMm * 100.0f)), 50, 100000));
    putLe32(tiff, flNum);
    putLe32(tiff, 100U);

    // Emit APP1 Exif segment
    const uint16_t segLen = static_cast<uint16_t>(2 + 6 + tiff.size());
    emitWord(0xFFE1);
    emitWord(segLen);
    static constexpr uint8_t kExifHdr[6] = {'E', 'x', 'i', 'f', 0, 0};
    emitBytes(kExifHdr, 6);
    emitBytes(tiff.data(), tiff.size());
}

void StreamingJpegEncoder::writeUltraHdrPrimaryAppMarkers() {
    // 1. Primary APP1 XMP declaring Google GContainer + hdrgm v1.0 with fixed-width 10-char Item:Length placeholder
    static const char kXmpHeader[] = "http://ns.adobe.com/xap/1.0/"; // + NUL = 29 bytes
    const std::string xmpPrefix =
        "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\" x:xmptk=\"LumaPro UltraHDR\">"
        "<rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">"
        "<rdf:Description rdf:about=\"\" "
        "xmlns:hdrgm=\"http://ns.adobe.com/hdr-gain-map/1.0/\" "
        "xmlns:Container=\"http://ns.google.com/photos/1.0/container/\" "
        "xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\" "
        "hdrgm:Version=\"1.0\">"
        "<Container:Directory><rdf:Seq>"
        "<rdf:li rdf:parseType=\"Resource\"><Container:Item "
        "Item:Semantic=\"Primary\" Item:Mime=\"image/jpeg\"/></rdf:li>"
        "<rdf:li rdf:parseType=\"Resource\"><Container:Item "
        "Item:Semantic=\"GainMap\" Item:Mime=\"image/jpeg\" ";
    const std::string xmpLenPlaceholder = "Item:Length=\"0\"           "; // 26 bytes fixed width
    const std::string xmpSuffix =
        "/></rdf:li></rdf:Seq></Container:Directory>"
        "</rdf:Description></rdf:RDF></x:xmpmeta>";

    const size_t xmpBodyLen = xmpPrefix.size() + xmpLenPlaceholder.size() + xmpSuffix.size();
    emitWord(0xFFE1);
    emitWord(static_cast<uint16_t>(2 + 29 + xmpBodyLen));
    emitBytes(reinterpret_cast<const uint8_t*>(kXmpHeader), 29);
    emitBytes(reinterpret_cast<const uint8_t*>(xmpPrefix.data()), xmpPrefix.size());
    xmpLengthPatchPos_ = currentStreamPos();
    emitBytes(reinterpret_cast<const uint8_t*>(xmpLenPlaceholder.data()), xmpLenPlaceholder.size());
    emitBytes(reinterpret_cast<const uint8_t*>(xmpSuffix.data()), xmpSuffix.size());

    // 2. Primary APP2 ISO/TS 21496-1 version marker (4 zero bytes = version 0)
    static const char kIsoUrn[] = "urn:iso:std:iso:ts:21496:-1"; // + NUL = 28 bytes
    emitWord(0xFFE2);
    emitWord(static_cast<uint16_t>(2 + 28 + 4));
    emitBytes(reinterpret_cast<const uint8_t*>(kIsoUrn), 28);
    emitWord(0x0000);
    emitWord(0x0000);

    // 3. Primary APP2 MPF (CIPA DC-007 Multi-Picture Format) directory with 2 images (Primary + GainMap)
    std::vector<uint8_t> mpf;
    mpf.reserve(96);
    // Big-Endian TIFF header: "MM", 0x002A, offset to MP Index IFD = 8
    mpf.push_back('M'); mpf.push_back('M');
    putBe16(mpf, 0x002A);
    putBe32(mpf, 8);
    // MP Index IFD: 3 entries (MPFVersion=0xB000, NumberOfImages=0xB001, MPEntry=0xB002)
    putBe16(mpf, 3);
    // Entry 1: MPFVersion = "0100"
    putBe16(mpf, 0xB000); putBe16(mpf, 7); putBe32(mpf, 4);
    mpf.push_back('0'); mpf.push_back('1'); mpf.push_back('0'); mpf.push_back('0');
    // Entry 2: NumberOfImages = 2
    putBe16(mpf, 0xB001); putBe16(mpf, 4); putBe32(mpf, 1); putBe32(mpf, 2);
    // Entry 3: MPEntry (32 bytes starting right after nextIFD = 8 + 2 + 36 + 4 = 50)
    putBe16(mpf, 0xB002); putBe16(mpf, 7); putBe32(mpf, 32); putBe32(mpf, 50);
    // Next IFD offset = 0
    putBe32(mpf, 0);
    // 2 x 16-byte MP Entries (placeholders patched in finishWithUltraHdrGainmap)
    const size_t entriesRelOff = mpf.size();
    for (int i = 0; i < 32; ++i) mpf.push_back(0);

    emitWord(0xFFE2);
    emitWord(static_cast<uint16_t>(2 + 4 + mpf.size()));
    static constexpr uint8_t kMpfSig[4] = {'M', 'P', 'F', 0};
    emitBytes(kMpfSig, 4);
    mpfTiffStartPos_ = currentStreamPos();
    mpfEntriesPatchPos_ = mpfTiffStartPos_ + entriesRelOff;
    emitBytes(mpf.data(), mpf.size());
    ultraHdrReserved_ = true;
}

void StreamingJpegEncoder::writeHeaders(const JpegExifInfo* exif, bool enableUltraHdr) {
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

    if (exif != nullptr) {
        writeExifApp1(*exif);
    }
    if (enableUltraHdr) {
        writeUltraHdrPrimaryAppMarkers();
    }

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

bool StreamingJpegEncoder::begin(
    int fd,
    int width,
    int height,
    int quality,
    const JpegExifInfo* exif,
    bool enableUltraHdr,
    float ultraHdrMaxStops) {
    if (fd < 0 || width <= 0 || height <= 0 || width > 65535 || height > 65535) return false;
    fd_ = fd;
    width_ = width;
    height_ = height;
    rowsWritten_ = 0;
    active_ = true;
    ioError_ = false;
    ultraHdrReserved_ = false;
    wroteUltraHdr_ = false;
    ultraHdrMaxStops_ = std::clamp(ultraHdrMaxStops, 0.5f, 4.0f);
    xmpLengthPatchPos_ = 0;
    mpfTiffStartPos_ = 0;
    mpfEntriesPatchPos_ = 0;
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
    writeHeaders(exif, enableUltraHdr);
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

std::vector<uint8_t> StreamingJpegEncoder::encodeGrayscaleGainmapJpeg(
    const uint8_t* gainmapY, int gmW, int gmH, float maxBoostStops, int quality) {
    std::vector<uint8_t> out;
    if (!gainmapY || gmW <= 0 || gmH <= 0 || gmW > 65535 || gmH > 65535) return out;
    out.reserve(static_cast<size_t>(gmW) * gmH / 4 + 2048);

    auto pushU8 = [&](uint8_t b) { out.push_back(b); };
    auto pushU16 = [&](uint16_t w) {
        out.push_back(static_cast<uint8_t>((w >> 8) & 0xFF));
        out.push_back(static_cast<uint8_t>(w & 0xFF));
    };
    auto pushBytes = [&](const uint8_t* p, size_t n) {
        out.insert(out.end(), p, p + n);
    };

    // Quant table & Huffman tables (Y only)
    int q = std::clamp(quality, 1, 100);
    int scale = (q < 50) ? (5000 / q) : (200 - q * 2);
    uint8_t qY[64];
    float aanY[64];
    for (int i = 0; i < 64; ++i) {
        qY[i] = static_cast<uint8_t>(std::clamp((static_cast<int>(kStdQuantY[i]) * scale + 50) / 100, 1, 255));
    }
    for (int r = 0; r < 8; ++r) {
        for (int c = 0; c < 8; ++c) {
            int i = r * 8 + c;
            aanY[i] = 1.0f / (8.0f * kAanScale[r] * kAanScale[c] * static_cast<float>(qY[i]));
        }
    }
    HuffCode dcY[16] {};
    HuffCode acY[256] {};
    buildHuffTable(kBitsDcY, kValsDcY, dcY);
    buildHuffTable(kBitsAcY, kValsAcY, acY);

    // SOI
    pushU16(0xFFD8);

    // APP1 Gainmap XMP (Google Gain Map Format v1.0 / hdrgm)
    char xmpBuf[640];
    int xmpLen = std::snprintf(
        xmpBuf, sizeof(xmpBuf),
        "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\" x:xmptk=\"LumaPro UltraHDR\">"
        "<rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">"
        "<rdf:Description rdf:about=\"\" xmlns:hdrgm=\"http://ns.adobe.com/hdr-gain-map/1.0/\" "
        "hdrgm:Version=\"1.0\" "
        "hdrgm:GainMapMin=\"0.0\" hdrgm:GainMapMax=\"%.3f\" "
        "hdrgm:Gamma=\"1.0\" "
        "hdrgm:OffsetSDR=\"0.015625\" hdrgm:OffsetHDR=\"0.015625\" "
        "hdrgm:HDRCapacityMin=\"0.0\" hdrgm:HDRCapacityMax=\"%.3f\" "
        "hdrgm:BaseRenditionIsHDR=\"False\"/>"
        "</rdf:RDF></x:xmpmeta>",
        maxBoostStops, maxBoostStops);
    if (xmpLen > 0) {
        static const char kXmpHdr[] = "http://ns.adobe.com/xap/1.0/"; // 29 bytes incl NUL
        pushU16(0xFFE1);
        pushU16(static_cast<uint16_t>(2 + 29 + xmpLen));
        pushBytes(reinterpret_cast<const uint8_t*>(kXmpHdr), 29);
        pushBytes(reinterpret_cast<const uint8_t*>(xmpBuf), static_cast<size_t>(xmpLen));
    }

    // APP2 ISO/TS 21496-1 Gain Map binary metadata (Big-Endian, single-channel, base=SDR)
    {
        static const char kIsoUrn[] = "urn:iso:std:iso:ts:21496:-1"; // 28 bytes incl NUL
        std::vector<uint8_t> iso;
        iso.reserve(64);
        putBe16(iso, 0);          // minimum_version = 0
        putBe16(iso, 0);          // writer_version = 0
        iso.push_back(0x00);      // flags: is_multichannel=0, use_base_colour_space=0 (SDR base)
        uint32_t maxMilli = static_cast<uint32_t>(std::lrintf(maxBoostStops * 1000.0f));
        // base_hdr_headroom = 0/1
        putBe32(iso, 0); putBe32(iso, 1);
        // alternate_hdr_headroom = maxBoostStops
        putBe32(iso, maxMilli); putBe32(iso, 1000);
        // channel 0: gain_map_min = 0/1
        putBe32(iso, 0); putBe32(iso, 1);
        // channel 0: gain_map_max = maxBoostStops
        putBe32(iso, maxMilli); putBe32(iso, 1000);
        // channel 0: gamma = 1/1
        putBe32(iso, 1); putBe32(iso, 1);
        // channel 0: base_offset = 1/64 (0.015625)
        putBe32(iso, 1); putBe32(iso, 64);
        // channel 0: alternate_offset = 1/64 (0.015625)
        putBe32(iso, 1); putBe32(iso, 64);

        pushU16(0xFFE2);
        pushU16(static_cast<uint16_t>(2 + 28 + iso.size()));
        pushBytes(reinterpret_cast<const uint8_t*>(kIsoUrn), 28);
        pushBytes(iso.data(), iso.size());
    }

    // DQT (Y only, table 0)
    pushU16(0xFFDB);
    pushU16(67);
    pushU8(0);
    for (int i = 0; i < 64; ++i) pushU8(qY[kZigZag[i]]);

    // SOF0 (1-component grayscale baseline DCT)
    pushU16(0xFFC0);
    pushU16(11);
    pushU8(8);
    pushU16(static_cast<uint16_t>(gmH));
    pushU16(static_cast<uint16_t>(gmW));
    pushU8(1);
    pushU8(1); pushU8(0x11); pushU8(0);

    // DHT (DC0, AC0)
    pushU16(0xFFC4);
    pushU16(static_cast<uint16_t>(2 + 1 + 16 + 12));
    pushU8(0x00);
    pushBytes(kBitsDcY, 16);
    pushBytes(kValsDcY, 12);

    pushU16(0xFFC4);
    pushU16(static_cast<uint16_t>(2 + 1 + 16 + 162));
    pushU8(0x10);
    pushBytes(kBitsAcY, 16);
    pushBytes(kValsAcY, 162);

    // SOS (1 component)
    pushU16(0xFFDA);
    pushU16(8);
    pushU8(1);
    pushU8(1); pushU8(0x00);
    pushU8(0); pushU8(63); pushU8(0);

    uint64_t bBuf = 0;
    int bCnt = 0;
    auto pushBits = [&](uint32_t code, int numBits) {
        if (numBits <= 0 || numBits > 24) return;
        uint64_t mask = (1ULL << numBits) - 1ULL;
        bBuf = (bBuf << numBits) | (static_cast<uint64_t>(code) & mask);
        bCnt += numBits;
        while (bCnt >= 8) {
            bCnt -= 8;
            uint8_t byteVal = static_cast<uint8_t>((bBuf >> bCnt) & 0xFF);
            out.push_back(byteVal);
            if (byteVal == 0xFF) out.push_back(0x00);
        }
        bBuf &= (1ULL << bCnt) - 1ULL;
    };

    int prevDc = 0;
    const int mcusX = (gmW + 7) / 8;
    const int mcusY = (gmH + 7) / 8;
    float blk[64];
    int16_t qBlk[64];

    for (int my = 0; my < mcusY; ++my) {
        for (int mx = 0; mx < mcusX; ++mx) {
            for (int dy = 0; dy < 8; ++dy) {
                int sy = std::min(my * 8 + dy, gmH - 1);
                const uint8_t* row = gainmapY + static_cast<size_t>(sy) * gmW;
                for (int dx = 0; dx < 8; ++dx) {
                    int sx = std::min(mx * 8 + dx, gmW - 1);
                    blk[dy * 8 + dx] = static_cast<float>(row[sx]) - 128.0f;
                }
            }
            fdctAan8x8(blk);
            for (int zi = 0; zi < 64; ++zi) {
                int nat = kZigZag[zi];
                qBlk[zi] = static_cast<int16_t>(std::lrintf(blk[nat] * aanY[nat]));
            }

            int dc = std::clamp<int>(qBlk[0], -2047, 2047);
            int diff = std::clamp(dc - prevDc, -2047, 2047);
            prevDc += diff;
            int cat = std::min(11, bitCategory(diff));
            pushBits(dcY[cat].code, dcY[cat].bits);
            if (cat > 0) {
                uint32_t mag = (diff > 0) ? static_cast<uint32_t>(diff) : static_cast<uint32_t>(diff + (1 << cat) - 1);
                pushBits(mag, cat);
            }
            int lastNz = 63;
            while (lastNz > 0 && qBlk[lastNz] == 0) --lastNz;
            int zr = 0;
            for (int i = 1; i <= lastNz; ++i) {
                int val = std::clamp<int>(qBlk[i], -1023, 1023);
                if (val == 0) {
                    ++zr;
                    if (zr == 16) { pushBits(acY[0xF0].code, acY[0xF0].bits); zr = 0; }
                } else {
                    int acCat = std::min(10, bitCategory(val));
                    uint8_t sym = static_cast<uint8_t>((zr << 4) | acCat);
                    pushBits(acY[sym].code, acY[sym].bits);
                    uint32_t mag = (val > 0) ? static_cast<uint32_t>(val) : static_cast<uint32_t>(val + (1 << acCat) - 1);
                    pushBits(mag, acCat);
                    zr = 0;
                }
            }
            if (lastNz < 63) pushBits(acY[0x00].code, acY[0x00].bits);
        }
    }

    if (bCnt > 0) pushBits((1U << (8 - bCnt)) - 1U, 8 - bCnt);
    pushU16(0xFFD9); // EOI
    return out;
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

bool StreamingJpegEncoder::finishWithUltraHdrGainmap(const uint8_t* gainmapY, int gmWidth, int gmHeight) {
    if (!finish()) return false;
    if (!ultraHdrReserved_ || !gainmapY || gmWidth <= 0 || gmHeight <= 0) {
        return true;
    }

    const size_t primarySize = totalBytesWritten_;
    std::vector<uint8_t> gmJpeg = encodeGrayscaleGainmapJpeg(gainmapY, gmWidth, gmHeight, ultraHdrMaxStops_, 88);
    if (gmJpeg.empty()) return true;

    // 1. Patch exact Item:Length="<digits>" + trailing XML whitespace inside Primary APP1 XMP (26 bytes)
    char lenAttr[32];
    int nChars = std::snprintf(lenAttr, sizeof(lenAttr), "Item:Length=\"%zu\"", gmJpeg.size());
    if (nChars < 0 || nChars > 26) return false;
    for (int i = nChars; i < 26; ++i) lenAttr[i] = ' ';
    if (!pwriteAll(fd_, static_cast<off_t>(xmpLengthPatchPos_),
                   reinterpret_cast<const uint8_t*>(lenAttr), 26)) {
        return false;
    }

    // 2. Patch Primary & GainMap MPF entries (offsets are relative to MPF TIFF 'M','M' header!)
    uint8_t entries[32] {};
    // Entry 0 (Primary): attr = 0x030000, size = primarySize, offset = 0
    patchBe32(entries + 0,  0x030000U);
    patchBe32(entries + 4,  static_cast<uint32_t>(primarySize));
    patchBe32(entries + 8,  0U);
    patchBe32(entries + 12, 0U);
    // Entry 1 (GainMap): attr = 0x000000, size = gmJpeg.size(), offset = primarySize - mpfTiffStartPos_
    uint32_t relOffset = (primarySize > mpfTiffStartPos_)
        ? static_cast<uint32_t>(primarySize - mpfTiffStartPos_)
        : 0U;
    patchBe32(entries + 16, 0x000000U);
    patchBe32(entries + 20, static_cast<uint32_t>(gmJpeg.size()));
    patchBe32(entries + 24, relOffset);
    patchBe32(entries + 28, 0U);
    if (!pwriteAll(fd_, static_cast<off_t>(mpfEntriesPatchPos_), entries, 32)) {
        return false;
    }

    // 3. Append secondary Gainmap JPEG immediately after Primary EOI!
    if (!writeAll(fd_, gmJpeg.data(), gmJpeg.size())) {
        return false;
    }
    totalBytesWritten_ += gmJpeg.size();
    wroteUltraHdr_ = true;
    return true;
}

} // namespace lumapro
