// Minimal libretro frontend for SNES TAS. Core (snes9x) is dlopen'ed.
#include <jni.h>
#include <dlfcn.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <stdbool.h>
#include <android/log.h>
#define LOG(...) __android_log_print(ANDROID_LOG_INFO,"snestas",__VA_ARGS__)

typedef bool (*env_fn)(unsigned, void*);
typedef void (*video_fn)(const void*, unsigned, unsigned, size_t);
typedef void (*audio_fn)(int16_t,int16_t);
typedef size_t (*audio_batch_fn)(const int16_t*, size_t);
typedef void (*poll_fn)(void);
typedef int16_t (*state_fn)(unsigned,unsigned,unsigned,unsigned);
struct game_info { const char *path; const void *data; size_t size; const char *meta; };
struct variable { const char *key; const char *value; };
struct log_iface { void *log; };

static void *core=NULL;
static void (*p_set_env)(env_fn); static void (*p_set_video)(video_fn);
static void (*p_set_audio)(audio_fn); static void (*p_set_audio_batch)(audio_batch_fn);
static void (*p_set_poll)(poll_fn); static void (*p_set_state)(state_fn);
static void (*p_init)(void); static void (*p_deinit)(void);
static bool (*p_load)(const struct game_info*); static void (*p_unload)(void);
static void (*p_run)(void); static void (*p_reset)(void);
static size_t (*p_ser_size)(void); static bool (*p_serialize)(void*,size_t);
static bool (*p_unserialize)(const void*,size_t);
static void* (*p_mem_data)(unsigned); static size_t (*p_mem_size)(unsigned);
static void (*p_set_port)(unsigned,unsigned);
struct av_info { struct { unsigned base_width,base_height,max_width,max_height; float aspect_ratio; } geometry;
                 struct { double fps; double sample_rate; } timing; };
static void (*p_av_info)(struct av_info*);

static int buttons=0;
static int pixel_format=2; // 0=0RGB1555 1=XRGB8888 2=RGB565
static int fb_w=256, fb_h=224;
static uint32_t *fb=NULL; static int fb_cap=0;
static char sysdir[512]="/data/local/tmp";
static char last_error[256]="";

static void core_log(int level,const char*fmt,...){ (void)level;(void)fmt; }

static bool env_cb(unsigned cmd, void *data){
    switch(cmd){
        case 10: pixel_format=*(int*)data; return true; // SET_PIXEL_FORMAT
        case 9: case 30: case 31: *(const char**)data=sysdir; return true; // dirs
        case 15: ((struct variable*)data)->value=NULL; return false; // GET_VARIABLE
        case 27: ((struct log_iface*)data)->log=(void*)core_log; return true;
        case 16: case 11: case 35: case 32: case 8: case 44: case 36: case 13: case 58:
        case 12: case 18: case 19: case 21: case 22: case 23: case 24: case 25: case 33:
        case 34: case 37: case 38: case 39: case 42: case 43: case 45: case 46: case 47:
        case 48: case 49: case 50: case 52: case 53: case 54: case 55: case 57: case 59:
        case 60: case 61: case 62: case 63: case 64: case 65: case 66: case 67: case 68:
            return true;
        default: return false;
    }
}
static void video_cb(const void*data,unsigned w,unsigned h,size_t pitch){
    if(!data||!w||!h) return;
    if((int)(w*h)>fb_cap){ free(fb); fb_cap=w*h; fb=malloc(fb_cap*4); }
    fb_w=w; fb_h=h;
    for(unsigned y=0;y<h;y++){
        const uint8_t*row=(const uint8_t*)data+y*pitch;
        for(unsigned x=0;x<w;x++){
            uint32_t c=0xFF000000;
            if(pixel_format==1){ uint32_t v=((const uint32_t*)row)[x]; c=0xFF000000|(v&0xFFFFFF); }
            else if(pixel_format==2){ uint16_t v=((const uint16_t*)row)[x];
                c=0xFF000000|(((v>>11)&31)*255/31<<16)|(((v>>5)&63)*255/63<<8)|((v&31)*255/31); }
            else { uint16_t v=((const uint16_t*)row)[x];
                c=0xFF000000|(((v>>10)&31)*255/31<<16)|(((v>>5)&31)*255/31<<8)|((v&31)*255/31); }
            fb[y*w+x]=c;
        }
    }
}
// Audio ring buffer: core pushes stereo int16 samples, Java drains via getAudio().
#define AUDIO_CAP (48000*2) // ~1s stereo, drop oldest on overflow
static int16_t audio_buf[AUDIO_CAP];
static int audio_head=0, audio_len=0;
static void audio_push(const int16_t*d,int samples){
    for(int i=0;i<samples;i++){
        if(audio_len<AUDIO_CAP){ audio_buf[(audio_head+audio_len)%AUDIO_CAP]=d[i]; audio_len++; }
        else { audio_buf[audio_head]=d[i]; audio_head=(audio_head+1)%AUDIO_CAP; }
    }
}
static void audio_cb(int16_t l,int16_t r){ int16_t s[2]={l,r}; audio_push(s,2); }
static size_t audio_batch_cb(const int16_t*d,size_t f){ audio_push(d,(int)f*2); return f; }
static void poll_cb(void){}
static int16_t state_cb(unsigned port,unsigned device,unsigned index,unsigned id){
    (void)index;
    if(port!=0) return 0;
    if(device==1) return (buttons>>id)&1; // JOYPAD, id 0..11
    if(device==5) return buttons; // JOYPAD bitmask query (some cores)
    return 0;
}
#define SYM(name) p_##name=dlsym(core,"retro_"#name); if(!p_##name){snprintf(last_error,sizeof last_error,"missing retro_"#name);return JNI_FALSE;}
// explicit mapping below instead of macro for renamed ones

JNIEXPORT jstring JNICALL Java_de_frozican_snestas_Native_lastError(JNIEnv*env,jobject thiz){
    return (*env)->NewStringUTF(env,last_error);
}
JNIEXPORT jboolean JNICALL Java_de_frozican_snestas_Native_init(JNIEnv*env,jobject thiz,jstring corePath,jstring romPath,jstring dir){
    const char*cp=(*env)->GetStringUTFChars(env,corePath,NULL);
    const char*rp=(*env)->GetStringUTFChars(env,romPath,NULL);
    const char*dp=(*env)->GetStringUTFChars(env,dir,NULL);
    strncpy(sysdir,dp,sizeof sysdir-1);
    if(core && p_unload){ p_unload(); }
    if(!core){
        core=dlopen(cp,RTLD_NOW|RTLD_LOCAL);
        if(!core){ snprintf(last_error,sizeof last_error,"dlopen: %s",dlerror()); goto fail; }
        p_set_env=dlsym(core,"retro_set_environment");
        p_set_video=dlsym(core,"retro_set_video_refresh");
        p_set_audio=dlsym(core,"retro_set_audio_sample");
        p_set_audio_batch=dlsym(core,"retro_set_audio_sample_batch");
        p_set_poll=dlsym(core,"retro_set_input_poll");
        p_set_state=dlsym(core,"retro_set_input_state");
        p_init=dlsym(core,"retro_init"); p_deinit=dlsym(core,"retro_deinit");
        p_load=dlsym(core,"retro_load_game"); p_unload=dlsym(core,"retro_unload_game");
        p_run=dlsym(core,"retro_run"); p_reset=dlsym(core,"retro_reset");
        p_ser_size=dlsym(core,"retro_serialize_size"); p_serialize=dlsym(core,"retro_serialize");
        p_unserialize=dlsym(core,"retro_unserialize");
        p_mem_data=dlsym(core,"retro_get_memory_data"); p_mem_size=dlsym(core,"retro_get_memory_size");
        p_set_port=dlsym(core,"retro_set_controller_port_device");
        p_av_info=dlsym(core,"retro_get_system_av_info");
        if(!p_set_env||!p_load||!p_run){ snprintf(last_error,sizeof last_error,"core symbols missing"); goto fail; }
        p_set_env(env_cb); p_set_video(video_cb); p_set_audio(audio_cb);
        p_set_audio_batch(audio_batch_cb); p_set_poll(poll_cb); p_set_state(state_cb);
        p_init();
    }
    // load ROM file into memory (snes9x accepts path too, data is safer)
    FILE*f=fopen(rp,"rb"); if(!f){ snprintf(last_error,sizeof last_error,"cannot open ROM"); goto fail; }
    fseek(f,0,SEEK_END); long sz=ftell(f); fseek(f,0,SEEK_SET);
    void*buf=malloc(sz); if(fread(buf,1,sz,f)!=(size_t)sz){} fclose(f);
    struct game_info gi={rp,buf,(size_t)sz,NULL};
    audio_head=0; audio_len=0;
    bool ok=p_load(&gi);
    // keep buf leaked intentionally: some cores reference it
    if(p_set_port) p_set_port(0,1);
    if(!ok){ snprintf(last_error,sizeof last_error,"retro_load_game failed"); goto fail; }
    (*env)->ReleaseStringUTFChars(env,corePath,cp);
    (*env)->ReleaseStringUTFChars(env,romPath,rp);
    (*env)->ReleaseStringUTFChars(env,dir,dp);
    LOG("loaded %s",rp);
    return JNI_TRUE;
fail:
    (*env)->ReleaseStringUTFChars(env,corePath,cp);
    (*env)->ReleaseStringUTFChars(env,romPath,rp);
    (*env)->ReleaseStringUTFChars(env,dir,dp);
    return JNI_FALSE;
}
JNIEXPORT void JNICALL Java_de_frozican_snestas_Native_runFrame(JNIEnv*env,jobject thiz,jint btn){
    buttons=btn; if(p_run) p_run();
}
JNIEXPORT void JNICALL Java_de_frozican_snestas_Native_reset(JNIEnv*env,jobject thiz){ if(p_reset)p_reset(); }
JNIEXPORT jint JNICALL Java_de_frozican_snestas_Native_audioRate(JNIEnv*env,jobject thiz){
    if(!p_av_info) return 32040;
    struct av_info av; memset(&av,0,sizeof av); p_av_info(&av);
    int r=(int)(av.timing.sample_rate+0.5);
    return r>0?r:32040;
}
JNIEXPORT jdouble JNICALL Java_de_frozican_snestas_Native_fps(JNIEnv*env,jobject thiz){
    if(!p_av_info) return 0;
    struct av_info av; memset(&av,0,sizeof av); p_av_info(&av);
    return av.timing.fps;
}
JNIEXPORT jshortArray JNICALL Java_de_frozican_snestas_Native_getAudio(JNIEnv*env,jobject thiz){
    jshortArray a=(*env)->NewShortArray(env,audio_len);
    if(audio_len>0){
        int first=AUDIO_CAP-audio_head; if(first>audio_len)first=audio_len;
        (*env)->SetShortArrayRegion(env,a,0,first,(jshort*)(audio_buf+audio_head));
        if(audio_len>first) (*env)->SetShortArrayRegion(env,a,first,audio_len-first,(jshort*)audio_buf);
    }
    audio_head=0; audio_len=0;
    return a;
}
JNIEXPORT jintArray JNICALL Java_de_frozican_snestas_Native_frameInfo(JNIEnv*env,jobject thiz){
    jintArray a=(*env)->NewIntArray(env,2); jint v[2]={fb_w,fb_h};
    (*env)->SetIntArrayRegion(env,a,0,2,v); return a;
}
JNIEXPORT jintArray JNICALL Java_de_frozican_snestas_Native_getFrame(JNIEnv*env,jobject thiz){
    if(!fb) return (*env)->NewIntArray(env,0);
    jintArray a=(*env)->NewIntArray(env,fb_w*fb_h);
    (*env)->SetIntArrayRegion(env,a,0,fb_w*fb_h,(jint*)fb); return a;
}
JNIEXPORT jbyteArray JNICALL Java_de_frozican_snestas_Native_serialize(JNIEnv*env,jobject thiz){
    if(!p_ser_size) return NULL; size_t sz=p_ser_size(); if(!sz) return NULL;
    void*buf=malloc(sz); if(!p_serialize(buf,sz)){free(buf);return NULL;}
    jbyteArray a=(*env)->NewByteArray(env,sz);
    (*env)->SetByteArrayRegion(env,a,0,sz,buf); free(buf); return a;
}
JNIEXPORT jboolean JNICALL Java_de_frozican_snestas_Native_unserialize(JNIEnv*env,jobject thiz,jbyteArray data){
    if(!p_unserialize||!data) return JNI_FALSE;
    jsize sz=(*env)->GetArrayLength(env,data);
    void*buf=malloc(sz); (*env)->GetByteArrayRegion(env,data,0,sz,buf);
    bool ok=p_unserialize(buf,sz); free(buf); return ok?JNI_TRUE:JNI_FALSE;
}
JNIEXPORT jbyteArray JNICALL Java_de_frozican_snestas_Native_readRam(JNIEnv*env,jobject thiz,jint addr,jint len){
    if(!p_mem_data) return NULL;
    uint8_t*mem=p_mem_data(2); size_t msz=p_mem_size?p_mem_size(2):0; // SYSTEM_RAM
    if(!mem||addr<0||(size_t)(addr+len)>msz) return NULL;
    jbyteArray a=(*env)->NewByteArray(env,len);
    (*env)->SetByteArrayRegion(env,a,0,len,(jbyte*)(mem+addr)); return a;
}
JNIEXPORT jboolean JNICALL Java_de_frozican_snestas_Native_writeRam(JNIEnv*env,jobject thiz,jint addr,jbyteArray data){
    if(!p_mem_data||!data) return JNI_FALSE;
    uint8_t*mem=p_mem_data(2); size_t msz=p_mem_size?p_mem_size(2):0; // SYSTEM_RAM
    jsize len=(*env)->GetArrayLength(env,data);
    if(!mem||addr<0||(size_t)(addr+len)>msz) return JNI_FALSE;
    (*env)->GetByteArrayRegion(env,data,0,len,(jbyte*)(mem+addr));
    return JNI_TRUE;
}
// RETRO_MEMORY_SAVE_RAM = 0
JNIEXPORT jbyteArray JNICALL Java_de_frozican_snestas_Native_getSram(JNIEnv*env,jobject thiz){
    if(!p_mem_data) return NULL;
    uint8_t*mem=p_mem_data(0); size_t msz=p_mem_size?p_mem_size(0):0;
    if(!mem||!msz) return NULL;
    jbyteArray a=(*env)->NewByteArray(env,(jsize)msz);
    (*env)->SetByteArrayRegion(env,a,0,(jsize)msz,(jbyte*)mem); return a;
}
JNIEXPORT jboolean JNICALL Java_de_frozican_snestas_Native_setSram(JNIEnv*env,jobject thiz,jbyteArray data){
    if(!p_mem_data||!data) return JNI_FALSE;
    uint8_t*mem=p_mem_data(0); size_t msz=p_mem_size?p_mem_size(0):0;
    jsize len=(*env)->GetArrayLength(env,data);
    if(!mem||!msz) return JNI_FALSE;
    size_t n=(size_t)len<msz?(size_t)len:msz;
    (*env)->GetByteArrayRegion(env,data,0,(jsize)n,(jbyte*)mem);
    return JNI_TRUE;
}
