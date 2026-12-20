//
//  CMOverlayCoordinator.m
//  CineMonitor
//

#import "CMOverlayCoordinator.h"

@implementation CMOverlayState

- (instancetype)initWithKind:(CMOverlayKind)kind
                   paramSlot:(NSInteger)paramSlot
                        tool:(NSInteger)tool
                  pinVisible:(BOOL)pinVisible {
    self = [super init];
    if (!self) return nil;
    _kind = kind;
    _paramSlot = (kind == CMOverlayKindParamEditor) ? paramSlot : -1;
    _tool = (kind == CMOverlayKindMiniConfig) ? tool : -1;
    _pinVisible = (kind == CMOverlayKindConnectionSheet) ? pinVisible : NO;
    return self;
}

+ (instancetype)noneState {
    return [[self alloc] initWithKind:CMOverlayKindNone paramSlot:-1 tool:-1 pinVisible:NO];
}

+ (instancetype)paramEditorStateWithSlot:(NSInteger)slot {
    return [[self alloc] initWithKind:CMOverlayKindParamEditor paramSlot:slot tool:-1 pinVisible:NO];
}

+ (instancetype)miniConfigStateWithTool:(NSInteger)tool {
    return [[self alloc] initWithKind:CMOverlayKindMiniConfig paramSlot:-1 tool:tool pinVisible:NO];
}

+ (instancetype)guideConfigState {
    return [[self alloc] initWithKind:CMOverlayKindGuideConfig paramSlot:-1 tool:-1 pinVisible:NO];
}

+ (instancetype)cameraExtrasState {
    return [[self alloc] initWithKind:CMOverlayKindCameraExtras paramSlot:-1 tool:-1 pinVisible:NO];
}

+ (instancetype)quickSettingsState {
    return [[self alloc] initWithKind:CMOverlayKindQuickSettings paramSlot:-1 tool:-1 pinVisible:NO];
}

+ (instancetype)diagnosticsState {
    return [[self alloc] initWithKind:CMOverlayKindDiagnostics paramSlot:-1 tool:-1 pinVisible:NO];
}

+ (instancetype)connectionSheetStateWithPinVisible:(BOOL)pinVisible {
    return [[self alloc] initWithKind:CMOverlayKindConnectionSheet paramSlot:-1 tool:-1 pinVisible:pinVisible];
}

- (id)copyWithZone:(NSZone *)zone {
    return [[CMOverlayState allocWithZone:zone] initWithKind:self.kind
                                                   paramSlot:self.paramSlot
                                                        tool:self.tool
                                                  pinVisible:self.pinVisible];
}

- (BOOL)isEqual:(id)object {
    if (self == object) return YES;
    if (![object isKindOfClass:[CMOverlayState class]]) return NO;
    CMOverlayState *other = (CMOverlayState *)object;
    return self.kind == other.kind &&
           self.paramSlot == other.paramSlot &&
           self.tool == other.tool &&
           self.pinVisible == other.pinVisible;
}

- (NSUInteger)hash {
    return (NSUInteger)self.kind * 131u + (NSUInteger)(self.paramSlot + 7) * 17u + (NSUInteger)(self.tool + 7) * 3u + (self.pinVisible ? 1u : 0u);
}

- (NSString *)description {
    return [NSString stringWithFormat:@"<CMOverlayState kind=%ld slot=%ld tool=%ld pin=%d>",
            (long)self.kind, (long)self.paramSlot, (long)self.tool, self.pinVisible ? 1 : 0];
}

@end

@implementation CMOverlayCoordinator

- (instancetype)initWithTransitionHandler:(nullable CMOverlayTransitionBlock)handler {
    self = [super init];
    if (!self) return nil;
    _current = [CMOverlayState noneState];
    _transitionHandler = [handler copy];
    return self;
}

- (instancetype)init {
    return [self initWithTransitionHandler:nil];
}

- (BOOL)isAnyOpen {
    return self.current.kind != CMOverlayKindNone;
}

- (void)notifyTransitionFrom:(CMOverlayState *)previous to:(CMOverlayState *)next {
    CMOverlayTransitionBlock handler = self.transitionHandler;
    if (handler) handler(previous, next);
}

- (BOOL)open:(CMOverlayState *)next {
    CMOverlayState *target = next ?: [CMOverlayState noneState];
    if ([target isEqual:self.current]) return NO;
    CMOverlayState *previous = self.current;
    _current = [target copy];
    [self notifyTransitionFrom:previous to:self.current];
    return YES;
}

- (BOOL)openKind:(CMOverlayKind)kind paramSlot:(NSInteger)slot tool:(NSInteger)tool {
    CMOverlayState *state = nil;
    switch (kind) {
        case CMOverlayKindNone:          state = [CMOverlayState noneState]; break;
        case CMOverlayKindParamEditor:   state = [CMOverlayState paramEditorStateWithSlot:slot]; break;
        case CMOverlayKindMiniConfig:    state = [CMOverlayState miniConfigStateWithTool:tool]; break;
        case CMOverlayKindGuideConfig:   state = [CMOverlayState guideConfigState]; break;
        case CMOverlayKindCameraExtras:  state = [CMOverlayState cameraExtrasState]; break;
        case CMOverlayKindQuickSettings: state = [CMOverlayState quickSettingsState]; break;
        case CMOverlayKindConnectionSheet: state = [CMOverlayState connectionSheetStateWithPinVisible:NO]; break;
        case CMOverlayKindDiagnostics:   state = [CMOverlayState diagnosticsState]; break;
    }
    return [self open:state ?: [CMOverlayState noneState]];
}

- (BOOL)dismiss:(CMOverlayKind)kind {
    if (kind == CMOverlayKindNone) return NO;
    if (self.current.kind != kind) return NO;
    return [self open:[CMOverlayState noneState]];
}

- (BOOL)dismissTop {
    CMOverlayState *cur = self.current;
    if (cur.kind == CMOverlayKindNone) return NO;
    if (cur.kind == CMOverlayKindConnectionSheet && cur.pinVisible) {
        return [self open:[CMOverlayState connectionSheetStateWithPinVisible:NO]];
    }
    return [self open:[CMOverlayState noneState]];
}

- (void)dismissAll {
    if (self.current.kind == CMOverlayKindNone) return;
    [self open:[CMOverlayState noneState]];
}

- (void)reset {
    _current = [CMOverlayState noneState];
}

- (NSInteger)activeParamSlot {
    return (self.current.kind == CMOverlayKindParamEditor) ? self.current.paramSlot : -1;
}

- (NSInteger)activeMiniConfigTool {
    return (self.current.kind == CMOverlayKindMiniConfig) ? self.current.tool : -1;
}

- (BOOL)isConnectionSheetOpen {
    return self.current.kind == CMOverlayKindConnectionSheet;
}

- (BOOL)isPinVisible {
    return self.current.kind == CMOverlayKindConnectionSheet && self.current.pinVisible;
}

@end
