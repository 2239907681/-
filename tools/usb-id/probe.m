// macOS: registry inventory and USB IN transfers only. No claim, reset or mode switch.
#include "../../touch-side/main/usb_pairs.h"
#import <Foundation/Foundation.h>
#import <IOKit/IOCFPlugIn.h>
#import <IOKit/usb/IOUSBLib.h>
typedef IOUSBDeviceInterface300 **Device;

static id prop(io_service_t s, NSString *key) {
    return CFBridgingRelease(IORegistryEntryCreateCFProperty(s, (__bridge CFStringRef)key, NULL, 0));
}

static Device client(io_service_t s) {
    IOCFPlugInInterface **p = NULL;
    SInt32 score = 0;
    Device d = NULL;
    if (IOCreatePlugInInterfaceForService(s,kIOUSBDeviceUserClientTypeID,kIOCFPlugInInterfaceID,
                                         &p,&score) == KERN_SUCCESS && p) {
        (*p)->QueryInterface(p, CFUUIDGetUUIDBytes(kIOUSBDeviceInterfaceID300), (void **)&d);
        (*p)->Release(p);
    }
    return d;
}

// Only standard GET_DESCRIPTOR and the B board's read-only CHYB inquiry.
static int readIn(Device d, BOOL board, UInt16 value, UInt16 lang, void *buf, UInt16 size) {
    IOUSBDevRequestTO q = { .bmRequestType=board ? 0xC0 : 0x80, .bRequest=board ? 0x4E : 6,
        .wValue=value, .wIndex=lang, .wLength=size, .pData=buf,
        .noDataTimeout=500, .completionTimeout=900 };
    return (*d)->DeviceRequestTO(d,&q)==kIOReturnSuccess ? (int)q.wLenDone : 0;
}

static NSString *stringAt(Device d, uint8_t idx, uint16_t lang) {
    if (!idx) return nil;
    uint8_t b[255]={0};
    int n=readIn(d,NO,0x300 | idx,lang,b,sizeof b);
    if (n<2 || b[1]!=3 || b[0]<2 || b[0]>n || b[0]%2) return nil;
    return [[NSString alloc] initWithBytes:b+2 length:b[0]-2 encoding:NSUTF16LittleEndianStringEncoding];
}

static void detail(io_service_t s, NSMutableDictionary *r) {
    r[@"manufacturer"]=prop(s,@"USB Vendor Name") ?: prop(s,@"kUSBVendorString");
    r[@"product"]=prop(s,@"USB Product Name") ?: prop(s,@"kUSBProductString");
    r[@"serial"]=prop(s,@"USB Serial Number") ?: prop(s,@"kUSBSerialNumberString");
    for (NSString *k in @[@"bcdUSB",@"bcdDevice",@"bDeviceClass",@"bDeviceSubClass",@"bDeviceProtocol"])
        r[k]=prop(s,k);
    Device d=client(s);
    if (!d) return;
    uint8_t info[24]={0}, desc[18]={0}, lang[4]={0};
    int n=readIn(d,YES,0,0,info,sizeof info);
    if (n>0 && n<=24) r[@"info"]=[[NSData dataWithBytes:info length:n] base64EncodedStringWithOptions:0];
    uint16_t language=0x0409;
    if (readIn(d,NO,0x300,0,lang,4)==4 && lang[1]==3) language=lang[2] | lang[3]<<8;
    if (readIn(d,NO,0x100,0,desc,18)==18 && desc[1]==1) {
        NSArray *keys=@[@"manufacturer",@"product",@"serial"];
        for (int i=0;i<3;i++) {
            NSString *v=stringAt(d,desc[14+i],language);
            if (v.length) r[keys[i]]=v;
        }
    }
    uint8_t cfg[1024]={0};
    if (readIn(d,NO,0x200,0,cfg,9)==9 && cfg[1]==2) {
        int len=cfg[2] | cfg[3]<<8;
        if (len>=9 && len<=(int)sizeof cfg && readIn(d,NO,0x200,0,cfg,len)==len) {
            NSMutableArray *items=[NSMutableArray array], *intervals=[NSMutableArray array];
            for (int i=0;i+2<=len && cfg[i]>=2 && i+cfg[i]<=len;i+=cfg[i]) {
                uint8_t *p=cfg+i;
                if (p[1]==4 && p[0]>=9 && !p[3]) {
                    [items addObject:@{@"num":@(p[2]),@"cls":@(p[5]),@"name":stringAt(d,p[8],language) ?: @""}];
                }
                if (p[1]==5 && p[0]>=7 && (p[3]&3)==3) [intervals addObject:@(p[6])];
            }
            r[@"interfaces"]=items;
            r[@"intervals"]=intervals;
            r[@"power"]=@(cfg[8]*2);
        }
    }
    (*d)->Release(d);
}

int main(int argc, const char **argv) {
    @autoreleasepool {
        io_iterator_t it;
        if (IOServiceGetMatchingServices(MACH_PORT_NULL,IOServiceMatching("IOUSBHostDevice"),&it)!=KERN_SUCCESS) return 1;
        BOOL com=NO,rom=NO;
        NSMutableArray *boards=[NSMutableArray array];
        io_service_t s,one=0;
        while ((s=IOIteratorNext(it))) {
            unsigned vid=[prop(s,@"idVendor") unsignedIntValue], pid=[prop(s,@"idProduct") unsignedIntValue];
            if (vid==0x1a86 && (pid==0x7523 || pid==0x55d3 || pid==0x55d4)) com=YES;
            if (vid==0x303a && pid==0x1001) rom=YES;
            if (usb_pair_mode(vid,pid)>=0) {
                NSString *product=prop(s,@"USB Product Name") ?: prop(s,@"kUSBProductString");
                if (!(vid==0x303a && (pid==0x4010 || pid==0x4015)) && !usb_b_product(product.UTF8String)) {
                    IOObjectRelease(s);
                    continue;
                }
                uint64_t idNum=0;
                IORegistryEntryGetRegistryEntryID(s,&idNum);
                [boards addObject:[@{@"key":[NSString stringWithFormat:@"%llu",idNum],
                                    @"vid":@(vid),@"pid":@(pid)} mutableCopy]];
                if (!one) { one=s; continue; }
            }
            IOObjectRelease(s);
        }
        IOObjectRelease(it);
        if (boards.count==1 && (argc==1 || ![boards[0][@"key"] isEqualToString:@(argv[1])]))
            detail(one,boards[0]);
        if (one) IOObjectRelease(one);
        NSData *out=[NSJSONSerialization dataWithJSONObject:@{@"boards":boards,@"com":@(com),@"rom":@(rom)}
                                                    options:0 error:NULL];
        if (!out) return 2;
        fwrite(out.bytes,1,out.length,stdout);
        return 0;
    }
}
