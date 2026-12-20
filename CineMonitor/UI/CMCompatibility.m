//
//  CMCompatibility.m
//  CineMonitor
//

#import "CMCompatibility.h"
#import <objc/runtime.h>
#import <objc/message.h>
#import <sys/utsname.h>
#import <sys/sysctl.h>
#import <unistd.h>

static NSString *CMSysctlString(const char *name) {
    size_t size = 0;
    if (sysctlbyname(name, NULL, &size, NULL, 0) != 0 || size == 0) return nil;
    char *buf = (char *)malloc(size + 1);
    if (!buf) return nil;
    NSString *out = nil;
    if (sysctlbyname(name, buf, &size, NULL, 0) == 0) {
        buf[size] = '\0';
        out = [NSString stringWithUTF8String:buf];
    }
    free(buf);
    return (out.length > 0) ? out : nil;
}

BOOL CMClassAvailable(NSString *className) {
    if (className.length == 0) return NO;
    return NSClassFromString(className) != Nil;
}

BOOL CMRespondsToSelector(id obj, SEL sel) {
    if (obj == nil || sel == NULL) return NO;
    return [obj respondsToSelector:sel];
}

BOOL CMSendBoolIfResponds(id obj, SEL sel) {
    if (!CMRespondsToSelector(obj, sel)) return NO;
    typedef BOOL (*CMMsgSendBoolFn)(id, SEL);
    CMMsgSendBoolFn fn = (CMMsgSendBoolFn)(void *)objc_msgSend;
    return fn(obj, sel) ? YES : NO;
}

BOOL CMIOSAtLeast(NSInteger majorVersion) {
    NSOperatingSystemVersion v = [[NSProcessInfo processInfo] operatingSystemVersion];
    return (NSInteger)v.majorVersion >= majorVersion;
}

NSInteger CMMajorSystemVersion(void) {
    NSOperatingSystemVersion v = [[NSProcessInfo processInfo] operatingSystemVersion];
    return (NSInteger)v.majorVersion;
}

BOOL CMSafeAreaAPIAvailable(void) {
    static BOOL sAvailable = NO;
    static dispatch_once_t onceToken;
    dispatch_once(&onceToken, ^{
        sAvailable = [UIView instancesRespondToSelector:NSSelectorFromString(@"safeAreaInsets")];
    });
    return sAvailable;
}

BOOL CMDocumentPickerNewAPIAvailable(void) {
    if (!CMIOSAtLeast(14)) return NO;
    return [UIDocumentPickerViewController instancesRespondToSelector:NSSelectorFromString(@"initForOpeningContentTypes:")];
}

BOOL CMUIViewPropertyAnimatorAvailable(void) {
    return CMClassAvailable(@"UIViewPropertyAnimator");
}

BOOL CMUIStyleAPIAvailable(void) {
    static BOOL sAvailable = NO;
    static dispatch_once_t onceToken;
    dispatch_once(&onceToken, ^{
        sAvailable = [UIWindow instancesRespondToSelector:NSSelectorFromString(@"setOverrideUserInterfaceStyle:")];
    });
    return sAvailable;
}

BOOL CMLocalNetworkPermissionRequired(void) {
    return CMIOSAtLeast(14);
}

UIEdgeInsets CMSafeAreaInsetsForView(UIView *view) {
    if (view == nil) return UIEdgeInsetsZero;
    SEL sel = NSSelectorFromString(@"safeAreaInsets");
    if (![view respondsToSelector:sel]) return UIEdgeInsetsZero;
    typedef UIEdgeInsets (*CMMsgSendEdgeInsetsFn)(id, SEL);
    CMMsgSendEdgeInsetsFn fn = (CMMsgSendEdgeInsetsFn)(void *)objc_msgSend;
    return fn(view, sel);
}

BOOL CMApplyDarkInterfaceStyleIfAvailable(id windowOrController) {
    if (windowOrController == nil) return NO;
    SEL sel = NSSelectorFromString(@"setOverrideUserInterfaceStyle:");
    if (![windowOrController respondsToSelector:sel]) return NO;
    typedef void (*CMMsgSendIntegerFn)(id, SEL, NSInteger);
    CMMsgSendIntegerFn fn = (CMMsgSendIntegerFn)(void *)objc_msgSend;
    fn(windowOrController, sel, 2); // UIUserInterfaceStyleDark
    return YES;
}

// MARK: - Version strings

NSString *CMOSVersionString(void) {
    return [UIDevice currentDevice].systemVersion ?: @"--";
}

NSString *CMOSBuildString(void) {
    NSString *build = CMSysctlString("kern.osversion");
    return build ?: @"--";
}

NSString *CMDeviceModelString(void) {
    NSString *machine = CMSysctlString("hw.machine");
    if (machine) return machine;
    struct utsname info;
    if (uname(&info) == 0 && info.machine[0] != '\0') {
        NSString *m = [NSString stringWithUTF8String:info.machine];
        if (m.length > 0) return m;
    }
    return @"--";
}

NSString *CMAppVersionString(void) {
    NSBundle *bundle = [NSBundle mainBundle];
    NSString *shortVer = [bundle objectForInfoDictionaryKey:@"CFBundleShortVersionString"] ?: @"--";
    NSString *build = [bundle objectForInfoDictionaryKey:@"CFBundleVersion"] ?: @"--";
    return [NSString stringWithFormat:@"%@ (%@)", shortVer, build];
}

NSString *CMCapabilitiesString(void) {
    BOOL safeArea = CMSafeAreaAPIAvailable();
    BOOL docPicker = CMDocumentPickerNewAPIAvailable();
    BOOL uiStyle = CMUIStyleAPIAvailable();
    BOOL localNet = CMLocalNetworkPermissionRequired();
    return [NSString stringWithFormat:@"safeArea=%@;docPickerNew=%@;uiStyle=%@;localNetwork=%@",
            safeArea ? @"YES" : @"NO",
            docPicker ? @"YES" : @"NO",
            uiStyle ? @"YES" : @"NO",
            localNet ? @"Required(iOS14+)" : @"NotRequired"];
}

NSString *CMDecodeBackendString(CMDecodeBackend backend) {
    switch (backend) {
        case CMDecodeBackendHard: return @"Hard";
        case CMDecodeBackendSoft: return @"Soft";
        case CMDecodeBackendNone:
        default: return @"None";
    }
}

NSString *CMVersionSelfCheckLine(void) {
    long pageSize = sysconf(_SC_PAGESIZE);
    if (pageSize <= 0) pageSize = 4096;
    BOOL is16k = (pageSize >= 16384);
    return [NSString stringWithFormat:
            @"[COMPAT] app=%@ ios=%@ build=%@ sdkInt=%ld device=%@ page=%ld 16kb=%@ "
            @"lifecycle=Legacy AppDelegate UIWindow decode=H264:VideoToolbox(Hard)/HEVC:FFmpeg NEON(Soft) "
            @"capabilities=%@",
            CMAppVersionString(),
            CMOSVersionString(),
            CMOSBuildString(),
            (long)CMMajorSystemVersion(),
            CMDeviceModelString(),
            pageSize,
            is16k ? @"YES" : @"NO",
            CMCapabilitiesString()];
}

void CMLogVersionSelfCheck(void) {
    NSLog(@"%@", CMVersionSelfCheckLine());
}
