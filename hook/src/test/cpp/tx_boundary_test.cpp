// C++20 host regression. Link with aeld_packet.cpp and aeld_source.cpp.
#include "aeld_source.h"
#include "aeld_timing.h"
#include "hidl_recovery.h"
#include <algorithm>
#include <cassert>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <thread>

using namespace aeld;
namespace {
TxBoundary tx;
enum class At { never, read, render, encode, defer, submit, empty_read, short_read, retire_encode, flush_encode };
At interrupt;
unsigned next_input, rendered, encoded, submitted, rejected, accepted;
bool rejecting, deferred;

uint32_t read_pcm(uint8_t* p, uint32_t n) {
    if (interrupt == At::empty_read) return 0;
    if (interrupt == At::short_read && n == kPcmBytesPerFrame) {
        std::memset(p, next_input, n/2);
        return n/2;
    }
    std::memset(p, next_input++, n);
    if (interrupt == At::read) std::thread([]{tx.suspend(true);}).join();
    return n;
}
bool render(int16_t* p, size_t n, bool resume) {
    assert(n == 480 && deferred == resume);
    for (size_t i=0; i<n*4; ++i) assert(reinterpret_cast<uint8_t*>(p)[i] == (rendered&255));
    if (interrupt == At::render || interrupt == At::defer) tx.suspend(true);
    if (interrupt == At::defer) { deferred = true; return false; }
    deferred = false;
    ++rendered;
    return true;
}
int encode(void*, const int16_t* p, uint8_t* out, size_t) {
    assert(reinterpret_cast<const uint8_t*>(p)[0] == (encoded&255));
    assert(rendered == encoded+1);
    std::memset(out, encoded++, 300);
    if (interrupt == At::encode) tx.suspend(true);
    if (interrupt == At::flush_encode) tx.flush();
    if (interrupt == At::retire_encode) tx.retire();
    return 300;
}
bool enqueue(BtHdr* packet, size_t n, uint32_t bytes) {
    if (interrupt == At::submit) tx.suspend(true);
    bool deny = tx.blocked() || rejecting;
    assert(n == 2 && bytes == n*kPcmBytesPerFrame);
    auto data = reinterpret_cast<uint8_t*>(packet+1);
    uint32_t ts;
    std::memcpy(&ts,data,4);
    assert(ts == submitted*480);
    auto au = data+packet->offset;
    for (unsigned i=0; i<n; ++i,au+=304) {
        assert(au[4] == (submitted&255));
        assert((((au[0]&15)<<8)|au[1]) == int((submitted+1)%4096));
        ++submitted;
    }
    if (deny) ++rejected;
    else ++accepted;
    std::free(packet); // unconditional transfer also on failure
    return !deny;
}
struct Stream {
    Source source;
    Packetizer pkt{1011,std::malloc,enqueue};
    uint64_t t = 1000000;
    Stream() { pkt.use_pairs(true); source.center_ticks(true); reset(); }
    void reset() {
        source.reset(); pkt.reset(); tx.reset();
        next_input = rendered = encoded = submitted = rejected = accepted = 0;
        rejecting = deferred = false;
        interrupt = At::never;
    }
    Result step(unsigned advance=10000, bool gate=true) {
        return source.tick(t+=advance,read_pcm,nullptr,encode,nullptr,&pkt,render,gate?&tx:nullptr);
    }
};
void test_suspend(At where, bool cancelled) {
    Stream s;
    assert(s.step() == Result::kSent && s.pkt.pending_frames()==1);
    interrupt = where;
    if (where==At::never) tx.suspend(true);
    assert(s.step()==Result::kSuspended);
    assert(s.source.awaiting_packet()==(where==At::encode || where==At::render));
    assert(s.source.awaiting_dolby()==(where==At::defer));
    assert(s.source.buffered_bytes()==(where==At::read?kPcmBytesPerFrame:0u));
    auto inputs = next_input;
    for (int i=0;i<80;++i) assert(s.step()==Result::kSuspended);
    assert(next_input == inputs && !rejected && !submitted);
    if (cancelled) {
        interrupt = At::never; tx.suspend(false);
        assert(s.step()==Result::kSent);
    } else {
        s.reset();
        assert(s.step()==Result::kSent && !submitted && s.pkt.pending_frames()==1);
        assert(s.step()==Result::kSent);
    }
    assert(accepted==1 && !rejected && submitted==2 && next_input==2 && encoded==2);
}
void test_generation() {
    TxBoundary gate;
    auto first = gate.reset(false);
    assert(!gate.ready() && !gate.observes_refusals());
    assert(gate.retire(first) && !gate.publish(first) && !gate.ready());
    assert(!gate.feeding_reset(first) && gate.retired());
    gate.close();
    assert(!gate.publish(first) && gate.blocked());
    auto second = gate.reset();
    assert(gate.publish(second) && gate.ready());
    gate.suspend(second, true);
    gate.suspend(first, false);
    assert(gate.blocked() && !gate.feeding_reset(first));
    gate.suspend(second, false);
    gate.flush(first);
    gate.fail(first);
    assert(!gate.retire(first) && !gate.blocked() && gate.ready());
    assert(gate.feeding_reset(second) && !gate.ready());
    assert(gate.retire(second) && !gate.publish(second) && !gate.ready());
    // Deliberately park a callback across teardown and initialisation.
    std::atomic<bool> parked{false}, resume{false};
    std::thread late([&] {
        auto token = gate.epoch();
        parked.store(true);
        while (!resume.load()) std::this_thread::yield();
        assert(!gate.retire(token));
    });
    while (!parked.load()) std::this_thread::yield();
    gate.close();
    auto third = gate.reset();
    assert(gate.publish(third));
    resume.store(true);
    late.join();
    assert(gate.ready() && !gate.blocked());

    Stream s;
    tx.reset(false);
    assert(s.step()==Result::kSent);
    rejecting=true;
    assert(s.step()==Result::kSent && rejected==1); // no suspend observer
    rejecting=false;
    assert(s.step()==Result::kSent);
    interrupt=At::retire_encode;
    assert(s.step()==Result::kSuspended && !accepted && submitted==2);
    std::puts("init/reset retirement, stale generation, observer-free retirement PASS");
}
void test_retire_during_allocation() {
    static unsigned cancelled, transferred;
    static bool matched, retire;
    auto allocate = [](size_t bytes) {
        auto p = std::malloc(bytes);
        if (retire) std::thread([] { tx.retire(); }).join();
        return p;
    };
    auto submit = [](BtHdr* packet, size_t, uint32_t) {
        auto release = +[](void* p) { ++cancelled; std::free(p); };
        if (tx.discard_retired(packet, matched ? release : nullptr)) return false;
        ++transferred;
        std::free(packet);
        return !tx.retired();
    };
    for (bool available : {false, true}) {
        matched = available;
        for (bool interrupted : {false, true}) {
            retire = interrupted;
            cancelled = transferred = 0;
            auto token = tx.reset();
            assert(tx.publish(token) && !tx.used());
            tx.note_pcm();
            tx.suspend(true);
            assert(tx.feeding_reset(token) && tx.publish(token) && tx.used());
            Packetizer pkt{1011,allocate,submit};
            pkt.use_pairs(true);
            uint8_t au[300]{};
            assert(pkt.add(au,sizeof(au)) && pkt.add(au,sizeof(au)));
            assert(cancelled == unsigned(matched && retire) && cancelled + transferred == 1);
            assert(!pkt.pending_frames() && pkt.timestamp()==960 && pkt.refusals()==unsigned(retire));
            tx.close();
            assert(!tx.used());
        }
    }
    std::puts("PCM use survives suspend, late peer retirement frees or transfers exactly once PASS");
}
uint32_t cursor, chunk, expected_start;
unsigned encoded_blocks;
uint8_t pattern(unsigned n) {
    // Distinct low and high bytes for each channel, varying between samples.
    return uint8_t((n / 4) * 13 + (n % 4) * 61);
}
uint32_t split_read(uint8_t* buf, uint32_t n) {
    n=std::min(n,chunk);
    for (uint32_t i=0;i<n;++i) buf[i]=pattern(cursor++);
    return n;
}
int check_channels(void*,const int16_t* samples,uint8_t*,size_t) {
    auto bytes=reinterpret_cast<const uint8_t*>(samples);
    for (unsigned i=0;i<kPcmBytesPerFrame;++i) assert(bytes[i]==pattern(expected_start++));
    ++encoded_blocks;
    return 0;
}
void test_gap_alignment() {
    for (uint32_t split=1;split<kPcmBytesPerFrame;++split) {
        for (bool reset : {false,true}) {
            Source src;
            Packetizer p;
            src.center_ticks(true);
            cursor=0; chunk=split; encoded_blocks=0;
            assert(src.tick(10000,split_read,nullptr,check_channels,nullptr,&p)==Result::kNeedPcm);
            if (reset) {
                src.reset();
                cursor=4000;
            }
            expected_start=cursor-cursor%4;
            chunk=kPcmBytesPerFrame;
            assert(src.tick(10000+kMaxElapsedMicros+1,split_read,nullptr,check_channels,nullptr,&p)==Result::kIdle);
            assert(encoded_blocks==1 && src.buffered_bytes()==0);
        }
    }
    std::puts("all 1919 byte splits after timer stall vs actual reset, stereo alignment PASS");
}
void test_late() {
    port::HidlRecovery r;
    struct Client {
        int64_t t = 0;
        bool waitUntil(int64_t until) { t=std::max(t,std::min<int64_t>(until,29990)); return available(); }
        bool available() const { return t>=29990; }
        unsigned state() const { return 0; }
        int64_t nowUs() const { return t; }
    } c;
    unsigned unclaimed=0,busy=0;
    for (int64_t time : {0,7500,17500,27500,29900}) {
        c.t = time;
        auto result = r.collect(c,time,time!=0,true,unclaimed,busy);
        assert(c.t-time<=(time?2000:7000));
        assert(result == (time==29900?port::HidlRecovery::Result::ready:
                                       port::HidlRecovery::Result::deferred));
    }
    assert(!unclaimed && busy==1);
}
} // namespace
void test_flush_during_encode() {
    Stream s;
    assert(s.step()==Result::kSent);
    interrupt=At::flush_encode;
    assert(s.step()==Result::kSuspended && tx.take_flush());
    assert(s.source.awaiting_packet() && s.pkt.pending_frames()==1);
    s.source.flush(s.pkt);
    s.source.flush(s.pkt);
    assert(s.pkt.timestamp()==960 && s.pkt.sequence()==3);
    submitted=2; // Simulate the receiver observing a two-AU gap.
    interrupt=At::never;
    assert(s.step()==Result::kSent && s.step()==Result::kSent);
    assert(accepted==1 && submitted==4 && !rejected);
}
int main() {
    test_retire_during_allocation();
    test_flush_during_encode();
    test_generation();
    test_gap_alignment();
    // Mac takes over first. Queue growth used to continue for 2.9 s before
    // local suspend reached the worker. A late unflush must not resume it.
    Stream handoff;
    assert(handoff.step()==Result::kSent && handoff.pkt.pending_frames()==1);
    tx.retire();
    for (int i=0; i<300; ++i) {
        tx.suspend(i%2==0);
        tx.flush();
        assert(tx.take_flush());
        tx.feeding_reset();
        assert(tx.blocked());
        assert(handoff.step()==Result::kSuspended);
        assert(submitted==0 && next_input==1 && encoded==1);
    }
    handoff.reset();
    assert(!tx.blocked() && handoff.pkt.pending_frames()==0);
    assert(handoff.step()==Result::kSent && !submitted);
    assert(handoff.step()==Result::kSent && submitted==2 && accepted==1);
    puts("peer retirement survives 300 old callbacks until a new encoder generation PASS");
    for (At step : {At::never, At::read, At::render, At::defer, At::encode})
        for (bool cancelled : {false,true}) test_suspend(step,cancelled);
    std::puts("10 suspend and failed-suspend paths, no stale AU or duplicate PCM PASS");
    tx.suspend(true); tx.flush(); tx.suspend(false);
    assert(tx.blocked() && tx.take_flush() && !tx.take_flush() && !tx.blocked());
    tx.suspend(true); tx.flush();
    assert(tx.take_flush() && tx.blocked());
    Stream s;
    assert(s.step()==Result::kSent);
    interrupt=At::submit;
    assert(s.step(80000)==Result::kRefused);
    assert(submitted==2 && rejected==1 && next_input==2 && !accepted);
    assert(s.step()==Result::kSuspended);
    tx.suspend(false); interrupt=At::never;
    assert(s.step()==Result::kSent && s.step()==Result::kSent);
    assert(submitted==4 && rejected==1 && accepted==1 && s.pkt.refusals()==1);
    std::puts("independent flush flags, last-instant rejection, no retry or catch-up storm PASS");
    s.reset();
    rejecting=true;
    for (int i=0;i<4;++i) assert(s.step(10000,false)==Result::kSent);
    assert(rejected==2 && submitted==4 && s.pkt.refusals()==2);
    s.reset();
    assert(s.step()==Result::kSent);
    interrupt=At::short_read;
    assert(s.step(30000)==Result::kNeedPcm && s.source.buffered_bytes()==960);
    interrupt=At::never;
    assert(s.step()==Result::kSent && submitted==4 && accepted==2 && next_input==4);
    std::puts("unhooked stack fallback, short-read catch-up ordering PASS");
    // One partial read on a normal 10 ms callback must not leave PCM
    // permanently one frame behind the timer after the next full read.
    s.reset();
    assert(s.step()==Result::kSent);
    interrupt=At::short_read;
    assert(s.step()==Result::kNeedPcm);
    interrupt=At::never;
    if (s.step()!=Result::kSent || encoded!=3 || submitted!=2) {
        std::fprintf(stderr,"partial read: expected 3 encoded frames at tick 3, got %u\n",encoded);
        return 1;
    }
    assert(s.step()==Result::kSent && submitted==4 && accepted==2);
    for (bool partial : {false, true}) {
        s.reset();
        interrupt=partial ? At::short_read : At::empty_read;
        assert(s.step()==Result::kNeedPcm);
        interrupt=At::empty_read;
        for (int i=0; i<100; i++) assert(s.step()==Result::kNeedPcm);
        interrupt=At::never;
        assert(s.step()==Result::kSent && encoded==(partial?2u:1u));
    }
    s.reset();
    s.source.center_ticks(false);
    interrupt=At::short_read;
    assert(s.step()==Result::kNeedPcm);
    interrupt=At::never;
    assert(s.step()==Result::kSent && encoded==1);
    std::puts("bounded partial read recovery, prolonged starvation, legacy pacing PASS");
    TimingWindow stats;
    stats.pcm(0,1920); stats.pcm(960,1920); stats.pcm(960,960);
    assert(stats.emptyReads==1 && stats.partialReads==1);
    uint64_t last=0;
    for (uint64_t t : {10000,30000,62100,82100}) stats.packet(t,last);
    assert(stats.packetGap==32100 && stats.packetGapEnd==62100 && stats.latePackets==1);
    last=0; stats.packet(500000,last);
    assert(stats.packetGapEnd==62100 && stats.latePackets==1);
    s.reset();
    s.source.center_ticks(true);
    for (unsigned i=0; i<1000000; i++) {
        bool partial = i%997==17;
        interrupt=partial ? At::short_read : At::never;
        // Alternate 7 and 13 ms timer intervals. Inject isolated half reads.
        auto status=s.step(i%2 ? 7000 : 13000);
        assert(status==(partial ? Result::kNeedPcm : Result::kSent));
        assert(encoded==i+1-partial);
    }
    assert(submitted==1000000 && accepted==500000 && rejected==0);
    std::puts("1000000 ticks with jitter and isolated short reads, AU order and RTP continuity PASS");
    test_late();
    std::puts("early callbacks before 30ms, real 2ms slices and completion at 29990us PASS");
}
