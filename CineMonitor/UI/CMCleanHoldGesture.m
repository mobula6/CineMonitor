#import "CMCleanHoldGesture.h"
#import "CMTheme.h"
#import <UIKit/UIGestureRecognizerSubclass.h>

static const NSTimeInterval CMHoldDuration = 0.35;

@implementation CMCleanHoldGesture {
    NSMutableArray<UITouch *> *_contacts;
    CGPoint _origins[3];
    CGPoint _target;
    CGSize _size;
    NSUInteger _armed;
    NSTimeInterval _downTime;
    CAShapeLayer *_track;
}

- (void)cancelPending {
    [NSObject cancelPreviousPerformRequestsWithTarget:self];
    _armed = 0;
    [_track removeFromSuperlayer];
    _track = nil;
}

- (void)reset {
    [self cancelPending];
    _contacts = nil;
    [super reset];
}

- (void)touchesBegan:(NSSet<UITouch *> *)touches withEvent:(UIEvent *)event {
    if (self.state != UIGestureRecognizerStatePossible) return;
    [self cancelPending];
    if (!_contacts) _contacts = [NSMutableArray arrayWithCapacity:3];
    for (UITouch *touch in touches) {
        if (_contacts.count >= 3) {
            self.state = UIGestureRecognizerStateFailed;
            return;
        }
        _origins[_contacts.count] = [touch locationInView:self.view];
        [_contacts addObject:touch];
    }
    NSUInteger count = _contacts.count;
    if (count != 1 && count != 3) return;
    _downTime = CACurrentMediaTime();
    _size = self.view.bounds.size;
    _target = _origins[0];
    if (count == 3) {
        CGFloat y = (_origins[0].y + _origins[1].y + _origins[2].y)/3;
        _target = CGPointMake(_size.width/2, _size.height*(y >= _size.height/2 ? .28 : .72));
    }
    if (!self.canBegin || !self.canBegin(count, _target)) return;
    _armed = count;
    // Avoid flashing a focus ring during taps and staggered multi-touch.
    if (count == 1) {
        [self performSelector:@selector(showRing) withObject:nil afterDelay:0.08 inModes:@[NSRunLoopCommonModes]];
    } else {
        [self showRing];
    }
    [self performSelector:@selector(fire) withObject:nil afterDelay:CMHoldDuration inModes:@[NSRunLoopCommonModes]];
}

- (void)touchesMoved:(NSSet<UITouch *> *)touches withEvent:(UIEvent *)event {
    if (self.state != UIGestureRecognizerStatePossible) return;
    for (NSUInteger i=0; i<_contacts.count; i++) {
        CGPoint p = [_contacts[i] locationInView:self.view];
        if (hypot(p.x-_origins[i].x, p.y-_origins[i].y) > 10) {
            [self cancelPending];
            self.state = UIGestureRecognizerStateFailed;
            return;
        }
    }
}

- (void)touchesEnded:(NSSet<UITouch *> *)touches withEvent:(UIEvent *)event {
    [self cancelPending];
    // UIKit can still recognize a stationary long contact as a tap on iOS 10.
    // Consume a hold outside the image without showing progress or issuing AF.
    BOOL held = _contacts.count == 1 && CACurrentMediaTime()-_downTime >= CMHoldDuration;
    self.state = self.state == UIGestureRecognizerStateBegan || held ?
        UIGestureRecognizerStateEnded : UIGestureRecognizerStateFailed;
}

- (void)touchesCancelled:(NSSet<UITouch *> *)touches withEvent:(UIEvent *)event {
    [self cancelPending];
    self.state = self.state == UIGestureRecognizerStateBegan ? UIGestureRecognizerStateCancelled : UIGestureRecognizerStateFailed;
}

- (void)fire {
    if (!_armed || self.state != UIGestureRecognizerStatePossible ||
        !CGSizeEqualToSize(_size, self.view.bounds.size) || !self.view.window.isKeyWindow ||
        [UIApplication sharedApplication].applicationState != UIApplicationStateActive) {
        [self cancelPending];
        return;
    }
    NSUInteger count = _armed;
    _armed = 0;
    self.state = UIGestureRecognizerStateBegan;
    if (self.state != UIGestureRecognizerStateBegan) return;
    CAShapeLayer *track = _track;
    _track = nil;
    if (self.commit) self.commit(count, _target);
    // Complete once, even when the fingers stay down.
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 180*NSEC_PER_MSEC), dispatch_get_main_queue(), ^{
        [CATransaction begin];
        [CATransaction setAnimationDuration:0.16];
        [CATransaction setCompletionBlock:^{ [track removeFromSuperlayer]; }];
        track.opacity = 0;
        [CATransaction commit];
    });
}

- (void)showRing {
    if (!_armed) return;
    BOOL record = _armed == 3;
    _track = [CAShapeLayer layer];
    _track.bounds = CGRectMake(0,0,68,68);
    _track.position = _target;
    _track.path = [UIBezierPath bezierPathWithArcCenter:CGPointMake(34,34) radius:30
                                         startAngle:-M_PI_2 endAngle:M_PI*1.5 clockwise:YES].CGPath;
    _track.fillColor = [UIColor clearColor].CGColor;
    _track.strokeColor = [UIColor colorWithWhite:0 alpha:0.6].CGColor;
    _track.lineWidth = 5;
    CAShapeLayer *progress = [CAShapeLayer layer];
    progress.frame = _track.bounds;
    progress.path = _track.path;
    progress.fillColor = _track.fillColor;
    progress.strokeColor = [UIColor whiteColor].CGColor;
    progress.lineWidth = 2.5;
    [_track addSublayer:progress];
    if (record) {
        CAShapeLayer *core = [CAShapeLayer layer];
        core.path = (self.stopping ? [UIBezierPath bezierPathWithRoundedRect:CGRectMake(22,22,24,24) cornerRadius:4]
                                  : [UIBezierPath bezierPathWithOvalInRect:CGRectMake(16,16,36,36)]).CGPath;
        core.fillColor = [CMTheme recordRedColor].CGColor;
        [_track addSublayer:core];
    }
    [self.view.layer addSublayer:_track];
    CABasicAnimation *fill = [CABasicAnimation animationWithKeyPath:@"strokeEnd"];
    fill.fromValue = @0;
    fill.toValue = @1;
    fill.duration = CMHoldDuration - (record ? 0 : 0.08);
    [progress addAnimation:fill forKey:@"hold"];
}
@end
