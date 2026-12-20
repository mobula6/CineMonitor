#import <UIKit/UIKit.h>

// Active only in clean feed. One continuous contact sequence commits at most once.
@interface CMCleanHoldGesture : UIGestureRecognizer
@property(nonatomic,copy) BOOL (^canBegin)(NSUInteger count, CGPoint location);
@property(nonatomic,copy) void (^commit)(NSUInteger count, CGPoint location);
@property(nonatomic,assign) BOOL stopping;
- (void)cancelPending;
@end
