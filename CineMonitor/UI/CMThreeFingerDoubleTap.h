#import <UIKit/UIKit.h>

/// Claims three simultaneous touches, recognizes only on the second complete lift.
@interface CMThreeFingerDoubleTap : UIGestureRecognizer
- (void)clearTapHistory;
@end
