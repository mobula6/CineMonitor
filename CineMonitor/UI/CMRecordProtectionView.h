//
//  CMRecordProtectionView.h
//  CineMonitor
//
//  Visual-only hold-to-stop protection feedback for REC controls.
//  It never sends recording commands; existing 0.35s gesture handlers remain authoritative.
//

#import <UIKit/UIKit.h>

NS_ASSUME_NONNULL_BEGIN

@interface CMRecordProtectionView : UIView

/// Red core that contracts during the hold and rebounds once the protection threshold is met.
@property (nonatomic, weak, nullable) UIView *coreView;
/// YES only when recording is active and the record safety lock is enabled.
@property (nonatomic, assign, getter=isEligible) BOOL eligible;
/// Hold duration. Defaults to 0.35s to match the existing long-press protection.
@property (nonatomic, assign) NSTimeInterval holdDuration;

- (void)beginProtection;
- (void)completeProtection;
- (void)cancelProtection;
- (void)resetProtection;

@end

NS_ASSUME_NONNULL_END
