// Offline numeric test. No file or device audio I/O. Test vectors are not from a recording.
// Optional host test using an external FDK AAC 2.0.3 library. No Android runtime,
// Bluetooth hardware or earbuds are involved. A fresh receiver is an assumption,
// not something a transmitter can verify by starting a new stream.
#ifdef NDEBUG
#error "This host regression requires assertions"
#endif
#include "aeld_fdk.h"
#include "aeld_source.h"
#include "elf_symbols.h"
#include "aacenc_lib.h"
#include "aacdecoder_lib.h"
#include <vector>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cassert>
#include <algorithm>
namespace port {
size_t resolve_symbols(const char*, uintptr_t, SymbolQuery*, size_t) { return 0; }
}  // namespace port
namespace {
using namespace aeld;
static_assert(sizeof(fdk::OutArgs) == sizeof(AACENC_OutArgs));
static_assert(sizeof(fdk::InArgs) == sizeof(AACENC_InArgs));
static_assert(sizeof(fdk::BufDesc) == sizeof(AACENC_BufDesc));
static_assert(sizeof(INT_PCM) == 2);
static AACENC_InfoStruct info{};
static EldEncoder e;
static uint32_t open_fdk(void** p, uint32_t m, uint32_t n) {
    HANDLE_AACENCODER h = nullptr;
    auto ret = aacEncOpen(&h, m, n);
    *p = h;
    return ret;
}
static uint32_t close_fdk(void** p) {
    auto h = (HANDLE_AACENCODER)*p;
    auto ret = aacEncClose(&h);
    *p = nullptr;
    return ret;
}
static uint32_t set_fdk(void* h, uint32_t p, uint32_t v) {
    return aacEncoder_SetParam((HANDLE_AACENCODER)h, (AACENC_PARAM)p, v);
}
static uint32_t encode_fdk(void* v, const fdk::BufDesc* in, const fdk::BufDesc* out, const fdk::InArgs* a,
                           fdk::OutArgs* b) {
    auto h = (HANDLE_AACENCODER)v;
    if (!in) {
        auto ret = aacEncEncode(h, nullptr, nullptr, nullptr, nullptr);
        if (!ret) assert(!aacEncInfo(h, &info));
        return ret;
    }
    AACENC_BufDesc x, y;
    AACENC_InArgs ia;
    AACENC_OutArgs oa{};
    memcpy(&x, in, sizeof(x));
    memcpy(&y, out, sizeof(y));
    memcpy(&ia, a, sizeof(ia));
    auto ret = aacEncEncode(h, &x, &y, &ia, &oa);
    memcpy(b, &oa, sizeof(oa));
    return ret;
}
static std::vector<std::vector<unsigned char>> q;
// side=-1 denotes silence. The old session stimulates the opposite channel.
static int side, overflows, empty, input, packets;
static uint32_t read_frame(uint8_t* dst, uint32_t n) {
    if (empty) {
        --empty;
        return 0;
    }
    assert(n == 1920);
    int16_t frame[960] = {};
    if (side >= 0) frame[2 * ((input++ * 17) % 480) + side] = 4096;
    memcpy(dst, frame, n);
    return n;
}
static int code(void*, const int16_t* pcm, uint8_t* dst, size_t cap) { return e.encode(pcm, dst, cap); }
static bool push_frame(BtHdr* h, size_t n, uint32_t) {
    assert(n == 2);
    auto data = (uint8_t*)(h + 1);
    uint32_t ts;
    memcpy(&ts, data, 4);
    assert(ts == 960u * packets);
    // Model the observed stack: length in queued packets plus incoming AU count.
    // Queue overflow drains old packets and still acknowledges the new one.
    if (q.size() + n > 28) {
        q.clear();
        ++overflows;
    }
    q.emplace_back(data + h->offset, data + h->offset + h->len);
    free(h);
    ++packets;
    return true;
}
struct Receiver {
    HANDLE_AACDECODER d;
    Receiver() {
        d = aacDecoder_Open(TT_MP4_RAW, 1);
        assert(d);
        UCHAR* c = info.confBuf;
        UINT len = info.confSize;
        assert(!aacDecoder_ConfigRaw(d, &c, &len));
        assert(!aacDecoder_SetParam(d, AAC_PCM_LIMITER_ENABLE, 0));
    }
    ~Receiver() { aacDecoder_Close(d); }
    int peak[2] = {}, count = 0;
    int age[2] = {};
    void drain() {
        for (auto& b : q) {
            size_t offset = 0;
            for (int i = 0; i < 2; ++i) {
                assert(offset + 4 <= b.size());
                auto a = b.data() + offset;
                assert((a[0] & 0xf0) == 0xb0 && (a[2] & 0xf0) == 0x10);
                UINT len = ((a[2] & 15) << 8) + a[3];
                assert(len > 0 && len <= 2047 && offset + 4 + len <= b.size());
                UCHAR* buf = a + 4;
                UINT valid = len;
                assert(!aacDecoder_Fill(d, &buf, &len, &valid) && !valid);
                INT_PCM y[2048] = {};
                assert(!aacDecoder_DecodeFrame(d, y, 2048, 0));
                auto s = aacDecoder_GetStreamInfo(d);
                assert(s->numChannels == 2 && s->frameSize == 480 && s->sampleRate == 48000);
                for (int j = 0; j < 960; ++j) {
                    peak[j % 2] = std::max(peak[j % 2], std::abs(int(y[j])));
                    if (y[j]) age[j % 2] = count * 480 + j / 2 + 1;
                }
                ++count;
                offset += 4 + len;
            }
            assert(offset == b.size());
        }
        q.clear();
    }
};
}  // namespace

// Sweep transport state separately from decoder state. Hold the old receiver
// across restart or create a new one, with different outstanding packet counts.
int main() {
    e.bind({open_fdk, close_fdk, set_fdk, encode_fdk});
    int cases = 0, nonzero[2] = {}, worst[2] = {}, post[2] = {}, newCleanMax = 0, longest = 0;
    using namespace aeld;
    auto runCase = [&](int gap, bool retired, bool deliver, bool resetRx, int src) {
        assert(e.open());
        assert(info.frameLength == 480);
        Receiver original, clean;
        TxBoundary gate;
        Source source;
        source.center_ticks(true);
        Packetizer p(1011, std::malloc, push_frame);
        p.use_pairs(true);
        uint64_t t = 0;
        auto tick = [&]() {
            return source.tick(t += 10000, read_frame, nullptr, code, nullptr, &p, nullptr, &gate);
        };
        side = src < 0 ? 0 : 1 - src;
        empty = packets = input = overflows = 0;
        for (int i = 0; i < 100; ++i) {
            assert(tick() == Result::kSent);
            original.drain();
        }
        side = -1;
        if (retired) gate.retire();
        for (int i = 0; i < gap; ++i) assert(tick() == (retired ? Result::kSuspended : Result::kSent));
        int tail = q.size();
        if (retired)
            assert(tail == 0 && overflows == 0);
        else if (gap == 289)
            assert(tail == 9 && overflows == 5);
        // Unknown transport cleanup in the actual incident. Model residual queue delivery on the old link.
        if (deliver)
            original.drain();
        else
            q.clear();
        original.peak[0] = original.peak[1] = 0;
        gate.feeding_reset();
        p.reset();
        source.reset();
        packets = 0;
        assert(e.open());
        if (retired) {
            for (int i = 0; i < 30; ++i) assert(tick() == Result::kSuspended);
            gate.reset();
            assert(e.open());
        }
        empty = 24;
        for (int i = 0; i < 24; ++i) assert(tick() == Result::kNeedPcm);
        input = 0;
        side = src;
        auto& d = resetRx ? clean : original;
        int initial = d.count;
        int transient = 0;
        int frames = gap == 289 ? 1500 : 100;
        for (int i = 0; i < frames; ++i) {
            assert(tick() == Result::kSent);
            d.drain();
            if (i == 9) {
                transient = src < 0 ? std::max(d.peak[0], d.peak[1]) : d.peak[1 - src];
                d.peak[0] = d.peak[1] = 0;
            }
        }
        assert(d.count - initial == frames && packets == frames / 2);
        int last = std::max(0, (src < 0 ? std::max(d.age[0], d.age[1]) : d.age[1 - src]) - initial * 480);
        longest = std::max(longest, last);
        int leak = src < 0 ? std::max(d.peak[0], d.peak[1]) : d.peak[1 - src];
        worst[resetRx] = std::max(worst[resetRx], transient);
        post[resetRx] = std::max(post[resetRx], leak);
        nonzero[resetRx] += transient > 0;
        if (resetRx && retired) newCleanMax = std::max({newCleanMax, leak, transient});
        if (src >= 0) assert(d.peak[src] > 1000);
        ++cases;
        e.close();
    };
    // Gap is in 10 ms ticks. The overflow edge and the 2.89 s stall are both covered.
    for (int gap : {0, 1, 2, 3, 20, 53, 54, 55, 56, 150, 289})
        for (bool retired : {false, true})
            for (bool deliver : {false, true})
                for (bool resetRx : {false, true})
                    for (int src : {-1, 0, 1}) runCase(gap, retired, deliver, resetRx, src);
    printf(
        "cases=%d nonzeroTailDuringFirst100ms[reuse,fresh]=%d,%d maxEarly=%d,%d maxLate=%d,%d "
        "retiredAndFreshMax=%d\n",
        cases, nonzero[0], nonzero[1], worst[0], worst[1], post[0], post[1], newCleanMax);
    printf("last nonzero sample at most %d samples (%.3f ms)\n", longest, longest / 48.0);
    assert(cases == 264 && !newCleanMax && !post[0] && !post[1] && !worst[1]);
}
