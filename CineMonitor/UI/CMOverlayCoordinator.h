//
//  CMOverlayCoordinator.h
//  CineMonitor
//
//  Pure overlay state machine helper (contract §2.3 / §4.2, mirrors Android
//  OverlayCoordinator). Main-thread use only. I4 owns CMMonitorViewController and
//  drives view visibility/animation from the transition handler.
//
//  NOTE: CMOverlayKind is defined HERE (single definition). CMMonitorViewController.h
//  must `#import "CMOverlayCoordinator.h"` instead of re-declaring the enum.
//

#import <Foundation/Foundation.h>

NS_ASSUME_NONNULL_BEGIN

typedef NS_ENUM(NSInteger, CMOverlayKind) {
    CMOverlayKindNone = 0,
    CMOverlayKindParamEditor,
    CMOverlayKindMiniConfig,
    CMOverlayKindGuideConfig,
    CMOverlayKindCameraExtras,
    CMOverlayKindQuickSettings,
    CMOverlayKindConnectionSheet,
    CMOverlayKindDiagnostics
};

/// Immutable overlay state snapshot. Equality covers kind + slot/tool + pinVisible.
@interface CMOverlayState : NSObject <NSCopying>
@property (nonatomic, assign, readonly) CMOverlayKind kind;
@property (nonatomic, assign, readonly) NSInteger paramSlot; // valid for ParamEditor, else -1
@property (nonatomic, assign, readonly) NSInteger tool;      // valid for MiniConfig, else -1
@property (nonatomic, assign, readonly) BOOL pinVisible;    // valid for ConnectionSheet

+ (instancetype)noneState;
+ (instancetype)paramEditorStateWithSlot:(NSInteger)slot;
+ (instancetype)miniConfigStateWithTool:(NSInteger)tool;
+ (instancetype)guideConfigState;
+ (instancetype)cameraExtrasState;
+ (instancetype)quickSettingsState;
+ (instancetype)diagnosticsState;
+ (instancetype)connectionSheetStateWithPinVisible:(BOOL)pinVisible;
@end

typedef void (^CMOverlayTransitionBlock)(CMOverlayState *previous, CMOverlayState *next);

@interface CMOverlayCoordinator : NSObject

- (instancetype)initWithTransitionHandler:(nullable CMOverlayTransitionBlock)handler NS_DESIGNATED_INITIALIZER;
- (instancetype)init;

/// Called after `current` changes with (prev, next) — close prev first, then open next.
@property (nonatomic, copy, nullable) CMOverlayTransitionBlock transitionHandler;

@property (nonatomic, strong, readonly) CMOverlayState *current;
@property (nonatomic, assign, readonly) BOOL isAnyOpen;

/// Open `next`, closing the current overlay first. Opening the identical state is
/// a no-op (toggle is the caller's decision). Returns YES when a transition occurred.
- (BOOL)open:(CMOverlayState *)next;

/// Convenience: build a state for `kind` (ConnectionSheet always pinVisible=NO) and open it.
- (BOOL)openKind:(CMOverlayKind)kind paramSlot:(NSInteger)slot tool:(NSInteger)tool;

/// Dismiss only when the current state matches `kind`. Returns YES when changed.
- (BOOL)dismiss:(CMOverlayKind)kind;

/// Back/blank-tap ordering: PIN -> ConnectionSheet -> Diagnostics -> CameraExtras ->
/// GuideConfig -> QuickSettings -> ParamEditor -> MiniConfig. Returns YES if consumed.
- (BOOL)dismissTop;

/// Clear any open overlay (clean mode / connection switch); does not touch toasts.
- (void)dismissAll;

/// Synchronous reset without invoking transitionHandler (release / language refresh).
- (void)reset;

/// Convenience accessors derived from `current`.
- (NSInteger)activeParamSlot;        // -1 unless ParamEditor
- (NSInteger)activeMiniConfigTool;   // -1 unless MiniConfig
- (BOOL)isConnectionSheetOpen;
- (BOOL)isPinVisible;

@end

NS_ASSUME_NONNULL_END
