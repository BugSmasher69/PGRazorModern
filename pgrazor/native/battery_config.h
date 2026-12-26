#pragma once
#include <stdint.h>

namespace pgr_battery {

struct Config {
    bool valid=false;
    bool res=false;
    int fps=0;
    bool quality=false;
    bool dark=false;
    bool world=false;
};

inline int bit(char value) {
    return value=='0'?0:value=='1'?1:-1;
}

// A positive FPS selection is an exact target, not merely a cap. Zero leaves the current value alone.
inline int requested_frame_rate(int current,int selected) {
    return selected>0?selected:current;
}

// Current Java payload: B3|r|ff|q|d|w (13 characters), where ff is 00, 20, 45 or 60.
// The original B3|r|f|q|d|w payload (12 characters) remains accepted for compatibility.
inline Config parse(const char *s,uint32_t n) {
    Config c;
    if(!s||(n!=12&&n!=13)||s[0]!='B'||s[1]!='3'||s[2]!='|')return c;
    const int res=bit(s[3]);
    if(res<0)return c;
    if(n==12) {
        if(s[4]!='|'||s[6]!='|'||s[8]!='|'||s[10]!='|')return c;
        const int fps=bit(s[5]),quality=bit(s[7]),dark=bit(s[9]),world=bit(s[11]);
        if(fps<0||quality<0||dark<0||world<0)return c;
        c.res=res; c.fps=fps?20:0; c.quality=quality; c.dark=dark; c.world=world;
    } else {
        if(s[4]!='|'||s[7]!='|'||s[9]!='|'||s[11]!='|')return c;
        if(s[5]<'0'||s[5]>'9'||s[6]<'0'||s[6]>'9')return c;
        const int fps=(s[5]-'0')*10+(s[6]-'0');
        const int quality=bit(s[8]),dark=bit(s[10]),world=bit(s[12]);
        if((fps!=0&&fps!=20&&fps!=45&&fps!=60)||quality<0||dark<0||world<0)return c;
        c.res=res; c.fps=fps; c.quality=quality; c.dark=dark; c.world=world;
    }
    c.valid=true;
    return c;
}

}
