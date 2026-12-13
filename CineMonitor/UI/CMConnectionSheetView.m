//
//  CMConnectionSheetView.m
//  CineMonitor
//

#import "CMConnectionSheetView.h"
#import "CMTheme.h"
#import "CMVectorIcons.h"
#import "CMLocalization.h"
#import <Security/Security.h>
#import <ifaddrs.h>
#import <arpa/inet.h>

@implementation CMDiscoveredCameraItem
@end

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
    _connectBadge.textColor = [CMTheme canvasBlackColor];
    _connectBadge.backgroundColor = [CMTheme paramAmberColor];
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

- (void)configureWithItem:(CMDiscoveredCameraItem *)item {
    _statusDot.backgroundColor = item.online ? [CMTheme safeGreenColor] : [CMTheme textDisabledColor];
    _nameLabel.text = item.name.length ? item.name : item.host;
    _connectBadge.text = CML(@"conn.connect_badge");
    NSString *pairedTag = item.previouslyPaired ? CML(@"conn.paired_tag") : @"";
    NSString *lastHost = [CMConnectionSheetView lastConnectedCameraHost];
    NSString *lastTag = (lastHost.length && [lastHost isEqualToString:item.host]) ? CML(@"conn.last_connected_tag") : @"";
    _addrLabel.text = [NSString stringWithFormat:@"%@:%u%@%@", item.host, (unsigned)item.port, pairedTag, lastTag];
}

@end

#pragma mark - CMConnectionSheetView

@interface CMConnectionSheetView () <UITableViewDataSource, UITableViewDelegate, UITextFieldDelegate>
@property (nonatomic, strong) UIView *panelView;
@property (nonatomic, strong) UILabel *headerTitle;
@property (nonatomic, strong) UIButton *refreshButton;
@property (nonatomic, strong) UIButton *closeButton;
@property (nonatomic, strong) UIView *headerDivider;

// Left column: Bonjour table
@property (nonatomic, strong) UILabel *bonjourLabel;
@property (nonatomic, strong) UITableView *tableView;
@property (nonatomic, strong) UILabel *emptyLabel;
@property (nonatomic, strong) NSArray<CMDiscoveredCameraItem *> *cameras;

// Right column: Manual IP + Diagnostics
@property (nonatomic, strong) UIView *columnDivider;
@property (nonatomic, strong) UILabel *manualLabel;
@property (nonatomic, strong) UITextField *hostField;
@property (nonatomic, strong) UITextField *portField;
@property (nonatomic, strong) UIButton *manualConnectButton;
@property (nonatomic, strong) UIView *errorBanner;
@property (nonatomic, strong) UILabel *errorBannerLabel;
@property (nonatomic, strong) UIButton *retryButton;
@property (nonatomic, strong) UIButton *repairButton;
@property (nonatomic, strong) UILabel *diagLabel;
@property (nonatomic, copy, nullable) NSString *failedHost;
@property (nonatomic, assign) uint16_t failedPort;
@property (nonatomic, copy, nullable) NSString *failedDeviceName;

// PIN Modal overlay
@property (nonatomic, strong) UIView *pinBackdrop;
@property (nonatomic, strong) UIView *pinDialog;
@property (nonatomic, strong) UILabel *pinTitleLabel;
@property (nonatomic, strong) UILabel *pinErrorLabel;
@property (nonatomic, strong) UITextField *pinField;
@property (nonatomic, strong) UIButton *pinCancelButton;
@property (nonatomic, strong) UIButton *pinSubmitButton;

@property (nonatomic, copy, nullable) NSString *pendingPINHost;
@property (nonatomic, assign) uint16_t pendingPINPort;
@property (nonatomic, copy, nullable) NSString *pendingPINDeviceName;
@end

@implementation CMConnectionSheetView

static NSString * const kCMKeychainService = @"com.cinemonitor.camera.pin";

- (instancetype)initWithFrame:(CGRect)frame {
    self = [super initWithFrame:frame];
    if (!self) return nil;
    self.backgroundColor = [UIColor colorWithWhite:0.0 alpha:0.78];
    _cameras = @[];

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

    _refreshButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _refreshButton.backgroundColor = [CMTheme surfaceColor];
    _refreshButton.layer.cornerRadius = 3.0;
    _refreshButton.layer.borderWidth = kCMHairlineWidth;
    _refreshButton.layer.borderColor = [CMTheme hairlineColor].CGColor;
    _refreshButton.titleLabel.font = [CMTheme toolLabelFont];
    [_refreshButton setTitle:CML(@"conn.scan") forState:UIControlStateNormal];
    [_refreshButton setTitleColor:[CMTheme assistCyanColor] forState:UIControlStateNormal];
    [_refreshButton addTarget:self action:@selector(handleRefreshTap) forControlEvents:UIControlEventTouchUpInside];
    [_panelView addSubview:_refreshButton];

    _closeButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _closeButton.backgroundColor = [CMTheme surfaceColor];
    _closeButton.layer.cornerRadius = 3.0;
    _closeButton.layer.borderWidth = kCMHairlineWidth;
    _closeButton.layer.borderColor = [CMTheme hairlineColor].CGColor;
    _closeButton.titleLabel.font = [CMTheme toolLabelFont];
    [_closeButton setTitle:CML(@"conn.close") forState:UIControlStateNormal];
    [_closeButton setTitleColor:[CMTheme textPrimaryColor] forState:UIControlStateNormal];
    [_closeButton addTarget:self action:@selector(handleCloseTap) forControlEvents:UIControlEventTouchUpInside];
    [_panelView addSubview:_closeButton];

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
    _emptyLabel.numberOfLines = 3;
    _emptyLabel.text = CML(@"conn.scanning_empty");
    [_panelView addSubview:_emptyLabel];

    // Right column: Manual IP + Error Banner + Diagnostics
    _columnDivider = [[UIView alloc] init];
    _columnDivider.backgroundColor = [CMTheme hairlineColor];
    [_panelView addSubview:_columnDivider];

    _manualLabel = [[UILabel alloc] init];
    _manualLabel.attributedText = [CMTheme microLabelString:CML(@"conn.manual_header") color:[CMTheme textSecondaryColor]];
    [_panelView addSubview:_manualLabel];

    _hostField = [self makeInputFieldWithPlaceholder:CML(@"conn.host_placeholder")];
    _hostField.keyboardType = UIKeyboardTypeNumbersAndPunctuation;
    NSString *lastHost = [CMConnectionSheetView lastConnectedCameraHost] ?: [[NSUserDefaults standardUserDefaults] stringForKey:@"CM_LastManualHost"];
    if (lastHost.length > 0) _hostField.text = lastHost;
    [_panelView addSubview:_hostField];

    _portField = [self makeInputFieldWithPlaceholder:CML(@"conn.port_placeholder")];
    _portField.keyboardType = UIKeyboardTypeNumberPad;
    uint16_t savedPort = [CMConnectionSheetView lastConnectedCameraPort];
    _portField.text = [NSString stringWithFormat:@"%u", (unsigned)(savedPort > 0 ? savedPort : 2222)];
    [_panelView addSubview:_portField];

    _manualConnectButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _manualConnectButton.backgroundColor = [CMTheme paramAmberColor];
    _manualConnectButton.layer.cornerRadius = 3.0;
    _manualConnectButton.titleLabel.font = [CMTheme sectionTitleFont];
    [_manualConnectButton setTitle:CML(@"conn.connect_btn") forState:UIControlStateNormal];
    [_manualConnectButton setTitleColor:[CMTheme canvasBlackColor] forState:UIControlStateNormal];
    [_manualConnectButton addTarget:self action:@selector(handleManualConnectTap) forControlEvents:UIControlEventTouchUpInside];
    [_panelView addSubview:_manualConnectButton];

    // Connection failure error banner with one-tap Retry & Re-pair
    _errorBanner = [[UIView alloc] init];
    _errorBanner.backgroundColor = [[CMTheme recordRedColor] colorWithAlphaComponent:0.16];
    _errorBanner.layer.cornerRadius = 3.0;
    _errorBanner.layer.borderColor = [[CMTheme recordRedColor] colorWithAlphaComponent:0.75].CGColor;
    _errorBanner.layer.borderWidth = 1.0;
    _errorBanner.hidden = YES;
    [_panelView addSubview:_errorBanner];

    _errorBannerLabel = [[UILabel alloc] init];
    _errorBannerLabel.font = [CMTheme telemetryFont];
    _errorBannerLabel.textColor = [CMTheme textPrimaryColor];
    _errorBannerLabel.numberOfLines = 3;
    [_errorBanner addSubview:_errorBannerLabel];

    _retryButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _retryButton.backgroundColor = [CMTheme surfaceColor];
    _retryButton.layer.cornerRadius = 3.0;
    _retryButton.layer.borderWidth = kCMHairlineWidth;
    _retryButton.layer.borderColor = [CMTheme paramAmberColor].CGColor;
    _retryButton.titleLabel.font = [CMTheme toolLabelFont];
    [_retryButton setTitle:CML(@"conn.retry_btn") forState:UIControlStateNormal];
    [_retryButton setTitleColor:[CMTheme paramAmberColor] forState:UIControlStateNormal];
    [_retryButton addTarget:self action:@selector(handleRetryTap) forControlEvents:UIControlEventTouchUpInside];
    [_errorBanner addSubview:_retryButton];

    _repairButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _repairButton.backgroundColor = [CMTheme surfaceColor];
    _repairButton.layer.cornerRadius = 3.0;
    _repairButton.layer.borderWidth = kCMHairlineWidth;
    _repairButton.layer.borderColor = [CMTheme hairlineColor].CGColor;
    _repairButton.titleLabel.font = [CMTheme toolLabelFont];
    [_repairButton setTitle:CML(@"conn.repair_btn") forState:UIControlStateNormal];
    [_repairButton setTitleColor:[CMTheme textPrimaryColor] forState:UIControlStateNormal];
    [_repairButton addTarget:self action:@selector(handleRepairTap) forControlEvents:UIControlEventTouchUpInside];
    [_errorBanner addSubview:_repairButton];

    _diagLabel = [[UILabel alloc] init];
    _diagLabel.font = [CMTheme telemetryFont];
    _diagLabel.textColor = [CMTheme textSecondaryColor];
    _diagLabel.numberOfLines = 3;
    _diagLabel.text = [NSString stringWithFormat:CML(@"conn.diag_format"), [self localWiFiIPAddress]];
    [_panelView addSubview:_diagLabel];

    [self setupPINModal];
    return self;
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
    tf.attributedPlaceholder = [[NSAttributedString alloc] initWithString:placeholder
                                                               attributes:@{NSForegroundColorAttributeName: [CMTheme textDisabledColor]}];
    tf.delegate = self;
    return tf;
}

- (void)setupPINModal {
    _pinBackdrop = [[UIView alloc] init];
    _pinBackdrop.backgroundColor = [UIColor colorWithWhite:0.0 alpha:0.75];
    _pinBackdrop.hidden = YES;
    [self addSubview:_pinBackdrop];

    _pinDialog = [[UIView alloc] init];
    _pinDialog.backgroundColor = [CMTheme chromeBgColor];
    _pinDialog.layer.cornerRadius = 4.0;
    _pinDialog.layer.borderColor = [CMTheme paramAmberColor].CGColor;
    _pinDialog.layer.borderWidth = 1.0;
    [_pinBackdrop addSubview:_pinDialog];

    _pinTitleLabel = [[UILabel alloc] init];
    _pinTitleLabel.font = [CMTheme sectionTitleFont];
    _pinTitleLabel.textColor = [CMTheme textPrimaryColor];
    _pinTitleLabel.textAlignment = NSTextAlignmentCenter;
    [_pinDialog addSubview:_pinTitleLabel];

    _pinErrorLabel = [[UILabel alloc] init];
    _pinErrorLabel.font = [CMTheme telemetryFont];
    _pinErrorLabel.textColor = [CMTheme recordRedColor];
    _pinErrorLabel.textAlignment = NSTextAlignmentCenter;
    [_pinDialog addSubview:_pinErrorLabel];

    _pinField = [self makeInputFieldWithPlaceholder:CML(@"conn.pin_placeholder")];
    _pinField.textAlignment = NSTextAlignmentCenter;
    _pinField.secureTextEntry = YES;
    _pinField.keyboardType = UIKeyboardTypeNumberPad;
    _pinField.font = [UIFont monospacedDigitSystemFontOfSize:22.0 weight:UIFontWeightSemibold];
    [_pinDialog addSubview:_pinField];

    _pinCancelButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _pinCancelButton.backgroundColor = [CMTheme surfaceColor];
    _pinCancelButton.layer.cornerRadius = 3.0;
    _pinCancelButton.titleLabel.font = [CMTheme toolLabelFont];
    [_pinCancelButton setTitle:CML(@"conn.pin_cancel") forState:UIControlStateNormal];
    [_pinCancelButton setTitleColor:[CMTheme textSecondaryColor] forState:UIControlStateNormal];
    [_pinCancelButton addTarget:self action:@selector(dismissPINPrompt) forControlEvents:UIControlEventTouchUpInside];
    [_pinDialog addSubview:_pinCancelButton];

    _pinSubmitButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _pinSubmitButton.backgroundColor = [CMTheme paramAmberColor];
    _pinSubmitButton.layer.cornerRadius = 3.0;
    _pinSubmitButton.titleLabel.font = [CMTheme toolLabelFont];
    [_pinSubmitButton setTitle:CML(@"conn.pin_submit") forState:UIControlStateNormal];
    [_pinSubmitButton setTitleColor:[CMTheme canvasBlackColor] forState:UIControlStateNormal];
    [_pinSubmitButton addTarget:self action:@selector(handlePINSubmitTap) forControlEvents:UIControlEventTouchUpInside];
    [_pinDialog addSubview:_pinSubmitButton];
}

- (void)layoutSubviews {
    [super layoutSubviews];
    CGFloat W = self.bounds.size.width;
    CGFloat H = self.bounds.size.height;

    CGFloat panelW = MIN(980.0, W - 64.0);
    CGFloat panelH = MIN(560.0, H - 96.0);
    _panelView.frame = CGRectMake((W - panelW) * 0.5, (H - panelH) * 0.5, panelW, panelH);

    // Header
    _headerTitle.frame = CGRectMake(20, 14, panelW - 220, 24);
    _refreshButton.frame = CGRectMake(panelW - 186, 12, 84, 28);
    _closeButton.frame = CGRectMake(panelW - 92, 12, 72, 28);
    _headerDivider.frame = CGRectMake(0, 52, panelW, kCMHairlineWidth);

    // Two columns (Left ~58%, Right ~42%)
    CGFloat leftW = floor(panelW * 0.58);
    CGFloat bodyY = 53.0;
    CGFloat bodyH = panelH - bodyY;

    _bonjourLabel.frame = CGRectMake(20, bodyY + 14, leftW - 40, 14);
    _tableView.frame = CGRectMake(16, bodyY + 36, leftW - 32, bodyH - 52);
    _emptyLabel.frame = _tableView.frame;

    _columnDivider.frame = CGRectMake(leftW, bodyY, kCMHairlineWidth, bodyH);

    CGFloat rx = leftW + 24.0;
    CGFloat rw = panelW - leftW - 48.0;
    _manualLabel.frame = CGRectMake(rx, bodyY + 14, rw, 14);
    _hostField.frame = CGRectMake(rx, bodyY + 38, rw, 44);
    _portField.frame = CGRectMake(rx, bodyY + 94, rw, 44);
    _manualConnectButton.frame = CGRectMake(rx, bodyY + 154, rw, 46);

    _errorBanner.frame = CGRectMake(rx, bodyY + 216, rw, 112);
    _errorBannerLabel.frame = CGRectMake(12, 10, rw - 24, 52);
    CGFloat halfBtnW = floor((rw - 34) * 0.5);
    _retryButton.frame = CGRectMake(12, 70, halfBtnW, 32);
    _repairButton.frame = CGRectMake(12 + halfBtnW + 10, 70, halfBtnW, 32);

    _diagLabel.frame = CGRectMake(rx, panelH - 72, rw, 56);

    // PIN Modal
    _pinBackdrop.frame = self.bounds;
    CGFloat dw = 360.0, dh = 216.0;
    _pinDialog.frame = CGRectMake((W - dw) * 0.5, (H - dh) * 0.42, dw, dh);
    _pinTitleLabel.frame = CGRectMake(16, 18, dw - 32, 22);
    _pinErrorLabel.frame = CGRectMake(16, 44, dw - 32, 18);
    _pinField.frame = CGRectMake(28, 70, dw - 56, 48);
    _pinCancelButton.frame = CGRectMake(28, 142, (dw - 68) * 0.45, 42);
    _pinSubmitButton.frame = CGRectMake(CGRectGetMaxX(_pinCancelButton.frame) + 12, 142, (dw - 68) * 0.55, 42);
}

#pragma mark - Public Methods

- (void)updateDiscoveredCameras:(NSArray<CMDiscoveredCameraItem *> *)cameras {
    _cameras = [cameras copy] ?: @[];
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
    [_pinField becomeFirstResponder];
}

- (void)notifyPINAuthFailedWithMessage:(NSString *)message {
    _pinErrorLabel.text = message.length ? message : CML(@"conn.pin_invalid");
    _pinField.text = @"";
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
    _errorBannerLabel.text = [NSString stringWithFormat:CML(@"toast.conn_failed"), reason.length ? reason : @"--"];
    _errorBanner.hidden = NO;
}

- (void)clearConnectionError {
    _errorBanner.hidden = YES;
}

- (void)reloadLocalizedStrings {
    _headerTitle.text = CML(@"conn.title");
    [_refreshButton setTitle:CML(@"conn.scan") forState:UIControlStateNormal];
    [_closeButton setTitle:CML(@"conn.close") forState:UIControlStateNormal];
    _bonjourLabel.attributedText = [CMTheme microLabelString:CML(@"conn.discovered_header") color:[CMTheme textSecondaryColor]];
    _emptyLabel.text = CML(@"conn.scanning_empty");
    _manualLabel.attributedText = [CMTheme microLabelString:CML(@"conn.manual_header") color:[CMTheme textSecondaryColor]];
    [_manualConnectButton setTitle:CML(@"conn.connect_btn") forState:UIControlStateNormal];
    [_retryButton setTitle:CML(@"conn.retry_btn") forState:UIControlStateNormal];
    [_repairButton setTitle:CML(@"conn.repair_btn") forState:UIControlStateNormal];
    [_pinCancelButton setTitle:CML(@"conn.pin_cancel") forState:UIControlStateNormal];
    [_pinSubmitButton setTitle:CML(@"conn.pin_submit") forState:UIControlStateNormal];
    _diagLabel.text = [NSString stringWithFormat:CML(@"conn.diag_format"), [self localWiFiIPAddress]];
    [_tableView reloadData];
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
    [self endEditing:YES];
    if ([self.delegate respondsToSelector:@selector(connectionSheetDidDismiss:)]) {
        [self.delegate connectionSheetDidDismiss:self];
    }
}

- (void)handleManualConnectTap {
    [self endEditing:YES];
    NSString *host = [_hostField.text stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]];
    if (host.length == 0) return;
    NSInteger portInt = [_portField.text integerValue];
    uint16_t port = (portInt > 0 && portInt <= 65535) ? (uint16_t)portInt : 2222;
    [[NSUserDefaults standardUserDefaults] setObject:host forKey:@"CM_LastManualHost"];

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
    [CMConnectionSheetView savePIN:pin forHost:_pendingPINHost];
    [_pinField resignFirstResponder];
    if ([self.delegate respondsToSelector:@selector(connectionSheet:didRequestConnectHost:port:deviceName:pin:)]) {
        [self.delegate connectionSheet:self
                 didRequestConnectHost:_pendingPINHost
                                  port:_pendingPINPort
                            deviceName:_pendingPINDeviceName
                                   pin:pin];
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

#pragma mark - Keychain & Last Camera Persistence

+ (void)savePIN:(NSString *)pin forHost:(NSString *)host {
    if (pin.length == 0 || host.length == 0) return;
    NSData *data = [pin dataUsingEncoding:NSUTF8StringEncoding];
    NSDictionary *query = @{
        (__bridge id)kSecClass: (__bridge id)kSecClassGenericPassword,
        (__bridge id)kSecAttrService: kCMKeychainService,
        (__bridge id)kSecAttrAccount: host
    };
    SecItemDelete((__bridge CFDictionaryRef)query);
    NSMutableDictionary *attrs = [query mutableCopy];
    attrs[(__bridge id)kSecValueData] = data;
    SecItemAdd((__bridge CFDictionaryRef)attrs, NULL);
}

+ (nullable NSString *)savedPINForHost:(NSString *)host {
    if (host.length == 0) return nil;
    NSDictionary *query = @{
        (__bridge id)kSecClass: (__bridge id)kSecClassGenericPassword,
        (__bridge id)kSecAttrService: kCMKeychainService,
        (__bridge id)kSecAttrAccount: host,
        (__bridge id)kSecReturnData: @YES,
        (__bridge id)kSecMatchLimit: (__bridge id)kSecMatchLimitOne
    };
    CFTypeRef result = NULL;
    OSStatus status = SecItemCopyMatching((__bridge CFDictionaryRef)query, &result);
    if (status == errSecSuccess && result) {
        NSData *data = (__bridge_transfer NSData *)result;
        return [[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding];
    }
    return nil;
}

+ (void)deletePINForHost:(NSString *)host {
    if (host.length == 0) return;
    NSDictionary *query = @{
        (__bridge id)kSecClass: (__bridge id)kSecClassGenericPassword,
        (__bridge id)kSecAttrService: kCMKeychainService,
        (__bridge id)kSecAttrAccount: host
    };
    SecItemDelete((__bridge CFDictionaryRef)query);
}

+ (void)saveLastConnectedCameraHost:(NSString *)host port:(uint16_t)port deviceName:(NSString *)name {
    if (host.length == 0) return;
    NSUserDefaults *ud = [NSUserDefaults standardUserDefaults];
    [ud setObject:host forKey:@"CM_LastCameraHost"];
    [ud setInteger:(NSInteger)(port > 0 ? port : 2222) forKey:@"CM_LastCameraPort"];
    if (name.length > 0) [ud setObject:name forKey:@"CM_LastCameraName"];
}

+ (nullable NSString *)lastConnectedCameraHost {
    return [[NSUserDefaults standardUserDefaults] stringForKey:@"CM_LastCameraHost"];
}

+ (uint16_t)lastConnectedCameraPort {
    NSInteger p = [[NSUserDefaults standardUserDefaults] integerForKey:@"CM_LastCameraPort"];
    return (p > 0 && p <= 65535) ? (uint16_t)p : 2222;
}

+ (nullable NSString *)lastConnectedCameraName {
    return [[NSUserDefaults standardUserDefaults] stringForKey:@"CM_LastCameraName"];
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
