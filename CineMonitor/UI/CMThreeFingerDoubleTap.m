#import "CMThreeFingerDoubleTap.h"
#import <UIKit/UIGestureRecognizerSubclass.h>

@implementation CMThreeFingerDoubleTap {
    UITouch *_points[3];
    CGPoint _origins[3];
    NSUInteger _count, _released;
    NSTimeInterval _down, _firstUp;
    CGPoint _firstCenter;
}

- (void)clearTapHistory {
    _firstUp = 0;
}

// UIKit resets after each contact sequence. Keep only the completed first tap.
- (void)reset {
    for (NSUInteger i = 0; i < _count; ++i) _points[i] = nil;
    _count = _released = 0;
    [super reset];
}

- (void)reject {
    [self clearTapHistory];
    self.state = self.state == UIGestureRecognizerStateBegan ?
        UIGestureRecognizerStateCancelled : UIGestureRecognizerStateFailed;
}

- (void)touchesBegan:(NSSet<UITouch *> *)touches withEvent:(UIEvent *)event {
    if (_released || _count + touches.count > 3) {
        [self reject];
        return;
    }
    if (!_count) {
        _down = event.timestamp;
        if (_down - _firstUp > 0.30) [self clearTapHistory];
    }
    for (UITouch *point in touches) {
        _points[_count] = point;
        _origins[_count++] = [point locationInView:self.view];
    }
    // Cancel underlying buttons as soon as all three fingers are down.
    // No action is dispatched to the monitor until the last finger lifts.
    if (_count == 3) self.state = UIGestureRecognizerStateBegan;
}

- (BOOL)withinSlop:(NSSet<UITouch *> *)touches {
    for (NSUInteger i=0; i<_count; ++i) {
        if (![touches containsObject:_points[i]]) continue;
        CGPoint p = [_points[i] locationInView:self.view];
        if (hypot(p.x-_origins[i].x, p.y-_origins[i].y) > 10) return NO;
    }
    return YES;
}

- (void)touchesMoved:(NSSet<UITouch *> *)touches withEvent:(UIEvent *)event {
    if (![self withinSlop:touches]) [self reject];
}

- (void)touchesCancelled:(NSSet<UITouch *> *)touches withEvent:(UIEvent *)event {
    [self reject];
}

- (void)touchesEnded:(NSSet<UITouch *> *)touches withEvent:(UIEvent *)event {
    if (_count != 3 || event.timestamp-_down > 0.30 || ![self withinSlop:touches]) {
        [self reject];
        return;
    }
    _released += touches.count;
    if (_released != 3) return;
    CGPoint center = CGPointMake((_origins[0].x+_origins[1].x+_origins[2].x)/3,
                                 (_origins[0].y+_origins[1].y+_origins[2].y)/3);
    if (_firstUp > 0 && hypot(center.x-_firstCenter.x,center.y-_firstCenter.y) <= 80) {
        [self clearTapHistory];
        self.state = UIGestureRecognizerStateEnded;
    } else {
        _firstUp = event.timestamp;
        _firstCenter = center;
        self.state = UIGestureRecognizerStateCancelled;
    }
}
@end
