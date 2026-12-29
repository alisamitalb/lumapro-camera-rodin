#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

namespace lumapro {

/**
 * Zero-Java-Heap Streaming Baseline 4:4:4 JPEG Encoder (ITU-T T.81 JFIF, AAN FDCT + Annex K Huffman).
 * Streams RGBA8 strips (any height, ideally multiples of 8) directly to an open POSIX file descriptor
 * using < 2 MB total native RAM even at 50.3 MP (6144x8192).
 */
class StreamingJpegEncoder {
public:
    StreamingJpegEncoder();
    ~StreamingJpegEncoder();

    StreamingJpegEncoder(const StreamingJpegEncoder&) = delete;
    StreamingJpegEncoder& operator=(const StreamingJpegEncoder&) = delete;

    /**
     * Begins streaming a JPEG of size (width x height) at given quality [1..100] directly to `fd`.
     * Does NOT take ownership of `fd` (caller closes `fd`).
     */
    bool begin(int fd, int width, int height, int quality = 98);

    /**
     * Appends `numRows` tightly-packed RGBA8 rows (`width * 4` bytes per row) in top-to-bottom order.
     */
    bool writeRgbaStrip(const uint8_t* rgbaPixels, int numRows);

    /**
     * Flushes any partial 8-row band (edge-clamping bottom rows), flushes Huffman bits, and writes EOI.
     */
    bool finish();

    size_t bytesWritten() const { return totalBytesWritten_; }

private:
    struct HuffCode {
        uint16_t code = 0;
        uint8_t bits = 0;
    };

    void initQuantTables(int quality);
    void initHuffmanTables();
    static void buildHuffTable(const uint8_t* bits, const uint8_t* vals, HuffCode* table);

    bool flushOutBuffer();
    inline void emitByte(uint8_t b);
    inline void emitByteStuffed(uint8_t b);
    inline void emitWord(uint16_t w);
    inline void emitBits(uint32_t code, int numBits);
    void flushBits();

    void writeHeaders();
    bool encodeBand8(const uint8_t* bandRgba, int validRows);
    void encodeQuantBlock(const int16_t* qBlock, int& prevDc, const HuffCode* dcHuff, const HuffCode* acHuff);

    int fd_ = -1;
    int width_ = 0;
    int height_ = 0;
    int rowsWritten_ = 0;
    bool active_ = false;
    bool ioError_ = false;

    uint8_t qTableY_[64] = {};
    uint8_t qTableC_[64] = {};
    float aanScaleY_[64] = {};
    float aanScaleC_[64] = {};

    HuffCode huffDcY_[16] = {};
    HuffCode huffAcY_[256] = {};
    HuffCode huffDcC_[16] = {};
    HuffCode huffAcC_[256] = {};

    int prevDcY_ = 0;
    int prevDcCb_ = 0;
    int prevDcCr_ = 0;

    uint64_t bitBuf_ = 0;
    int bitCount_ = 0;

    std::vector<uint8_t> outBuf_;
    size_t outPos_ = 0;
    size_t totalBytesWritten_ = 0;

    std::vector<uint8_t> rowCarry_;
    int rowCarryCount_ = 0;

    // Reusable 8-row quantized block scratchpad for 4-thread parallel FDCT
    std::vector<int16_t> bandBlocks_;
};

} // namespace lumapro
