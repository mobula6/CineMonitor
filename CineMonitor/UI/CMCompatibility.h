//
//  CMCompatibility.h
//  CineMonitor
//
//  Shared runtime capability detection + version self-check (contract §4.2 / §4.3 E / §9.1).
//  Target deployment floor is iOS 10.0; every API introduced after iOS 10 must be
//  guarded here via NSClassFromString / respondsToSelector / objc_msgSend so the
//  10.3 SDK build never links against symbols absent on older systems.
//

#import <Foundation/Foundation.h>
#import <UIKit/UIKit.h>

NS_ASSUME_NONNULL_BEGIN

// Single definition of CMDecodeBackend (do NOT redeclare in other headers).
typedef NS_ENUM(NSInteger, CMDecodeBackend) {
    CMDecodeBackendNone = 0,
    CMDecodeBackendHard,
    CMDecodeBackendSoft
};

#ifndef CM_IOS_AT_LEAST
#define CM_IOS_AT_LEAST(v) ((NSProcessInfo.processInfo.operatingSystemVersion.majorVersion) >= (v))
#endif

/// YES when an Objective-C class with this name exists at runtime (e.g. UIViewPropertyAnimator).
BOOL CMClassAvailable(NSString *className);

/// Safely invoke a BOOL-returning selector only if `obj` responds to it (NO otherwise).
BOOL CMSendBoolIfResponds(id _Nullable obj, SEL _Nullable sel);

/// Logs app/iOS/build/device/page-size/lifecycle/decode-path/capability flags (NSLog).
/// Call once from AppDelegate launch and/or diagnostics ([DIAG] header path).
void CMLogVersionSelfCheck(void);

// MARK: - Capability helpers (shared by I1-I4)

BOOL CMIOSAtLeast(NSInteger majorVersion);
NSInteger CMMajorSystemVersion(void);
BOOL CMRespondsToSelector(id _Nullable obj, SEL _Nullable sel);

/// safeAreaInsets / safeAreaLayoutGuide available (iOS 11+).
BOOL CMSafeAreaAPIAvailable(void);
/// UIDocumentPickerViewController initForOpeningContentTypes: available (iOS 14+).
BOOL CMDocumentPickerNewAPIAvailable(void);
/// UIViewPropertyAnimator class present (iOS 10+; runtime-checked).
BOOL CMUIViewPropertyAnimatorAvailable(void);
/// overrideUserInterfaceStyle API available (iOS 13+).
BOOL CMUIStyleAPIAvailable(void);
/// iOS 14+ local network privacy prompt may require NSLocalNetworkUsageDescription.
BOOL CMLocalNetworkPermissionRequired(void);

/// safeAreaInsets via objc_msgSend when available; UIEdgeInsetsZero on iOS 10.
UIEdgeInsets CMSafeAreaInsetsForView(UIView * _Nullable view);
/// setOverrideUserInterfaceStyle:UIUserInterfaceStyleDark (2) when available; returns YES if applied.
BOOL CMApplyDarkInterfaceStyleIfAvailable(id _Nullable windowOrController);

// MARK: - Version strings for diagnostics

NSString *CMOSVersionString(void);   // e.g. @"10.3.3"
NSString *CMOSBuildString(void);     // e.g. @"14G60" (sysctl kern.osversion) or @"--"
NSString *CMDeviceModelString(void); // e.g. @"iPad7,3" (sysctl hw.machine)
NSString *CMAppVersionString(void);  // e.g. @"0.4.5 (9)"
/// e.g. @"safeArea=NO;docPickerNew=NO;uiStyle=NO;localNetwork=NotRequired"
NSString *CMCapabilitiesString(void);
/// e.g. @"None" / @"Hard" / @"Soft"
NSString *CMDecodeBackendString(CMDecodeBackend backend);
/// Full single-line self-check text (also emitted by CMLogVersionSelfCheck).
NSString *CMVersionSelfCheckLine(void);

NS_ASSUME_NONNULL_END
