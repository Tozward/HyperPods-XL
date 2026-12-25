// Host C++20, link with aeld_packet.cpp. Tests actual AU/RTP metadata.
#include "aeld_packet.h"
#include <cassert>
#include <initializer_list>
#include <cstdio>
#include <cstdlib>
#include <cstring>
using namespace aeld;
namespace {
uint32_t total, groups, maxGroup, limit;
bool refuse;
bool check(BtHdr* p,size_t n,uint32_t size) {
    assert(n>0 && n<=limit && size==n*kPcmBytesPerFrame);
    assert(p && p->layer_specific==n && p->offset==kMediaOffset && p->len<=999);
    auto bytes=reinterpret_cast<unsigned char*>(p+1);
    uint32_t ts;
    memcpy(&ts,bytes,4);
    assert(ts==total*480);
    auto au=bytes+p->offset;
    for(size_t i=0;i<n;++i){
        int seq=((au[0]&15)<<8)|au[1];
        assert(seq==int((total+1)%4096));
        int len=((au[2]&15)<<8)|au[3];
        assert(au[4]==(total&255));
        au+=len+4;
        ++total;
    }
    assert(au==bytes+p->offset+p->len);
    ++groups;
    if(n>maxGroup)maxGroup=n;
    free(p);
    return !refuse;
}
void allocationFailure() {
    // Pre-flush failure drops both the staged AU and the new one. Failure
    // after adding the second AU must not count that AU twice.
    for (unsigned size : {300u, 780u}) {
        Packetizer p(1011, [](size_t) -> void* { return nullptr; }, check);
        p.use_pairs(true);
        unsigned char buf[780]{};
        assert(p.add(buf,300) && !p.add(buf,size));
        p.discard();
        assert(p.timestamp()==960 && p.sequence()==3 && p.pending_frames()==0);
    }
}
void test(bool pairs,bool variable) {
    Packetizer p(1011,malloc,check);
    p.use_pairs(pairs);
    assert(p.capacity()==999);
    total=groups=maxGroup=0;
    limit=pairs?2:3;
    for(unsigned i=0;i<10001;++i) {
        unsigned char au[800];
        memset(au,i&255,sizeof(au));
        refuse=(i%37==0);
        assert(p.add(au,variable && i%5==0?780:300));
    }
    assert(p.flush() && total==10001 && maxGroup==limit);
    assert(p.timestamp()==480*total);
    if(!variable)assert(groups==(total+limit-1)/limit);
    printf("pairs=%d variable=%d groups=%u total=%u max=%u PASS\n",
            pairs,variable,groups,total,maxGroup);
    p.reset();
    assert(p.timestamp()==0 && p.sequence()==1);
    unsigned char buf[1000]{};
    assert(!p.add(buf,1000) && !p.add(nullptr,10));
    assert(p.timestamp()==480 && p.sequence()==2);
    p.reset();
    // Discard a staged group midstream. The next packet must have the matching
    // RTP gap, even if another empty discard occurs before the next tick.
    total=0;
    for(unsigned i=0;i<limit-1;++i){
        buf[0]=i;
        assert(p.add(buf,100));
    }
    total=limit-1;
    p.discard();
    p.discard();
    assert(p.timestamp()==total*kSamplesPerFrame && p.sequence()==total+1);
    buf[0]=total;
    assert(p.add(buf,100) && p.flush() && total==limit);
    p.reset();
    assert(p.timestamp()==0 && p.sequence()==1);
}
}
int main(){allocationFailure();test(false,false);test(false,true);test(true,false);test(true,true);}
