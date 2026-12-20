//
//  CMConnectionSheetView.m
//  CineMonitor
//

#import "CMConnectionSheetView.h"
#import "CMTheme.h"
#import "CMVectorIcons.h"
#import "CMLocalization.h"
#import "CMAnimation.h"
#import "CMCompatibility.h"
#import "CMPinVault.h"
#import "CMPreferences.h"
#import <ifaddrs.h>
#import <arpa/inet.h>

@implementation CMDiscoveredCameraItem
@end

#pragma mark - Device List Cell (P1-8 press feedback)

@interface CMDeviceListCell : UITableViewCell
@property (nonatomic, strong) UIView *statusDot;
@property (nonatomic, strong) UILabel *nameLabel;
@property (nonatomic, strong) UILabel *addrLabel;
@property (nonatomic, strong) UILabel *connectBadge;
- (void)configureWithItem:(CMDiscoveredCameraItem *)item;
@end

@implementation CMDeviceListCell

- (instancetype)initWithStyle:(UITableViewCellStyle)style reuseIdentifier:(NSString *)reuseIdentifier {
    self = [super initWithStyle:style reuseIdentifier:reuseIdentifier];
    if (!self) return nil;
    self.backgroundColor = [CMTheme surfaceColor];
    self.selectionStyle = UITableViewCellSelectionStyleNone;

    _statusDot = [[UIView alloc] init];
    _statusDot.layer.cornerRadius = 4.0;
    [self.contentView addSubview:_statusDot];

    _nameLabel = [[UILabel alloc] init];
    _nameLabel.font = [UIFont systemFontOfSize:15.0 weight:UIFontWeightSemibold];
    _nameLabel.textColor = [CMTheme textPrimaryColor];
    [self.contentView addSubview:_nameLabel];

    _addrLabel = [[UILabel alloc] init];
    _addrLabel.font = [CMTheme telemetryFont];
    _addrLabel.textColor = [CMTheme textSecondaryColor];
    [self.contentView addSubview:_addrLabel];

    _connectBadge = [[UILabel alloc] init];
    _connectBadge.font = [CMTheme toolLabelFont];
    _connectBadge.textColor = [CMTheme textPrimaryColor];
    _connectBadge.backgroundColor = [CMTheme surfaceHighlightColor];
    _connectBadge.textAlignment = NSTextAlignmentCenter;
    _connectBadge.layer.cornerRadius = 3.0;
    _connectBadge.clipsToBounds = YES;
    _connectBadge.text = CML(@"conn.connect_badge");
    [self.contentView addSubview:_connectBadge];

    return self;
}

- (void)layoutSubviews {
    [super layoutSubviews];
    CGFloat w = self.contentView.bounds.size.width;
    CGFloat h = self.contentView.bounds.size.height;
    _statusDot.frame = CGRectMake(16, (h - 8) * 0.5, 8, 8);
    _nameLabel.frame = CGRectMake(34, 14, w - 140, 20);
    _addrLabel.frame = CGRectMake(34, 38, w - 140, 16);
    _connectBadge.frame = CGRectMake(w - 94, (h - 30) * 0.5, 80, 30);
}

- (void)setHighlighted:(BOOL)highlighted animated:(BOOL)animated {
    [super setHighlighted:highlighted animated:animated];
    CMAnimatePressFeedback(self.contentView, highlighted);
}

- (void)setSelected:(BOOL)selected animated:(BOOL)animated {
    [super setSelected:selected animated:animated];
    if (!selected) {
        CMAnimatePressFeedback(self.contentView, NO);
    }
}

- (void)prepareForReuse {
    [super prepareForReuse];
    self.contentView.alpha = 1.0;
    self.contentView.transform = CGAffineTransformIdentity;
    [self.contentView.layer removeAllAnimations];
}

- (void)configureWithItem:(CMDiscoveredCameraItem *)item {
    _statusDot.backgroundColor = item.online ? [CMTheme textSecondaryColor] : [CMTheme textDisabledColor];
    _nameLabel.text = item.name.length ? item.name : item.host;
    _connectBadge.text = CML(@"conn.connect_badge");
    NSString *pairedTag = item.previouslyPaired ? CML(@"conn.paired_tag") : @"";
    NSString *lastHost = [CMConnectionSheetView lastConnectedCameraHost];
    NSString *lastTag = (lastHost.length && [lastHost isEqualToString:item.host]) ? CML(@"conn.last_connected_tag") : @"";
    _addrLabel.text = [NSString stringWithFormat:@"%@:%u%@%@", item.host, (unsigned)item.port, pairedTag, lastTag];
}

@end

#pragma mark - CMConnectionSheetView

@interface CMConnectionSheetView () <UITableViewDataSource, UITableViewDelegate, UITextFieldDelegate, UIGestureRecognizerDelegate>
@property (nonatomic, strong) UIView *backdropView;
@property (nonatomic, strong) UITapGestureRecognizer *backdropTapGR;
@property (nonatomic, strong) UIView *panelView;
@property (nonatomic, strong) UILabel *headerTitle;
@property (nonatomic, strong) UIButton *refreshButton;
@property (nonatomic, strong) UIButton *closeButton;
@property (nonatomic, strong) UIButton *disconnectButton;
@property (nonatomic, assign, getter=isDisconnectAvailable) BOOL disconnectAvailable;
@property (nonatomic, strong) UIView *headerDivider;

// Left column: Bonjour table
@property (nonatomic, strong) UILabel *bonjourLabel;
@property (nonatomic, strong) UITableView *tableView;
@property (nonatomic, strong) UILabel *emptyLabel;
@property (nonatomic, strong) NSArray<CMDiscoveredCameraItem *> *cameras;

// Right column: Manual IP + Diagnostics
@property (nonatomic, strong) UIView *columnDivider;
@property (nonatomic, strong) UIScrollView *manualScrollView;
@property (nonatomic, strong) UILabel *manualLabel;
@property (nonatomic, strong) UITextField *hostField;
@property (nonatomic, strong) UITextField *portField;
@property (nonatomic, assign) BOOL manualEndpointEdited;
@property (nonatomic, strong) UIButton *manualConnectButton;
@property (nonatomic, strong) UIView *errorBanner;
@property (nonatomic, strong) UILabel *errorBannerLabel;
@property (nonatomic, strong) UIButton *retryButton;
@property (nonatomic, strong) UIButton *repairButton;
@property (nonatomic, strong) UILabel *diagLabel;
@property (nonatomic, copy, nullable) NSString *failedHost;
@property (nonatomic, assign) uint16_t failedPort;
@property (nonatomic, copy, nullable) NSString *failedDeviceName;
@property (nonatomic, copy, nullable) NSString *failedReason;

// P1-15 local network privacy hint
@property (nonatomic, strong) UILabel *localNetworkHintLabel;
@property (nonatomic, strong) UIButton *localNetworkSettingsButton;
@property (nonatomic, assign) BOOL localNetworkHintVisible;

// P1-1 Connecting loading card
@property (nonatomic, strong) UIView *connectingCard;
@property (nonatomic, strong) UIActivityIndicatorView *connectingSpinner;
@property (nonatomic, strong) UILabel *connectingTitleLabel;
@property (nonatomic, strong) UILabel *connectingTargetLabel;
@property (nonatomic, strong) UILabel *connectingStepLabel;
@property (nonatomic, strong) UILabel *connectingSlowHintLabel;
@property (nonatomic, strong) UIButton *connectingCancelButton;
@property (nonatomic, assign, readwrite) CMConnectionPhase connectionPhase;
@property (nonatomic, assign, readwrite) CMConnectionStep connectionStep;
@property (nonatomic, copy, nullable) NSString *connectingHost;
@property (nonatomic, assign) uint16_t connectingPort;
@property (nonatomic, copy, nullable) NSString *connectingDeviceName;
@property (nonatomic, assign) NSTimeInterval connectingStartTime;
@property (nonatomic, assign) NSTimeInterval connectingReportedElapsed;
@property (nonatomic, strong, nullable) NSTimer *connectingTimer;

// PIN Modal overlay
@property (nonatomic, strong) UIView *pinBackdrop;
@property (nonatomic, strong) UITapGestureRecognizer *pinBackdropTapGR;
@property (nonatomic, strong) UIView *pinDialog;
@property (nonatomic, strong) UILabel *pinTitleLabel;
@property (nonatomic, strong) UILabel *pinErrorLabel;
@property (nonatomic, strong) UITextField *pinField;
@property (nonatomic, strong) UIButton *pinCancelButton;
@property (nonatomic, strong) UIButton *pinSubmitButton;

@property (nonatomic, copy, nullable) NSString *pendingPINHost;
@property (nonatomic, assign) uint16_t pendingPINPort;
@property (nonatomic, copy, nullable) NSString *pendingPINDeviceName;
@property (nonatomic, assign) CGFloat keyboardOverlap;
@end

@implementation CMConnectionSheetView

- (instancetype)initWithFrame:(CGRect)frame {
    self = [super initWithFrame:frame];
    if (!self) return nil;
    self.backgroundColor = [UIColor clearColor];
    _cameras = @[];
    _connectionPhase = CMConnectionPhaseIdle;
    _connectionStep = CMConnectionStepNone;

    // Independent full-screen backdrop (P0-1): tap outside panel dismisses when not connecting.
    _backdropView = [[UIView alloc] init];
    _backdropView.backgroundColor = [UIColor colorWithWhite:0.0 alpha:0.78];
    [self addSubview:_backdropView];
    _backdropTapGR = [[UITapGestureRecognizer alloc] initWithTarget:self action:@selector(handleBackdropTap:)];
    _backdropTapGR.delegate = self;
    [_backdropView addGestureRecognizer:_backdropTapGR];

    _panelView = [[UIView alloc] init];
    _panelView.backgroundColor = [CMTheme chromeBgColor];
    _panelView.layer.cornerRadius = 4.0;
    _panelView.layer.borderColor = [CMTheme hairlineColor].CGColor;
    _panelView.layer.borderWidth = 1.0;
    [self addSubview:_panelView];

    _headerTitle = [[UILabel alloc] init];
    _headerTitle.font = [CMTheme sectionTitleFont];
    _headerTitle.textColor = [CMTheme textPrimaryColor];
    _headerTitle.text = CML(@"conn.title");
    [_panelView addSubview:_headerTitle];

    _refreshButton = [self makeFlatButtonWithTitle:CML(@"conn.scan")
                                       titleColor:[CMTheme selectedInkColor]
                                          bgColor:[CMTheme surfaceColor]
                                         selector:@selector(handleRefreshTap)];
    [_panelView addSubview:_refreshButton];

    _closeButton = [self makeFlatButtonWithTitle:CML(@"conn.close")
                                     titleColor:[CMTheme textPrimaryColor]
                                        bgColor:[CMTheme surfaceColor]
                                       selector:@selector(handleCloseTap)];
    [_panelView addSubview:_closeButton];
    _refreshButton.titleLabel.font = _closeButton.titleLabel.font = [CMTheme sectionTitleFont];

    _disconnectButton = [self makeFlatButtonWithTitle:CML(@"conn.disconnect_btn")
                                           titleColor:[CMTheme recordRedColor]
                                              bgColor:[CMTheme surfaceColor]
                                             selector:@selector(handleDisconnectTap)];
    _disconnectButton.titleLabel.font = [CMTheme sectionTitleFont];
    _disconnectButton.titleLabel.adjustsFontSizeToFitWidth = YES;
    _disconnectButton.titleLabel.minimumScaleFactor = 0.75;
    _disconnectButton.layer.borderColor = [[CMTheme recordRedColor] colorWithAlphaComponent:0.75].CGColor;
    _disconnectButton.hidden = YES;
    [_panelView addSubview:_disconnectButton];

    _headerDivider = [[UIView alloc] init];
    _headerDivider.backgroundColor = [CMTheme hairlineColor];
    [_panelView addSubview:_headerDivider];

    // Left column: Bonjour discovery list
    _bonjourLabel = [[UILabel alloc] init];
    _bonjourLabel.attributedText = [CMTheme microLabelString:CML(@"conn.discovered_header") color:[CMTheme textSecondaryColor]];
    [_panelView addSubview:_bonjourLabel];

    _tableView = [[UITableView alloc] initWithFrame:CGRectZero style:UITableViewStylePlain];
    _tableView.backgroundColor = [CMTheme canvasBlackColor];
    _tableView.separatorColor = [CMTheme hairlineColor];
    _tableView.rowHeight = 72.0;
    _tableView.dataSource = self;
    _tableView.delegate = self;
    _tableView.tableFooterView = [[UIView alloc] init];
    [_tableView registerClass:[CMDeviceListCell class] forCellReuseIdentifier:@"DeviceCell"];
    [_panelView addSubview:_tableView];

    _emptyLabel = [[UILabel alloc] init];
    _emptyLabel.font = [CMTheme telemetryFont];
    _emptyLabel.textColor = [CMTheme textSecondaryColor];
    _emptyLabel.textAlignment = NSTextAlignmentCenter;
    _emptyLabel.numberOfLines = 0;
    _emptyLabel.text = CML(@"conn.scanning_empty");
    [_panelView addSubview:_emptyLabel];

    // Right column: Manual IP + Error Banner + Diagnostics
    _columnDivider = [[UIView alloc] init];
    _columnDivider.backgroundColor = [CMTheme hairlineColor];
    [_panelView addSubview:_columnDivider];

    _manualScrollView = [[UIScrollView alloc] init];
    _manualScrollView.backgroundColor = [UIColor clearColor];
    _manualScrollView.showsHorizontalScrollIndicator = NO;
    _manualScrollView.showsVerticalScrollIndicator = YES;
    _manualScrollView.alwaysBounceVertical = NO;
    [_panelView addSubview:_manualScrollView];

    _manualLabel = [[UILabel alloc] init];
    _manualLabel.attributedText = [CMTheme microLabelString:CML(@"conn.manual_header") color:[CMTheme textSecondaryColor]];
    [_manualScrollView addSubview:_manualLabel];

    _hostField = [self makeInputFieldWithPlaceholder:CML(@"conn.host_placeholder")];
    _hostField.keyboardType = UIKeyboardTypeNumbersAndPunctuation;
    NSString *lastHost = [CMConnectionSheetView lastConnectedCameraHost] ?: [CMPreferences lastManualHost];
    if (lastHost.length > 0) _hostField.text = lastHost;
    _hostField.inputAccessoryView = [self makeInputAccessoryView];
    [_manualScrollView addSubview:_hostField];

    _portField = [self makeInputFieldWithPlaceholder:CML(@"conn.port_placeholder")];
    _portField.keyboardType = UIKeyboardTypeNumberPad;
    uint16_t savedPort = [CMConnectionSheetView lastConnectedCameraPort];
    _portField.text = [NSString stringWithFormat:@"%u", (unsigned)(savedPort > 0 ? savedPort : 2222)];
    _portField.inputAccessoryView = [self makeInputAccessoryView];
    [_manualScrollView addSubview:_portField];
    for (UITextField *field in @[_hostField, _portField]) {
        [field addTarget:self action:@selector(markManualEndpointEdited:) forControlEvents:UIControlEventEditingChanged];
    }

    _manualConnectButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _manualConnectButton.backgroundColor = [CMTheme surfaceHighlightColor];
    _manualConnectButton.layer.cornerRadius = 3.0;
    _manualConnectButton.titleLabel.font = [CMTheme sectionTitleFont];
    [_manualConnectButton setTitle:CML(@"conn.connect_btn") forState:UIControlStateNormal];
    [_manualConnectButton setTitleColor:[CMTheme textPrimaryColor] forState:UIControlStateNormal];
    [_manualConnectButton addTarget:self action:@selector(handleManualConnectTap) forControlEvents:UIControlEventTouchUpInside];
    CMAttachPressFeedback(_manualConnectButton);
    [_manualScrollView addSubview:_manualConnectButton];

    // Connection failure error banner with one-tap Retry & Re-pair
    _errorBanner = [[UIView alloc] init];
    _errorBanner.backgroundColor = [[CMTheme recordRedColor] colorWithAlphaComponent:0.16];
    _errorBanner.layer.cornerRadius = 3.0;
    _errorBanner.layer.borderColor = [[CMTheme recordRedColor] colorWithAlphaComponent:0.75].CGColor;
    _errorBanner.layer.borderWidth = 1.0;
    _errorBanner.hidden = YES;
    [_manualScrollView addSubview:_errorBanner];

    _errorBannerLabel = [[UILabel alloc] init];
    _errorBannerLabel.font = [CMTheme telemetryFont];
    _errorBannerLabel.textColor = [CMTheme textPrimaryColor];
    _errorBannerLabel.numberOfLines = 3;
    [_errorBanner addSubview:_errorBannerLabel];

    _retryButton = [self makeFlatButtonWithTitle:CML(@"conn.retry_btn")
                                     titleColor:[CMTheme textPrimaryColor]
                                        bgColor:[CMTheme surfaceColor]
                                       selector:@selector(handleRetryTap)];
    _retryButton.layer.borderColor = [CMTheme textPrimaryColor].CGColor;
    [_errorBanner addSubview:_retryButton];

    _repairButton = [self makeFlatButtonWithTitle:CML(@"conn.repair_btn")
                                      titleColor:[CMTheme textPrimaryColor]
                                         bgColor:[CMTheme surfaceColor]
                                        selector:@selector(handleRepairTap)];
    [_errorBanner addSubview:_repairButton];

    // Local network privacy hint (P1-15, shown only on iOS 14+ when discovery fails)
    _localNetworkHintLabel = [[UILabel alloc] init];
    _localNetworkHintLabel.font = [UIFont systemFontOfSize:10.5 weight:UIFontWeightRegular];
    _localNetworkHintLabel.textColor = [CMTheme warnOrangeColor];
    _localNetworkHintLabel.numberOfLines = 3;
    _localNetworkHintLabel.text = CML(@"conn.local_network_hint");
    _localNetworkHintLabel.hidden = YES;
    [_manualScrollView addSubview:_localNetworkHintLabel];

    _localNetworkSettingsButton = [self makeFlatButtonWithTitle:CML(@"hud.settings_button")
                                                    titleColor:[CMTheme selectedInkColor]
                                                       bgColor:[CMTheme surfaceColor]
                                                      selector:@selector(handleOpenSettingsTap)];
    _localNetworkSettingsButton.hidden = YES;
    [_manualScrollView addSubview:_localNetworkSettingsButton];

    _diagLabel = [[UILabel alloc] init];
    _diagLabel.font = [CMTheme telemetryFont];
    _diagLabel.textColor = [CMTheme textSecondaryColor];
    _diagLabel.numberOfLines = 3;
    _diagLabel.text = [NSString stringWithFormat:CML(@"conn.diag_format"), [self localWiFiIPAddress]];
    [_manualScrollView addSubview:_diagLabel];

    [self setupConnectingCard];
    [self setupPINModal];

    [[NSNotificationCenter defaultCenter] addObserver:self
                                             selector:@selector(reloadLocalizedStrings)
                                                 name:CMAppLanguageDidChangeNotification
                                               object:nil];
    [[NSNotificationCenter defaultCenter] addObserver:self
                                             selector:@selector(handleKeyboardWillChangeFrame:)
                                                 name:UIKeyboardWillChangeFrameNotification
                                               object:nil];
    [[NSNotificationCenter defaultCenter] addObserver:self
                                             selector:@selector(handleKeyboardWillHide:)
                                                 name:UIKeyboardWillHideNotification
                                               object:nil];
    return self;
}

- (void)dealloc {
    [_connectingTimer invalidate];
    _connectingTimer = nil;
    [[NSNotificationCenter defaultCenter] removeObserver:self];
}

- (UIButton *)makeFlatButtonWithTitle:(NSString *)title
                           titleColor:(UIColor *)color
                              bgColor:(UIColor *)bgColor
                             selector:(SEL)selector {
    UIButton *btn = [UIButton buttonWithType:UIButtonTypeCustom];
    btn.backgroundColor = bgColor;
    btn.layer.cornerRadius = 3.0;
    btn.layer.borderWidth = kCMHairlineWidth;
    btn.layer.borderColor = [CMTheme hairlineColor].CGColor;
    btn.titleLabel.font = [CMTheme toolLabelFont];
    [btn setTitle:title forState:UIControlStateNormal];
    [btn setTitleColor:color forState:UIControlStateNormal];
    [btn addTarget:self action:selector forControlEvents:UIControlEventTouchUpInside];
    CMAttachPressFeedback(btn);
    return btn;
}

- (UIView *)makeInputAccessoryView {
    UIToolbar *bar = [[UIToolbar alloc] initWithFrame:CGRectMake(0, 0, 320, 44)];
    bar.barStyle = UIBarStyleBlack;
    bar.translucent = NO;
    UIBarButtonItem *flex = [[UIBarButtonItem alloc] initWithBarButtonSystemItem:UIBarButtonSystemItemFlexibleSpace
                                                                          target:nil
                                                                          action:nil];
    UIBarButtonItem *done = [[UIBarButtonItem alloc] initWithTitle:CML(@"tool.guide.done")
                                                             style:UIBarButtonItemStyleDone
                                                            target:self
                                                            action:@selector(handleKeyboardDone)];
    bar.items = @[flex, done];
    return bar;
}

- (void)handleKeyboardDone {
    [self endEditing:YES];
}

- (UITextField *)makeInputFieldWithPlaceholder:(NSString *)placeholder {
    UITextField *tf = [[UITextField alloc] init];
    tf.backgroundColor = [CMTheme surfaceColor];
    tf.textColor = [CMTheme textPrimaryColor];
    tf.font = [UIFont monospacedDigitSystemFontOfSize:15.0 weight:UIFontWeightMedium];
    tf.layer.cornerRadius = 3.0;
    tf.layer.borderWidth = kCMHairlineWidth;
    tf.layer.borderColor = [CMTheme hairlineColor].CGColor;
    tf.leftView = [[UIView alloc] initWithFrame:CGRectMake(0, 0, 12, 10)];
    tf.leftViewMode = UITextFieldViewModeAlways;
    tf.autocorrectionType = UITextAutocorrectionTypeNo;
    tf.autocapitalizationType = UITextAutocapitalizationTypeNone;
    tf.returnKeyType = UIReturnKeyDone;
    tf.enablesReturnKeyAutomatically = NO;
    tf.attributedPlaceholder = [[NSAttributedString alloc] initWithString:placeholder
                                                               attributes:@{NSForegroundColorAttributeName: [CMTheme textDisabledColor]}];
    tf.delegate = self;
    return tf;
}

- (BOOL)textFieldShouldReturn:(UITextField *)textField {
    if (textField == _hostField) {
        [_portField becomeFirstResponder];
        return YES;
    }
    if (textField == _portField) {
        [textField resignFirstResponder];
        [self handleManualConnectTap];
        return YES;
    }
    if (textField == _pinField) {
        [self handlePINSubmitTap];
        return YES;
    }
    [textField resignFirstResponder];
    return YES;
}

- (CGFloat)keyboardOverlapForNotification:(NSNotification *)notification {
    NSValue *value = notification.userInfo[UIKeyboardFrameEndUserInfoKey];
    if (!value) return 0.0;
    CGRect keyboard = [value CGRectValue];
    CGRect local = [self convertRect:keyboard fromView:nil];
    if (CGRectGetMaxY(local) < self.bounds.size.height - 8.0) return 0.0;
    CGRect overlap = CGRectIntersection(self.bounds, local);
    if (CGRectIsNull(overlap) || CGRectIsInfinite(overlap)) return 0.0;
    return MAX(0.0, MIN(self.bounds.size.height, overlap.size.height));
}

- (void)handleKeyboardWillChangeFrame:(NSNotification *)notification {
    _keyboardOverlap = [self keyboardOverlapForNotification:notification];
    NSTimeInterval duration = [notification.userInfo[UIKeyboardAnimationDurationUserInfoKey] doubleValue];
    [self setNeedsLayout];
    if (duration > 0.01) {
        [UIView animateWithDuration:duration
                              delay:0.0
                            options:UIViewAnimationOptionBeginFromCurrentState | UIViewAnimationOptionCurveEaseInOut
                         animations:^{
            [self layoutIfNeeded];
        } completion:nil];
    } else {
        [self layoutIfNeeded];
    }
}

- (void)handleKeyboardWillHide:(NSNotification *)notification {
    _keyboardOverlap = 0.0;
    NSTimeInterval duration = [notification.userInfo[UIKeyboardAnimationDurationUserInfoKey] doubleValue];
    [self setNeedsLayout];
    if (duration > 0.01) {
        [UIView animateWithDuration:duration
                              delay:0.0
                            options:UIViewAnimationOptionBeginFromCurrentState | UIViewAnimationOptionCurveEaseInOut
                         animations:^{
            [self layoutIfNeeded];
        } completion:nil];
    } else {
        [self layoutIfNeeded];
    }
}

- (void)setupConnectingCard {
    _connectingCard = [[UIView alloc] init];
    _connectingCard.backgroundColor = [CMTheme surfaceColor];
    _connectingCard.layer.cornerRadius = 4.0;
    _connectingCard.layer.borderColor = [CMTheme hairlineColor].CGColor;
    _connectingCard.layer.borderWidth = 1.0;
    _connectingCard.hidden = YES;
    [_panelView addSubview:_connectingCard];

    _connectingSpinner = [[UIActivityIndicatorView alloc] initWithActivityIndicatorStyle:UIActivityIndicatorViewStyleWhiteLarge];
    _connectingSpinner.color = [CMTheme textPrimaryColor];
    _connectingSpinner.hidesWhenStopped = YES;
    [_connectingCard addSubview:_connectingSpinner];

    _connectingTitleLabel = [[UILabel alloc] init];
    _connectingTitleLabel.font = [UIFont systemFontOfSize:15.0 weight:UIFontWeightSemibold];
    _connectingTitleLabel.textColor = [CMTheme textPrimaryColor];
    _connectingTitleLabel.textAlignment = NSTextAlignmentCenter;
    _connectingTitleLabel.text = CML(@"hud.status.connecting");
    [_connectingCard addSubview:_connectingTitleLabel];

    _connectingTargetLabel = [[UILabel alloc] init];
    _connectingTargetLabel.font = [CMTheme telemetryFont];
    _connectingTargetLabel.textColor = [CMTheme textSecondaryColor];
    _connectingTargetLabel.textAlignment = NSTextAlignmentCenter;
    _connectingTargetLabel.lineBreakMode = NSLineBreakByTruncatingMiddle;
    [_connectingCard addSubview:_connectingTargetLabel];

    _connectingStepLabel = [[UILabel alloc] init];
    _connectingStepLabel.font = [UIFont monospacedDigitSystemFontOfSize:12.0 weight:UIFontWeightMedium];
    _connectingStepLabel.textColor = [CMTheme textPrimaryColor];
    _connectingStepLabel.textAlignment = NSTextAlignmentCenter;
    [_connectingCard addSubview:_connectingStepLabel];

    _connectingSlowHintLabel = [[UILabel alloc] init];
    _connectingSlowHintLabel.font = [UIFont systemFontOfSize:10.5 weight:UIFontWeightMedium];
    _connectingSlowHintLabel.textColor = [CMTheme warnOrangeColor];
    _connectingSlowHintLabel.textAlignment = NSTextAlignmentCenter;
    _connectingSlowHintLabel.numberOfLines = 2;
    _connectingSlowHintLabel.text = CML(@"conn.slow_hint");
    _connectingSlowHintLabel.hidden = YES;
    [_connectingCard addSubview:_connectingSlowHintLabel];

    _connectingCancelButton = [self makeFlatButtonWithTitle:CML(@"conn.cancel")
                                                titleColor:[CMTheme textPrimaryColor]
                                                   bgColor:[CMTheme chromeBgColor]
                                                  selector:@selector(handleConnectingCancelTap)];
    _connectingCancelButton.layer.borderColor = [[CMTheme recordRedColor] colorWithAlphaComponent:0.75].CGColor;
    [_connectingCancelButton setTitleColor:[CMTheme recordRedColor] forState:UIControlStateNormal];
    [_connectingCard addSubview:_connectingCancelButton];
}

- (void)setupPINModal {
    _pinBackdrop = [[UIView alloc] init];
    _pinBackdrop.backgroundColor = [UIColor colorWithWhite:0.0 alpha:0.75];
    _pinBackdrop.hidden = YES;
    [self addSubview:_pinBackdrop];
    _pinBackdropTapGR = [[UITapGestureRecognizer alloc] initWithTarget:self action:@selector(handlePINBackdropTap:)];
    _pinBackdropTapGR.delegate = self;
    [_pinBackdrop addGestureRecognizer:_pinBackdropTapGR];

    _pinDialog = [[UIView alloc] init];
    _pinDialog.backgroundColor = [CMTheme chromeBgColor];
    _pinDialog.layer.cornerRadius = 4.0;
    _pinDialog.layer.borderColor = [CMTheme textPrimaryColor].CGColor;
    _pinDialog.layer.borderWidth = 1.0;
    [_pinBackdrop addSubview:_pinDialog];

    _pinTitleLabel = [[UILabel alloc] init];
    _pinTitleLabel.font = [CMTheme sectionTitleFont];
    _pinTitleLabel.textColor = [CMTheme textPrimaryColor];
    _pinTitleLabel.textAlignment = NSTextAlignmentCenter;
    _pinTitleLabel.adjustsFontSizeToFitWidth = YES;
    _pinTitleLabel.minimumScaleFactor = 0.75;
    [_pinDialog addSubview:_pinTitleLabel];

    _pinErrorLabel = [[UILabel alloc] init];
    _pinErrorLabel.font = [CMTheme telemetryFont];
    _pinErrorLabel.textColor = [CMTheme recordRedColor];
    _pinErrorLabel.textAlignment = NSTextAlignmentCenter;
    _pinErrorLabel.adjustsFontSizeToFitWidth = YES;
    _pinErrorLabel.minimumScaleFactor = 0.75;
    [_pinDialog addSubview:_pinErrorLabel];

    _pinField = [self makeInputFieldWithPlaceholder:CML(@"conn.pin_placeholder")];
    _pinField.textAlignment = NSTextAlignmentCenter;
    _pinField.secureTextEntry = YES;
    _pinField.keyboardType = UIKeyboardTypeNumberPad;
    _pinField.font = [UIFont monospacedDigitSystemFontOfSize:22.0 weight:UIFontWeightSemibold];
    _pinField.inputAccessoryView = [self makeInputAccessoryView];
    [_pinDialog addSubview:_pinField];

    _pinCancelButton = [self makeFlatButtonWithTitle:CML(@"conn.pin_cancel")
                                         titleColor:[CMTheme textSecondaryColor]
                                            bgColor:[CMTheme surfaceColor]
                                           selector:@selector(handlePINCancelTap)];
    [_pinDialog addSubview:_pinCancelButton];

    _pinSubmitButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _pinSubmitButton.backgroundColor = [CMTheme surfaceHighlightColor];
    _pinSubmitButton.layer.cornerRadius = 3.0;
    _pinSubmitButton.titleLabel.font = [CMTheme toolLabelFont];
    [_pinSubmitButton setTitle:CML(@"conn.pin_submit") forState:UIControlStateNormal];
    [_pinSubmitButton setTitleColor:[CMTheme textPrimaryColor] forState:UIControlStateNormal];
    [_pinSubmitButton addTarget:self action:@selector(handlePINSubmitTap) forControlEvents:UIControlEventTouchUpInside];
    CMAttachPressFeedback(_pinSubmitButton);
    [_pinDialog addSubview:_pinSubmitButton];
}

#pragma mark - Layout

- (void)layoutSubviews {
    [super layoutSubviews];
    CGFloat W = self.bounds.size.width;
    CGFloat H = self.bounds.size.height;
    CGFloat visibleH = MAX(0.0, H - _keyboardOverlap);
    CGFloat horizontalMargin = (W < 500.0) ? 12.0 : 32.0;
    CGFloat verticalMargin = (visibleH < 500.0) ? 12.0 : 32.0;

    _backdropView.frame = self.bounds;

    CGFloat panelW = MAX(0.0, MIN(980.0, W - horizontalMargin * 2.0));
    CGFloat panelH = MAX(0.0, MIN(560.0, visibleH - verticalMargin * 2.0));
    CGFloat panelX = floor((W - panelW) * 0.5);
    CGFloat panelY = floor(MAX(verticalMargin * 0.5, (visibleH - panelH) * 0.5));
    _panelView.frame = CGRectMake(panelX, panelY, panelW, panelH);

    // Header
    BOOL compactHeader = (panelW < 520.0);
    CGFloat refreshW = compactHeader ? 86.0 : 112.0;
    CGFloat closeW = compactHeader ? 64.0 : 84.0;
    CGFloat disconnectW = compactHeader ? 68.0 : 96.0;
    CGFloat closeX = panelW - 12.0 - closeW;
    CGFloat disconnectX = closeX;
    if (_disconnectAvailable) {
        disconnectX = closeX - 6.0 - disconnectW;
        _disconnectButton.frame = CGRectMake(disconnectX, 4, disconnectW, 44);
    } else {
        _disconnectButton.frame = CGRectZero;
    }
    CGFloat refreshX = disconnectX - 6.0 - refreshW;
    _headerTitle.frame = CGRectMake(compactHeader ? 12.0 : 20.0, 14, MAX(0.0, refreshX - (compactHeader ? 18.0 : 26.0)), 24);
    _refreshButton.frame = CGRectMake(refreshX, 4, refreshW, 44);
    _closeButton.frame = CGRectMake(closeX, 4, closeW, 44);
    _headerDivider.frame = CGRectMake(0, 52, panelW, kCMHairlineWidth);

    CGFloat bodyY = 53.0;
    CGFloat bodyH = MAX(0.0, panelH - bodyY);
    BOOL singleColumn = (panelW < 620.0);

    CGFloat manualX = 0.0, manualW = 0.0, manualH = 0.0;
    if (singleColumn) {
        // Narrow windows: keep the manual-connect controls first and scrollable;
        // discovered cameras use the remaining height when available.
        manualX = 16.0;
        manualW = MAX(0.0, panelW - 32.0);
        CGFloat discoveryReserve = (bodyH >= 260.0) ? MIN(150.0, bodyH * 0.32) : 0.0;
        manualH = MAX(0.0, bodyH - discoveryReserve - (discoveryReserve > 0.0 ? 4.0 : 0.0));
        _manualScrollView.frame = CGRectMake(manualX, bodyY, manualW, manualH);
        _columnDivider.hidden = YES;

        CGFloat listY = bodyY + manualH + (discoveryReserve > 0.0 ? 4.0 : 0.0);
        _bonjourLabel.frame = discoveryReserve > 22.0 ? CGRectMake(16, listY, MAX(0.0, panelW - 32), 14) : CGRectZero;
        CGFloat listTop = listY + (discoveryReserve > 22.0 ? 18.0 : 0.0);
        CGFloat listH = MAX(0.0, bodyH - manualH - (discoveryReserve > 0.0 ? 4.0 : 0.0) - (discoveryReserve > 22.0 ? 18.0 : 0.0));
        _tableView.frame = CGRectMake(16, listTop, MAX(0.0, panelW - 32), listH);
        _emptyLabel.frame = _tableView.frame;
    } else {
        // Two columns (Left ~58%, Right ~42%)
        CGFloat leftW = floor(panelW * 0.58);
        _bonjourLabel.frame = CGRectMake(20, bodyY + 14, leftW - 40, 14);
        _tableView.frame = CGRectMake(16, bodyY + 36, leftW - 32, MAX(0.0, bodyH - 52));
        _emptyLabel.frame = _tableView.frame;
        _columnDivider.hidden = NO;
        _columnDivider.frame = CGRectMake(leftW, bodyY, kCMHairlineWidth, bodyH);
        manualX = leftW + 24.0;
        manualW = MAX(0.0, panelW - leftW - 48.0);
        manualH = bodyH;
        _manualScrollView.frame = CGRectMake(manualX, bodyY, manualW, manualH);
    }

    // Manual column content lives in a scroll view so short windows and the
    // keyboard never strand host/port/connect/error controls below the fold.
    CGFloat rw = manualW;
    _manualLabel.frame = CGRectMake(0, 14, rw, 14);
    _hostField.frame = CGRectMake(0, 38, rw, 44);
    _portField.frame = CGRectMake(0, 94, rw, 44);
    _manualConnectButton.frame = CGRectMake(0, 154, rw, 46);

    _errorBanner.frame = CGRectMake(0, 212, rw, 112);
    _errorBannerLabel.frame = CGRectMake(12, 10, MAX(0.0, rw - 24), 52);
    CGFloat halfBtnW = MAX(0.0, floor((rw - 34) * 0.5));
    _retryButton.frame = CGRectMake(12, 70, halfBtnW, 32);
    _repairButton.frame = CGRectMake(22 + halfBtnW, 70, halfBtnW, 32);

    if (_localNetworkHintVisible) {
        CGFloat hy = 330.0;
        _localNetworkHintLabel.hidden = NO;
        _localNetworkSettingsButton.hidden = NO;
        _localNetworkHintLabel.frame = CGRectMake(0, hy, MAX(0.0, rw - 92), 46);
        _localNetworkSettingsButton.frame = CGRectMake(MAX(0.0, rw - 84), hy + 2, MIN(84.0, rw), 28);
    } else {
        _localNetworkHintLabel.hidden = YES;
        _localNetworkSettingsButton.hidden = YES;
    }

    CGFloat diagY = MAX(392.0, manualH - 64.0);
    _diagLabel.frame = CGRectMake(0, diagY, rw, 52);
    _manualScrollView.contentSize = CGSizeMake(rw, diagY + 58.0);

    // Connecting card (centered in body area)
    CGFloat cw = MAX(0.0, MIN(440.0, panelW - 24.0));
    CGFloat ch = MIN(206.0, MAX(120.0, bodyH - 4.0));
    CGFloat cx = floor((panelW - cw) * 0.5);
    CGFloat cy = bodyY + MAX(0.0, floor((bodyH - ch) * 0.5));
    _connectingCard.frame = CGRectMake(cx, cy, cw, ch);
    BOOL tightConnectCard = (ch < 198.0);
    CGFloat spinnerY = tightConnectCard ? 6.0 : 14.0;
    _connectingSpinner.frame = CGRectMake(floor((cw - 37.0) * 0.5), spinnerY, 37, 37);
    _connectingTitleLabel.frame = CGRectMake(12, tightConnectCard ? 42 : 56, MAX(0.0, cw - 24), 22);
    _connectingTargetLabel.frame = CGRectMake(12, tightConnectCard ? 62 : 80, MAX(0.0, cw - 24), 16);
    _connectingStepLabel.frame = CGRectMake(12, tightConnectCard ? 78 : 101, MAX(0.0, cw - 24), 18);
    _connectingSlowHintLabel.frame = CGRectMake(12, tightConnectCard ? 94 : 121, MAX(0.0, cw - 24), 26);
    CGFloat cancelW = MIN(148.0, MAX(0.0, cw - 24.0));
    CGFloat cancelY = MAX(0.0, MIN(ch - 34.0, MAX(tightConnectCard ? 112.0 : 150.0, ch - 42.0)));
    _connectingCancelButton.frame = CGRectMake(floor((cw - cancelW) * 0.5), cancelY, cancelW, 34);

    // PIN Modal
    _pinBackdrop.frame = self.bounds;
    CGFloat dw = MAX(0.0, MIN(360.0, W - 24.0));
    CGFloat dh = MIN(216.0, MAX(120.0, visibleH - 16.0));
    CGFloat dx = floor((W - dw) * 0.5);
    CGFloat dy = (visibleH > dh + 16.0)
        ? MAX(8.0, MIN(floor((visibleH - dh) * 0.42), visibleH - dh - 8.0))
        : 8.0;
    _pinDialog.frame = CGRectMake(dx, dy, dw, dh);
    BOOL compactPIN = (dh < 186.0);
    _pinTitleLabel.frame = CGRectMake(12, compactPIN ? 4 : 18, MAX(0.0, dw - 24), compactPIN ? 18 : 22);
    _pinErrorLabel.frame = CGRectMake(12, compactPIN ? 22 : 44, MAX(0.0, dw - 24), compactPIN ? 16 : 18);
    _pinField.frame = CGRectMake(24, compactPIN ? 40 : 70, MAX(0.0, dw - 48), compactPIN ? 38 : 48);
    CGFloat pinBtnY = compactPIN ? MAX(82.0, dh - 40.0) : 142.0;
    CGFloat pinBtnsW = MAX(0.0, dw - 68.0);
    CGFloat pinCancelW = floor(pinBtnsW * 0.45);
    _pinCancelButton.frame = CGRectMake(28, pinBtnY, pinCancelW, compactPIN ? 34 : 42);
    _pinSubmitButton.frame = CGRectMake(CGRectGetMaxX(_pinCancelButton.frame) + 12, pinBtnY, MAX(0.0, pinBtnsW - pinCancelW), compactPIN ? 34 : 42);
}

#pragma mark - Step Localization

- (NSString *)localizedStepText:(CMConnectionStep)step {
    switch (step) {
        case CMConnectionStepHello:         return CML(@"conn.step.hello");
        case CMConnectionStepPIN:           return CML(@"conn.step.pin");
        case CMConnectionStepSDP:           return CML(@"conn.step.sdp");
        case CMConnectionStepICE:           return CML(@"conn.step.ice");
        case CMConnectionStepDTLS:          return CML(@"conn.step.dtls");
        case CMConnectionStepDataChannel:   return CML(@"conn.step.data_channel");
        case CMConnectionStepProtocolHello: return CML(@"conn.step.proto_hello");
        case CMConnectionStepPreview:       return CML(@"conn.step.preview");
        case CMConnectionStepWebSocket:
        case CMConnectionStepNone:
        default:                            return CML(@"conn.step.ws");
    }
}

- (void)refreshConnectingLabels {
    _connectingTitleLabel.text = CML(@"hud.status.connecting");
    NSString *name = _connectingDeviceName.length ? _connectingDeviceName : (_connectingHost.length ? _connectingHost : @"--");
    _connectingTargetLabel.text = [NSString stringWithFormat:@"%@ · %@:%u", name, _connectingHost ?: @"--", (unsigned)_connectingPort];
    _connectingStepLabel.text = [self localizedStepText:_connectionStep];
    _connectingSlowHintLabel.text = CML(@"conn.slow_hint");
    [_connectingCancelButton setTitle:CML(@"conn.cancel") forState:UIControlStateNormal];
}

#pragma mark - P1-1 Connecting State

- (BOOL)isConnectingPhase {
    return _connectionPhase == CMConnectionPhaseConnecting ||
           _connectionPhase == CMConnectionPhaseAuthenticating ||
           _connectionPhase == CMConnectionPhaseNegotiating;
}

- (void)setConnectingControlsEnabled:(BOOL)enabled {
    _tableView.userInteractionEnabled = enabled;
    _tableView.alpha = enabled ? 1.0 : 0.45;
    _emptyLabel.alpha = enabled ? 1.0 : 0.45;
    _hostField.enabled = enabled;
    _hostField.alpha = enabled ? 1.0 : 0.45;
    _portField.enabled = enabled;
    _portField.alpha = enabled ? 1.0 : 0.45;
    _manualConnectButton.enabled = enabled;
    _manualConnectButton.alpha = enabled ? 1.0 : 0.45;
    _manualLabel.alpha = enabled ? 1.0 : 0.45;
    _bonjourLabel.alpha = enabled ? 1.0 : 0.45;
    _refreshButton.enabled = enabled;
    _refreshButton.alpha = enabled ? 1.0 : 0.45;
    _closeButton.enabled = enabled;
    _closeButton.alpha = enabled ? 1.0 : 0.45;
    _retryButton.enabled = enabled;
    _retryButton.alpha = enabled ? 1.0 : 0.45;
    _repairButton.enabled = enabled;
    _repairButton.alpha = enabled ? 1.0 : 0.45;
}

- (void)startConnectingTimerIfNeeded {
    if (_connectingTimer) return;
    __weak typeof(self) weakSelf = self;
    // NSTimer block API is available on iOS 10.0+ (deployment floor).
    _connectingTimer = [NSTimer scheduledTimerWithTimeInterval:0.2
                                                       repeats:YES
                                                         block:^(NSTimer * _Nonnull timer) {
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) {
            [timer invalidate];
            return;
        }
        [s connectingTimerFired:timer];
    }];
    [[NSRunLoop mainRunLoop] addTimer:_connectingTimer forMode:NSRunLoopCommonModes];
}

- (void)stopConnectingTimer {
    [_connectingTimer invalidate];
    _connectingTimer = nil;
}

- (void)connectingTimerFired:(NSTimer *)timer {
    if (self.hidden || !self.window || ![self isConnectingPhase]) {
        [self stopConnectingTimer];
        return;
    }
    NSTimeInterval local = MAX(0.0, CACurrentMediaTime() - _connectingStartTime);
    NSTimeInterval elapsed = MAX(_connectingReportedElapsed, local);
    [self updateSlowHintForElapsed:elapsed];
}

- (void)updateSlowHintForElapsed:(NSTimeInterval)elapsed {
    BOOL show = (elapsed > kCMConnectSlowHintSec);
    // BUG-2: previous condition was inverted and never revealed the slow hint.
    if (_connectingSlowHintLabel.hidden != !show) {
        _connectingSlowHintLabel.hidden = !show;
    }
}

- (void)presentConnectingForHost:(NSString *)host port:(uint16_t)port deviceName:(NSString *)name step:(CMConnectionStep)step {
    [self endEditing:YES];
    _connectionPhase = CMConnectionPhaseConnecting;
    _connectionStep = step;
    _connectingHost = [host copy] ?: @"";
    _connectingPort = port;
    _connectingDeviceName = [name copy];
    _connectingStartTime = CACurrentMediaTime();
    _connectingReportedElapsed = 0.0;
    _failedReason = nil;
    _errorBanner.hidden = YES;

    [self refreshConnectingLabels];
    _connectingSlowHintLabel.hidden = YES;
    _connectingCard.hidden = NO;
    _connectingCard.alpha = 0.0;
    _connectingCard.transform = CGAffineTransformMakeScale(0.97, 0.97);
    [UIView animateWithDuration:kCMOverlayInSec
                          delay:0
                        options:UIViewAnimationOptionCurveEaseOut | UIViewAnimationOptionAllowUserInteraction
                     animations:^{
                         self->_connectingCard.alpha = 1.0;
                         self->_connectingCard.transform = CGAffineTransformIdentity;
                     }
                     completion:nil];
    [_connectingSpinner startAnimating];
    [self setConnectingControlsEnabled:NO];
    [self bringSubviewToFront:_pinBackdrop];
    [self startConnectingTimerIfNeeded];
    [self setNeedsLayout];
}

- (void)updateConnectingStep:(CMConnectionStep)step elapsed:(NSTimeInterval)elapsed {
    _connectionStep = step;
    if (step == CMConnectionStepHello || step == CMConnectionStepPIN) {
        if (_connectionPhase == CMConnectionPhaseIdle || _connectionPhase == CMConnectionPhaseConnecting) {
            _connectionPhase = CMConnectionPhaseAuthenticating;
        }
    } else if (step == CMConnectionStepSDP || step == CMConnectionStepICE ||
               step == CMConnectionStepDTLS || step == CMConnectionStepDataChannel ||
               step == CMConnectionStepProtocolHello || step == CMConnectionStepPreview) {
        _connectionPhase = CMConnectionPhaseNegotiating;
    }
    _connectingReportedElapsed = MAX(0.0, elapsed);
    if (_connectingCard.hidden) {
        // Defensive: step update arrived before presentConnecting — show card.
        if (_connectionPhase != CMConnectionPhaseIdle && _connectionPhase != CMConnectionPhaseError) {
            CMConnectionPhase phase = _connectionPhase;
            [self presentConnectingForHost:_connectingHost ?: @"" port:_connectingPort deviceName:_connectingDeviceName step:step];
            _connectionPhase = phase;
        }
        return;
    }
    _connectingStepLabel.text = [self localizedStepText:step];
    [self updateSlowHintForElapsed:_connectingReportedElapsed];
}

- (void)resetToIdle {
    [self stopConnectingTimer];
    BOOL wasConnecting = [self isConnectingPhase];
    _connectionPhase = CMConnectionPhaseIdle;
    _connectionStep = CMConnectionStepNone;
    _connectingHost = nil;
    _connectingPort = 0;
    _connectingDeviceName = nil;
    _connectingReportedElapsed = 0.0;
    [_connectingSpinner stopAnimating];
    _connectingCard.hidden = YES;
    _connectingCard.alpha = 1.0;
    _connectingCard.transform = CGAffineTransformIdentity;
    _connectingSlowHintLabel.hidden = YES;
    [self setConnectingControlsEnabled:YES];
    _errorBanner.hidden = YES;
    _failedReason = nil;
    // Keep the pending PIN host across an auth failure reset so Retry/PIN re-entry still works;
    // it is cleared explicitly on PIN cancel / submit flow.
    if (wasConnecting && !_pinBackdrop.hidden) {
        [self dismissPINPrompt];
    }
}

- (void)handleConnectingCancelTap {
    [self stopConnectingTimer];
    if ([self.delegate respondsToSelector:@selector(connectionSheetDidRequestCancelConnection:)]) {
        [self.delegate connectionSheetDidRequestCancelConnection:self];
    }
}

- (void)setLocalNetworkHintVisible:(BOOL)visible {
    if (_localNetworkHintVisible == visible) return;
    _localNetworkHintVisible = visible;
    _localNetworkHintLabel.hidden = !visible;
    _localNetworkSettingsButton.hidden = !visible;
    [self setNeedsLayout];
}

- (void)handleOpenSettingsTap {
    if ([self.delegate respondsToSelector:@selector(connectionSheetDidRequestOpenSettings:)]) {
        [self.delegate connectionSheetDidRequestOpenSettings:self];
    }
}

#pragma mark - Public Methods

- (void)animatePanelIn {
    CMApplyOverlayEnterAnimation(_panelView, YES);
}

- (void)setDisconnectAvailable:(BOOL)available {
    if (_disconnectAvailable == available) return;
    _disconnectAvailable = available;
    _disconnectButton.hidden = !available;
    [self setNeedsLayout];
}

- (void)markManualEndpointEdited:(UITextField *)sender {
    _manualEndpointEdited = YES;
}

- (void)updateDiscoveredCameras:(NSArray<CMDiscoveredCameraItem *> *)cameras {
    _cameras = [cameras copy] ?: @[];
    for (CMDiscoveredCameraItem *camera in _cameras) {
        if (!camera.online || !camera.port) continue;
        if (!_manualEndpointEdited && !_hostField.isFirstResponder && !_portField.isFirstResponder &&
            [camera.host isEqualToString:_hostField.text] && [camera.host isEqualToString:[CMPreferences lastCameraHost]]) {
            _portField.text = [NSString stringWithFormat:@"%u", (unsigned)camera.port];
        }
        if ([camera.host isEqualToString:_pendingPINHost] && [camera.name isEqualToString:_pendingPINDeviceName])
            _pendingPINPort = camera.port;
        if ([camera.host isEqualToString:_failedHost] && [camera.name isEqualToString:_failedDeviceName])
            _failedPort = camera.port;
    }
    _emptyLabel.hidden = (_cameras.count > 0);
    [_tableView reloadData];
}

- (void)presentPINPromptForHost:(NSString *)host port:(uint16_t)port deviceName:(NSString *)name errorMessage:(NSString *)errorMsg {
    _pendingPINHost = [host copy];
    _pendingPINPort = port;
    _pendingPINDeviceName = [name copy];
    _pinTitleLabel.text = [NSString stringWithFormat:CML(@"conn.pin_title"), name.length ? name : host];
    _pinErrorLabel.text = errorMsg ?: @"";
    _pinField.text = @"";
    _pinBackdrop.hidden = NO;
    [self setNeedsLayout];
    CMApplyOverlayEnterAnimation(_pinDialog, YES);
    [_pinField becomeFirstResponder];
}

- (void)notifyPINAuthFailedWithMessage:(NSString *)message {
    _pinErrorLabel.text = message.length ? message : CML(@"conn.pin_invalid");
    _pinField.text = @"";
    if (_pinBackdrop.hidden) {
        _pinBackdrop.hidden = NO;
        CMApplyOverlayEnterAnimation(_pinDialog, YES);
    }
    [_pinField becomeFirstResponder];
    CAKeyframeAnimation *shake = [CAKeyframeAnimation animationWithKeyPath:@"transform.translation.x"];
    shake.values = @[@(-8), @(8), @(-6), @(6), @(-3), @(3), @(0)];
    shake.duration = 0.28;
    [_pinDialog.layer addAnimation:shake forKey:@"shake"];
}

- (void)dismissPINPrompt {
    [_pinField resignFirstResponder];
    _pinBackdrop.hidden = YES;
}

- (void)showConnectionError:(NSString *)reason
                    forHost:(NSString *)host
                       port:(uint16_t)port
                 deviceName:(NSString *)name {
    _failedHost = [host copy];
    _failedPort = (port > 0) ? port : 2222;
    _failedDeviceName = [name copy];
    _failedReason = [reason copy];
    _errorBannerLabel.text = [NSString stringWithFormat:CML(@"toast.conn_failed"), reason.length ? reason : @"--"];
    _errorBanner.hidden = NO;

    // Leave connecting state so Retry / Re-pair are clickable and card does not cover the banner.
    [self stopConnectingTimer];
    _connectionPhase = CMConnectionPhaseError;
    _connectionStep = CMConnectionStepNone;
    [_connectingSpinner stopAnimating];
    _connectingCard.hidden = YES;
    [self setConnectingControlsEnabled:YES];
    [self setNeedsLayout];
    [_errorBanner.superview bringSubviewToFront:_errorBanner];
}

- (void)clearConnectionError {
    _errorBanner.hidden = YES;
    _failedReason = nil;
    if (_connectionPhase == CMConnectionPhaseError) {
        _connectionPhase = CMConnectionPhaseIdle;
    }
}

- (void)reloadLocalizedStrings {
    _headerTitle.text = CML(@"conn.title");
    [_refreshButton setTitle:CML(@"conn.scan") forState:UIControlStateNormal];
    [_closeButton setTitle:CML(@"conn.close") forState:UIControlStateNormal];
    [_disconnectButton setTitle:CML(@"conn.disconnect_btn") forState:UIControlStateNormal];
    _bonjourLabel.attributedText = [CMTheme microLabelString:CML(@"conn.discovered_header") color:[CMTheme textSecondaryColor]];
    _emptyLabel.text = CML(@"conn.scanning_empty");
    _manualLabel.attributedText = [CMTheme microLabelString:CML(@"conn.manual_header") color:[CMTheme textSecondaryColor]];
    [_manualConnectButton setTitle:CML(@"conn.connect_btn") forState:UIControlStateNormal];
    _hostField.attributedPlaceholder = [[NSAttributedString alloc] initWithString:CML(@"conn.host_placeholder")
                                                                      attributes:@{NSForegroundColorAttributeName: [CMTheme textDisabledColor]}];
    _portField.attributedPlaceholder = [[NSAttributedString alloc] initWithString:CML(@"conn.port_placeholder")
                                                                       attributes:@{NSForegroundColorAttributeName: [CMTheme textDisabledColor]}];
    [_retryButton setTitle:CML(@"conn.retry_btn") forState:UIControlStateNormal];
    [_repairButton setTitle:CML(@"conn.repair_btn") forState:UIControlStateNormal];
    [_pinCancelButton setTitle:CML(@"conn.pin_cancel") forState:UIControlStateNormal];
    [_pinSubmitButton setTitle:CML(@"conn.pin_submit") forState:UIControlStateNormal];
    _pinField.attributedPlaceholder = [[NSAttributedString alloc] initWithString:CML(@"conn.pin_placeholder")
                                                                      attributes:@{NSForegroundColorAttributeName: [CMTheme textDisabledColor]}];
    _localNetworkHintLabel.text = CML(@"conn.local_network_hint");
    [_localNetworkSettingsButton setTitle:CML(@"hud.settings_button") forState:UIControlStateNormal];
    _diagLabel.text = [NSString stringWithFormat:CML(@"conn.diag_format"), [self localWiFiIPAddress]];
    if (_failedReason.length > 0 && !_errorBanner.hidden) {
        _errorBannerLabel.text = [NSString stringWithFormat:CML(@"toast.conn_failed"), _failedReason];
    }
    if (!_connectingCard.hidden) {
        [self refreshConnectingLabels];
    }
    [_tableView reloadData];
}

#pragma mark - Gesture Recognizers (P0-1)

- (BOOL)gestureRecognizer:(UIGestureRecognizer *)gestureRecognizer shouldReceiveTouch:(UITouch *)touch {
    if (gestureRecognizer == _backdropTapGR) {
        return touch.view == _backdropView;
    }
    if (gestureRecognizer == _pinBackdropTapGR) {
        UIView *v = touch.view;
        while (v) {
            if (v == _pinDialog) return NO;
            v = v.superview;
        }
        return YES;
    }
    return YES;
}

- (void)handleBackdropTap:(UITapGestureRecognizer *)gr {
    if ([self isConnectingPhase]) {
        // Must tap Cancel explicitly while connecting.
        return;
    }
    if (_hostField.isFirstResponder || _portField.isFirstResponder || _pinField.isFirstResponder) {
        [self endEditing:YES];
        return;
    }
    [self endEditing:YES];
    if ([self.delegate respondsToSelector:@selector(connectionSheetDidDismiss:)]) {
        [self.delegate connectionSheetDidDismiss:self];
    }
}

- (void)handlePINBackdropTap:(UITapGestureRecognizer *)gr {
    if (_pinField.isFirstResponder) {
        [_pinField resignFirstResponder];
        return;
    }
    [self handlePINCancelTap];
}

#pragma mark - TableView

- (NSInteger)tableView:(UITableView *)tableView numberOfRowsInSection:(NSInteger)section {
    return (NSInteger)_cameras.count;
}

- (UITableViewCell *)tableView:(UITableView *)tableView cellForRowAtIndexPath:(NSIndexPath *)indexPath {
    CMDeviceListCell *cell = [tableView dequeueReusableCellWithIdentifier:@"DeviceCell" forIndexPath:indexPath];
    [cell configureWithItem:_cameras[(NSUInteger)indexPath.row]];
    return cell;
}

- (void)tableView:(UITableView *)tableView didSelectRowAtIndexPath:(NSIndexPath *)indexPath {
    [tableView deselectRowAtIndexPath:indexPath animated:NO];
    if ([self isConnectingPhase] || (NSUInteger)indexPath.row >= _cameras.count) return;
    [self endEditing:YES];
    CMDiscoveredCameraItem *item = _cameras[(NSUInteger)indexPath.row];
    NSString *savedPin = [CMConnectionSheetView savedPINForHost:item.host];
    if ([self.delegate respondsToSelector:@selector(connectionSheet:didRequestConnectHost:port:deviceName:pin:)]) {
        [self.delegate connectionSheet:self
                 didRequestConnectHost:item.host
                                  port:item.port
                            deviceName:item.name
                                   pin:savedPin];
    }
}

#pragma mark - Actions

- (void)handleRefreshTap {
    if ([self.delegate respondsToSelector:@selector(connectionSheetDidRequestRefreshDiscovery:)]) {
        [self.delegate connectionSheetDidRequestRefreshDiscovery:self];
    }
}

- (void)handleCloseTap {
    if ([self isConnectingPhase]) return;
    [self endEditing:YES];
    if ([self.delegate respondsToSelector:@selector(connectionSheetDidDismiss:)]) {
        [self.delegate connectionSheetDidDismiss:self];
    }
}

- (void)handleDisconnectTap {
    if ([self isConnectingPhase]) return;
    [self endEditing:YES];
    if ([self.delegate respondsToSelector:@selector(connectionSheetDidRequestDisconnect:)]) {
        [self.delegate connectionSheetDidRequestDisconnect:self];
    }
}

- (void)handleManualConnectTap {
    if ([self isConnectingPhase]) return;
    [self endEditing:YES];
    NSString *host = [_hostField.text stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]];
    if (host.length == 0) return;
    NSInteger portInt = [_portField.text integerValue];
    uint16_t port = (portInt > 0 && portInt <= 65535) ? (uint16_t)portInt : 2222;
    [CMPreferences setLastManualHost:host];

    NSString *savedPin = [CMConnectionSheetView savedPINForHost:host];
    if ([self.delegate respondsToSelector:@selector(connectionSheet:didRequestConnectHost:port:deviceName:pin:)]) {
        [self.delegate connectionSheet:self
                 didRequestConnectHost:host
                                  port:port
                            deviceName:host
                                   pin:savedPin];
    }
}

- (void)handlePINSubmitTap {
    NSString *pin = [_pinField.text stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]];
    if (pin.length == 0 || _pendingPINHost.length == 0) return;
    NSString *host = [_pendingPINHost copy];
    uint16_t port = _pendingPINPort;
    NSString *name = [_pendingPINDeviceName copy];
    // P1-1: submit immediately dismisses the PIN modal (errors re-present it).
    [self dismissPINPrompt];
    if ([self.delegate respondsToSelector:@selector(connectionSheet:didRequestConnectHost:port:deviceName:pin:)]) {
        [self.delegate connectionSheet:self
                 didRequestConnectHost:host
                                  port:port
                            deviceName:name
                                   pin:pin];
    }
}

- (void)handlePINCancelTap {
    BOOL wasConnecting = [self isConnectingPhase];
    [self dismissPINPrompt];
    _pendingPINHost = nil;
    _pendingPINDeviceName = nil;
    _pendingPINPort = 0;
    if (wasConnecting) {
        [self stopConnectingTimer];
        if ([self.delegate respondsToSelector:@selector(connectionSheetDidRequestCancelConnection:)]) {
            [self.delegate connectionSheetDidRequestCancelConnection:self];
        }
    }
}

- (void)handleRetryTap {
    if (_failedHost.length == 0) return;
    [self clearConnectionError];
    NSString *savedPin = [CMConnectionSheetView savedPINForHost:_failedHost];
    if ([self.delegate respondsToSelector:@selector(connectionSheet:didRequestConnectHost:port:deviceName:pin:)]) {
        [self.delegate connectionSheet:self
                 didRequestConnectHost:_failedHost
                                  port:_failedPort
                            deviceName:_failedDeviceName
                                   pin:savedPin];
    }
}

- (void)handleRepairTap {
    if (_failedHost.length == 0) return;
    [CMConnectionSheetView deletePINForHost:_failedHost];
    [self clearConnectionError];
    [self presentPINPromptForHost:_failedHost port:_failedPort deviceName:_failedDeviceName errorMessage:nil];
}

#pragma mark - Keychain & Last Camera Persistence (thin wrappers, contract §4.2)

+ (void)savePIN:(NSString *)pin forHost:(NSString *)host {
    if (pin.length == 0 || host.length == 0) return;
    NSError *err = nil;
    if (![CMPinVault savePIN:pin forHost:host error:&err] && err) {
        NSLog(@"[CONN] savePIN failed: %@", err.localizedDescription);
    }
}

+ (nullable NSString *)savedPINForHost:(NSString *)host {
    if (host.length == 0) return nil;
    return [CMPinVault savedPINForHost:host];
}

+ (void)deletePINForHost:(NSString *)host {
    if (host.length == 0) return;
    NSError *err = nil;
    if (![CMPinVault deletePINForHost:host error:&err] && err) {
        NSLog(@"[CONN] deletePIN failed: %@", err.localizedDescription);
    }
}

+ (void)saveLastConnectedCameraHost:(NSString *)host port:(uint16_t)port deviceName:(NSString *)name {
    if (host.length == 0) return;
    [CMPreferences saveLastCameraHost:host
                                 port:(port > 0 ? port : 2222)
                           deviceName:name
                            modelName:[CMPreferences lastCameraModelName]];
}

+ (nullable NSString *)lastConnectedCameraHost {
    return [CMPreferences lastCameraHost];
}

+ (uint16_t)lastConnectedCameraPort {
    return [CMPreferences lastCameraPort];
}

+ (nullable NSString *)lastConnectedCameraName {
    return [CMPreferences lastCameraDeviceName];
}

- (NSString *)localWiFiIPAddress {
    NSString *address = CML(@"conn.ip_unavailable");
    struct ifaddrs *interfaces = NULL;
    if (getifaddrs(&interfaces) == 0) {
        for (struct ifaddrs *curr = interfaces; curr != NULL; curr = curr->ifa_next) {
            if (!curr->ifa_addr || curr->ifa_addr->sa_family != AF_INET) continue;
            if (strcmp(curr->ifa_name, "en0") == 0) {
                char buf[INET_ADDRSTRLEN];
                struct sockaddr_in *sin = (struct sockaddr_in *)curr->ifa_addr;
                if (inet_ntop(AF_INET, &sin->sin_addr, buf, sizeof(buf))) {
                    address = [NSString stringWithUTF8String:buf];
                }
            }
        }
        freeifaddrs(interfaces);
    }
    return address;
}

@end
