#include "battery_config.h"
#include <cstdio>
#include <cstring>

using pgr_battery::Config;

static int failures=0;

static void valid(const char *text,const char *label,int fps,bool res=false,bool quality=false,bool dark=false,bool world=false) {
    Config c=pgr_battery::parse(text,std::strlen(text));
    if(!c.valid||c.fps!=fps||c.res!=res||c.quality!=quality||c.dark!=dark||c.world!=world) {
        std::fprintf(stderr,"FAIL %s: %s -> valid=%d fps=%d res=%d quality=%d dark=%d world=%d\n",label,text,c.valid,c.fps,c.res,c.quality,c.dark,c.world);
        ++failures;
    }
}

static void frame_rate(int current,int selected,int expected) {
    const int actual=pgr_battery::requested_frame_rate(current,selected);
    if(actual!=expected) {
        std::fprintf(stderr,"FAIL frame rate: current=%d selected=%d -> %d, expected %d\n",current,selected,actual,expected);
        ++failures;
    }
}

static void invalid(const char *text) {
    Config c=pgr_battery::parse(text,text?std::strlen(text):0);
    if(c.valid) {
        std::fprintf(stderr,"FAIL malformed input accepted: %s\n",text?text:"(null)");
        ++failures;
    }
}

int main() {
    valid("B3|0|00|0|0|0","unlimited",0);
    valid("B3|1|00|1|0|1","Java transport fixture",0,true,true,false,true);
    valid("B3|0|20|0|0|0","20 FPS",20);
    valid("B3|0|45|1|1|1","45 FPS with all optional flags",45,false,true,true,true);
    valid("B3|1|45|0|0|0","45 FPS with resolution",45,true);
    valid("B3|0|60|0|0|0","60 FPS",60);
    valid("B3|1|60|1|1|1","60 FPS with all optional flags",60,true,true,true,true);
    valid("B3|1|0|1|0|1","legacy unlimited",0,true,true,false,true);
    valid("B3|0|1|0|0|0","legacy 20 FPS",20);
    invalid(nullptr);
    invalid("");
    invalid("B3|0|20|0|0");
    invalid("B3|0|20|0|0|0|00");
    invalid("B3|0|20|0|0|0|0|0");
    invalid("B3|0|20|0|0|x");
    invalid("B3|0|2x|0|0|0");
    invalid("B3|0|30|0|0|0");
    invalid("B3|0|90|0|0|0");
    invalid("B3|2|20|0|0|0");
    invalid("B4|0|20|0|0|0");
    invalid("B3/0/20/0/0/0");
    invalid("B3|0||0|0|0");
    frame_rate(30,45,45); // A 45 FPS lock must also raise a lower game default.
    frame_rate(30,60,60); // 60 FPS must also raise a lower game default.
    frame_rate(45,60,60);
    frame_rate(60,60,60);
    frame_rate(90,60,60); // An explicit target also lowers a higher refresh/frame rate.
    frame_rate(60,20,20);
    frame_rate(30,0,30);  // Unlimited leaves the game's value alone.
    if(failures)return 1;
    std::puts("PASS: battery protocol, exact 00/20/45/60 FPS targets and malformed input");
    return 0;
}
