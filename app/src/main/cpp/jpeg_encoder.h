#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

namespace lumapro {

struct JpegExifInfo {
    int iso = 100;
    int64_t exposureNs = 16000000;
    float aperture = 1.5f;
    float focalLengthMm = 4.94f;
    std::string make = "Xiaomi";
    std::string model = "POCO X7 Pro";
    std::string software = "LumaPro v15.0.0-alpha2";
    std::string dateTime = "2026:12:29 12:00:00";
};

/**
 * Zero-Java-Heap Streaming Baseline 4:4:4 JPEG Encoder (ITU-T T.81 JFIF, AAN FDCT + Annex K Huffman)
 * with inline APP1 Exif and native ISO 21496-1 + hdrgm XMP + MPF Ultra HDR (JPEG_R) Gain Map support.
 * Streams RGBA8 strips directly to an open POSIX fd using < 2 MB total native RAM even at 50.3 MP.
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
    bool begin(
        int fd,
        int width,
        int height,
        int quality = 98,
        const JpegExifInfo* exif = nullptr,
        bool enableUltraHdr = false,
        float ultraHdrMaxStops = 2.5f);

    /**
     * Appends `numRows` tightly-packed RGBA8 rows (`width * 4` bytes per row) in top-to-bottom order.
     */
    bool writeRgbaStrip(const uint8_t* rgbaPixels, int numRows);

    /**
     * Flushes any partial 8-row band, flushes Huffman bits, and writes EOI (standard SDR finish).
     */
    bool finish();

    /**
     * Finishes Primary SDR JPEG, compresses the single-channel grayscale Ultra HDR Gainmap into an
     * ISO 21496-1 + hdrgm XMP secondary JPEG, patches Primary XMP Item:Length & MPF directory offsets
     * in-place via pwrite(), and appends the Gainmap JPEG right after Primary EOI!
     */
    bool finishWithUltraHdrGainmap(const uint8_t* gainmapY, int gmWidth, int gmHeight);

    size_t bytesWritten() const { return totalBytesWritten_; }
    bool wroteUltraHdr() const { return wroteUltraHdr_; }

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
    inline void emitBytes(const uint8_t* data, size_t len);
    inline void emitBits(uint32_t code, int numBits);
    void flushBits();
    size_t currentStreamPos() const { return totalBytesWritten_ + outPos_; }

    void writeExifApp1(const JpegExifInfo& exif);
    void writeUltraHdrPrimaryAppMarkers();
    void writeHeaders(const JpegExifInfo* exif, bool enableUltraHdr);

    static std::vector<uint8_t> encodeGrayscaleGainmapJpeg(
        const uint8_t* gainmapY, int gmW, int gmH, float maxBoostStops, int quality);

    bool encodeBand8(const uint8_t* bandRgba, int validRows);
    void encodeQuantBlock(const int16_t* qBlock, int& prevDc, const HuffCode* dcHuff, const HuffCode* acHuff);

    int fd_ = -1;
    int width_ = 0;
    int height_ = 0;
    int rowsWritten_ = 0;
    bool active_ = false;
    bool ioError_ = false;

    bool ultraHdrReserved_ = false;
    bool wroteUltraHdr_ = false;
    float ultraHdrMaxStops_ = 2.5f;
    size_t xmpLengthPatchPos_ = 0;   // Exact file offset of 10-digit ASCII Item:Length inside Primary APP1 XMP
    size_t mpfTiffStartPos_ = 0;     // File offset of 'M','M' TIFF header inside Primary APP2 MPF
    size_t mpfEntriesPatchPos_ = 0;  // File offset of 2 x 16-byte MP Entries inside Primary APP2 MPF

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
