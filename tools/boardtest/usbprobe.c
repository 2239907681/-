// 板子檢測用：在 Mac 上扮演手機 APP，經 USB 廠商介面和 S3-B 說話（協定見 touch-side/main/applink.h）。
// 每塊 S3-B 一組執行緒：每 25 ms 送 PING，每 0.5 秒送「保持編輯」（編輯模式下板子只回報按鍵，不會碰到 Mac 的游標）。
// 結果逐行印成 JSON 給 boardtest.py 讀；stdin 關閉（主程式結束）就跟著結束。用系統內建的 IOKit，不需要另外裝函式庫。
#include <CoreFoundation/CoreFoundation.h>
#include <IOKit/IOCFPlugIn.h>
#include <IOKit/IOKitLib.h>
#include <IOKit/usb/IOUSBLib.h>
#include <mach/mach_time.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define VID 0x303A
enum { PID_ANDROID = 0x4010, PID_IOS = 0x4015, PID_ROM = 0x1001 };
#include "../../touch-side/main/usb_pairs.h"
#define MAX_DEV 16

typedef IOUSBInterfaceInterface300 **itf_t;
typedef struct {
    uint64_t id;                // IORegistry 編號，每次插入都不同；0 = 空位
    io_service_t service;
    int pid;
    bool here;                  // 這一輪掃描還在
    volatile bool gone;         // 拔掉了
    volatile int threads;       // 還在跑的執行緒數，歸零才能重用這一格
    itf_t itf;
    uint8_t in, out;
} dev_t_;
static dev_t_ devs[MAX_DEV];

static uint64_t now_ms(void)
{
    static mach_timebase_info_data_t tb;
    if (!tb.denom) mach_timebase_info(&tb);
    return mach_absolute_time() * tb.numer / tb.denom / 1000000;
}

static void prop(io_service_t s, CFStringRef key, char *out, size_t n)
{
    out[0] = 0;
    CFTypeRef v = IORegistryEntryCreateCFProperty(s, key, kCFAllocatorDefault, 0);
    if (v && CFGetTypeID(v) == CFStringGetTypeID()) CFStringGetCString(v, out, n, kCFStringEncodingUTF8);
    if (v) CFRelease(v);
    for (char *p = out; *p; p++) if (*p == '"' || *p == '\\' || (unsigned char)*p < 0x20) *p = ' ';
}

static long num(io_service_t s, CFStringRef key)
{
    long r = -1;
    CFTypeRef v = IORegistryEntryCreateCFProperty(s, key, kCFAllocatorDefault, 0);
    if (v && CFGetTypeID(v) == CFNumberGetTypeID()) CFNumberGetValue(v, kCFNumberLongType, &r);
    if (v) CFRelease(v);
    return r;
}

static void *plugin(io_service_t s, CFUUIDRef type, CFUUIDRef want)
{
    IOCFPlugInInterface **p = NULL;
    SInt32 score;
    void *out = NULL;
    if (IOCreatePlugInInterfaceForService(s, type, kIOCFPlugInInterfaceID, &p, &score) != kIOReturnSuccess || !p) return NULL;
    (*p)->QueryInterface(p, CFUUIDGetUUIDBytes(want), &out);
    (*p)->Release(p);
    return out;
}

// 只有通過 CHYB 板型及模式核對的 S3-B 才可進入主動檢測。
static int identify(io_service_t service, int *mode, bool legacy, char tag[25])
{
    IOUSBDeviceInterface300 **v = plugin(service, kIOUSBDeviceUserClientTypeID, kIOUSBDeviceInterfaceID300);
    if (!v) return -1;
    uint8_t data[24] = {0};
    IOUSBDevRequestTO q = {.bmRequestType=0xC0, .bRequest=0x4E, .wLength=24, .pData=data,
        .noDataTimeout=300, .completionTimeout=500};
    IOReturn rc = (*v)->DeviceRequestTO(v, &q);
    (*v)->Release(v);
    if (rc != kIOReturnSuccess) return legacy && rc == kIOUSBPipeStalled ? 0 : -1;
    if (q.wLenDone!=24 || memcmp(data,"CHYB",4) || data[4]!=1 || data[5]!=24 ||
        data[6]!=2 || data[7]>1 || (*mode!=3 && data[7]!=*mode) || data[8]>1 || data[10] || data[11]) return -1;
    *mode=data[7];
    for (unsigned i=0;i<12;i++) snprintf(tag+2*i,3,"%02X", data[12+i]);
    return 1;
}

// 板子在 iPhone 模式：和 APP 一樣送廠商請求切回 Android，板子會自己重新開機
static void to_android(dev_t_ *d)
{
    IOUSBDeviceInterface300 **v = plugin(d->service, kIOUSBDeviceUserClientTypeID, kIOUSBDeviceInterfaceID300);
    IOReturn r = kIOReturnError;
    if (v) {
        IOUSBDevRequest q = {.bmRequestType = USBmakebmRequestType(kUSBOut, kUSBVendor, kUSBDevice), .bRequest = 0x4D};
        r = (*v)->DeviceRequest(v, &q);
        (*v)->Release(v);
    }
    printf("{\"ev\":\"switch\",\"id\":%llu,\"ok\":%s}\n", d->id, r == kIOReturnSuccess ? "true" : "false");
}

// 打開給 APP 用的廠商介面（class 0xFF）。剛插上時介面可能晚一點才出現，所以重試
static IOReturn open_itf(dev_t_ *d)
{
    IOReturn err = kIOReturnNotFound;
    for (int t = 0; t < 20 && !d->gone; t++, usleep(200000)) {
        io_iterator_t it;
        if (IORegistryEntryCreateIterator(d->service, kIOServicePlane, kIORegistryIterateRecursively, &it) != KERN_SUCCESS) continue;
        io_service_t c, found = 0;
        while ((c = IOIteratorNext(it))) {
            if (!found && IOObjectConformsTo(c, "IOUSBHostInterface") && num(c, CFSTR("bInterfaceClass")) == 0xFF) found = c;
            else IOObjectRelease(c);
        }
        IOObjectRelease(it);
        if (!found) continue;
        itf_t f = plugin(found, kIOUSBInterfaceUserClientTypeID, kIOUSBInterfaceInterfaceID300);
        IOObjectRelease(found);
        if (!f) { err = kIOReturnNoResources; continue; }
        err = (*f)->USBInterfaceOpen(f);
        if (err != kIOReturnSuccess) { (*f)->Release(f); continue; }
        UInt8 n = 0;
        (*f)->GetNumEndpoints(f, &n);
        d->in = d->out = 0;
        for (UInt8 i = 1; i <= n; i++) {
            UInt8 dir, no, type, iv;
            UInt16 max;
            if ((*f)->GetPipeProperties(f, i, &dir, &no, &type, &max, &iv) != kIOReturnSuccess || type != kUSBBulk) continue;
            if (dir == kUSBIn) d->in = i; else d->out = i;
        }
        if (d->in && d->out) { d->itf = f; return kIOReturnSuccess; }
        (*f)->USBInterfaceClose(f);
        (*f)->Release(f);
        err = kIOReturnNoDevice;
    }
    return err;
}

static void *write_loop(void *arg)
{
    dev_t_ *d = arg;
    uint64_t edit = 0;
    while (!d->gone) {
        uint8_t f[11] = {0xAB, 0xCD, 4, 0, 0};
        UInt32 n = 5;
        if (now_ms() - edit >= 500) {
            edit = now_ms();
            const uint8_t e[6] = {0xAB, 0xCD, 3, 1, 0, 1};
            memcpy(f + 5, e, 6);
            n = 11;
        }
        IOReturn r = (*d->itf)->WritePipeTO(d->itf, d->out, f, n, 300, 600);
        if (r == kIOReturnNoDevice || r == kIOReturnNotOpen) break;
        if (r != kIOReturnSuccess) (*d->itf)->ClearPipeStallBothEnds(d->itf, d->out);
        usleep(25000);
    }
    __sync_fetch_and_sub(&d->threads, 1);
    return NULL;
}

static void *read_loop(void *arg)
{
    dev_t_ *d = arg;
    IOReturn r = open_itf(d);
    if (r != kIOReturnSuccess) {
        if (!d->gone) printf("{\"ev\":\"openfail\",\"id\":%llu,\"err\":\"0x%08x\"}\n", d->id, r);
        __sync_fetch_and_sub(&d->threads, 1);
        return NULL;
    }
    printf("{\"ev\":\"open\",\"id\":%llu}\n", d->id);
    pthread_t w;
    __sync_fetch_and_add(&d->threads, 1);
    if (pthread_create(&w, NULL, write_loop, d)) { __sync_fetch_and_sub(&d->threads, 1); d->gone = true; }
    else pthread_detach(w);

    uint8_t f[5 + 1024];
    int n = 0, flags = -1;
    uint64_t sent = 0, last = now_ms(), gap = 0;
    while (!d->gone) {
        uint8_t buf[64];
        UInt32 len = sizeof buf;
        r = (*d->itf)->ReadPipe(d->itf, d->in, buf, &len);
        if (r == kIOReturnNoDevice || r == kIOReturnNotOpen || r == kIOReturnAborted) break;
        if (r != kIOReturnSuccess) { (*d->itf)->ClearPipeStallBothEnds(d->itf, d->in); n = 0; usleep(20000); continue; }
        for (UInt32 i = 0; i < len; i++) {
            uint8_t b = buf[i];
            if ((n == 0 && b != 0xAB) || (n == 1 && b != 0xCD)) { n = b == 0xAB; f[0] = b; continue; }
            f[n++] = b;
            if (n < 5) continue;
            int dl = f[3] | f[4] << 8;
            if (dl > 1024) { n = 0; continue; }
            if (n < 5 + dl) continue;
            n = 0;
            if (f[2] == 0x84 && dl >= 2) {
                uint64_t t = now_ms();
                if (t - last > gap) gap = t - last;
                last = t;
                if (f[6] != flags || t - sent >= 200) {      // 有變化馬上報，否則每 0.2 秒報一次
                    flags = f[6];
                    sent = t;
                    printf("{\"ev\":\"st\",\"id\":%llu,\"flags\":%d,\"proto\":%d,\"gap\":%llu}\n", d->id, flags, f[5], gap);
                    gap = 0;
                }
            } else if (f[2] == 0x90 && dl >= 2) {
                printf("{\"ev\":\"key\",\"id\":%llu,\"code\":%d,\"down\":%s}\n", d->id, f[5], f[6] ? "true" : "false");
            }
        }
    }
    d->gone = true;
    while (d->threads > 1) usleep(10000);           // 等寫入執行緒停了才能關介面
    (*d->itf)->USBInterfaceClose(d->itf);
    (*d->itf)->Release(d->itf);
    __sync_fetch_and_sub(&d->threads, 1);
    return NULL;
}

static void *watch_stdin(void *arg)
{
    char c;
    while (read(0, &c, 1) > 0) {}
    _exit(0);
}

int main(void)
{
    setvbuf(stdout, NULL, _IOLBF, 0);
    pthread_t t;
    pthread_create(&t, NULL, watch_stdin, NULL);
    printf("{\"ev\":\"ready\"}\n");
    while (true) {
        for (int i = 0; i < MAX_DEV; i++) devs[i].here = false;
        // 一輪只掃一次 USB 匯流排，跨模式共用 PID 的裝置只查一次。
        {
            io_iterator_t it;
            if (IOServiceGetMatchingServices(MACH_PORT_NULL,IOServiceMatching("IOUSBHostDevice"),&it) != KERN_SUCCESS) {
                usleep(150000);
                continue;
            }
            io_service_t s;
            while ((s = IOIteratorNext(it))) {
                int vid=num(s, CFSTR("idVendor")), pid=num(s, CFSTR("idProduct"));
                int mode=vid==VID && pid==PID_ROM ? 2 : usb_pair_mode(vid,pid);
                if (mode<0) { IOObjectRelease(s); continue; }
                bool original=vid==VID && (pid==PID_ANDROID || pid==PID_IOS);
                uint64_t id = 0;
                IORegistryEntryGetRegistryEntryID(s, &id);
                dev_t_ *d = NULL, *spare = NULL;
                for (int i = 0; i < MAX_DEV; i++) {
                    if (devs[i].id == id) d = &devs[i];
                    if (!devs[i].id && !spare) spare = &devs[i];
                }
                if (d) { d->here = true; IOObjectRelease(s); continue; }
                if (!spare) { IOObjectRelease(s); continue; }
                if (mode!=2 && !original) {
                    char product[64];
                    prop(s, CFSTR("USB Product Name"), product, sizeof product);
                    if (!usb_b_product(product)) { IOObjectRelease(s); continue; }
                }
                d = spare;
                memset(d, 0, sizeof *d);
                d->id = id; d->service = s; d->pid = pid; d->here = true;
                char serial[64], name[64];
                prop(s, CFSTR("USB Serial Number"), serial, sizeof serial);
                prop(s, CFSTR("USB Product Name"), name, sizeof name);
                char tag[25]={0};
                bool legacy = original && !strcmp(name,"Input Bridge") && strlen(serial)==12 &&
                              strspn(serial,"0123456789ABCDEFabcdef")==12;
                int check = mode==2 ? 0 : identify(s, &mode, legacy, tag);
                printf("{\"ev\":\"on\",\"id\":%llu,\"vid\":%d,\"pid\":%d,\"mode\":%d,\"check\":%d,\"tag\":\"%s\",\"serial\":\"%s\",\"name\":\"%s\",\"loc\":\"%08lx\"}\n",
                       id, vid, pid, mode, check, tag, serial, name, num(s, CFSTR("locationID")) & 0xFFFFFFFF);
                if (check < 0) continue;
                if (mode == 1) to_android(d);
                if (mode == 0) {
                    d->threads = 1;
                    if (pthread_create(&t, NULL, read_loop, d)) d->threads = 0; else pthread_detach(t);
                }
            }
            IOObjectRelease(it);
        }
        for (int i = 0; i < MAX_DEV; i++) {
            dev_t_ *d = &devs[i];
            if (!d->id || d->here) continue;
            if (d->service) {
                printf("{\"ev\":\"off\",\"id\":%llu}\n", d->id);
                d->gone = true;
                IOObjectRelease(d->service);
                d->service = 0;
            }
            if (!d->threads) d->id = 0;
        }
        usleep(150000);
    }
}
