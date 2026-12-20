//
//  CMDiagnosticsViewController.m
//  CineMonitor
//

#import "CMDiagnosticsViewController.h"
#import "CMDiagnosticLogger.h"
#import "CMTheme.h"
#import "CMLocalization.h"
#import "CMAnimation.h"
#import "CMCompatibility.h"

@interface CMDiagnosticsViewController ()
@property (nonatomic, strong) UIView *headerBar;
@property (nonatomic, strong) UILabel *titleLabel;
@property (nonatomic, strong) UIButton *reportCopyButton;
@property (nonatomic, strong) UIButton *exportButton;
@property (nonatomic, strong) UIButton *clearButton;
@property (nonatomic, strong) UIButton *closeButton;
@property (nonatomic, strong) UIView *headerDivider;

@property (nonatomic, strong) UILabel *summarySectionLabel;
@property (nonatomic, strong) UITextView *summaryTextView;
@property (nonatomic, strong) UILabel *logSectionLabel;
@property (nonatomic, strong) UITextView *logTextView;
@property (nonatomic, strong) UILabel *toastLabel;
@property (nonatomic, strong) NSTimer *refreshTimer;
@end

@implementation CMDiagnosticsViewController

- (void)dealloc {
    [_refreshTimer invalidate];
    [[NSNotificationCenter defaultCenter] removeObserver:self];
}

- (BOOL)prefersStatusBarHidden {
    return YES;
}

- (UIInterfaceOrientationMask)supportedInterfaceOrientations {
    return UIInterfaceOrientationMaskLandscape;
}

- (BOOL)canBecomeFirstResponder {
    return YES;
}

- (NSArray<UIKeyCommand *> *)keyCommands {
    return @[[UIKeyCommand keyCommandWithInput:UIKeyInputEscape modifierFlags:0 action:@selector(handleEscapeKey:)]];
}

- (void)handleEscapeKey:(UIKeyCommand *)cmd {
    [self handleCloseTap];
}

- (void)viewDidLoad {
    [super viewDidLoad];
    self.view.backgroundColor = [CMTheme chromeBgColor];
    self.automaticallyAdjustsScrollViewInsets = NO;

    _headerBar = [[UIView alloc] init];
    _headerBar.backgroundColor = [CMTheme surfaceColor];
    [self.view addSubview:_headerBar];

    _titleLabel = [[UILabel alloc] init];
    _titleLabel.font = [CMTheme sectionTitleFont];
    _titleLabel.textColor = [CMTheme textPrimaryColor];
    _titleLabel.text = CML(@"diag.title");
    [_headerBar addSubview:_titleLabel];

    _reportCopyButton = [self makeHeaderButtonWithTitle:CML(@"diag.copy") accentColor:[CMTheme textPrimaryColor] action:@selector(handleCopyTap)];
    [_headerBar addSubview:_reportCopyButton];

    _exportButton = [self makeHeaderButtonWithTitle:CML(@"diag.export") accentColor:[CMTheme selectedInkColor] action:@selector(handleExportTap:)];
    [_headerBar addSubview:_exportButton];

    _clearButton = [self makeHeaderButtonWithTitle:CML(@"diag.clear") accentColor:[CMTheme textSecondaryColor] action:@selector(handleClearTap)];
    [_headerBar addSubview:_clearButton];

    _closeButton = [self makeHeaderButtonWithTitle:CML(@"diag.close") accentColor:[CMTheme textPrimaryColor] action:@selector(handleCloseTap)];
    [_headerBar addSubview:_closeButton];

    _headerDivider = [[UIView alloc] init];
    _headerDivider.backgroundColor = [CMTheme hairlineColor];
    [self.view addSubview:_headerDivider];

    _summarySectionLabel = [[UILabel alloc] init];
    _summarySectionLabel.font = [CMTheme toolLabelFont];
    _summarySectionLabel.textColor = [CMTheme textSecondaryColor];
    _summarySectionLabel.text = CML(@"diag.section.summary");
    [self.view addSubview:_summarySectionLabel];

    _summaryTextView = [[UITextView alloc] init];
    _summaryTextView.backgroundColor = [CMTheme canvasBlackColor];
    _summaryTextView.textColor = [CMTheme textPrimaryColor];
    _summaryTextView.font = [UIFont monospacedDigitSystemFontOfSize:12.0 weight:UIFontWeightRegular];
    _summaryTextView.editable = NO;
    _summaryTextView.layer.cornerRadius = 3.0;
    _summaryTextView.layer.borderWidth = kCMHairlineWidth;
    _summaryTextView.layer.borderColor = [CMTheme hairlineColor].CGColor;
    [self.view addSubview:_summaryTextView];

    _logSectionLabel = [[UILabel alloc] init];
    _logSectionLabel.font = [CMTheme toolLabelFont];
    _logSectionLabel.textColor = [CMTheme textSecondaryColor];
    _logSectionLabel.text = CML(@"diag.section.logs");
    [self.view addSubview:_logSectionLabel];

    _logTextView = [[UITextView alloc] init];
    _logTextView.backgroundColor = [CMTheme canvasBlackColor];
    _logTextView.textColor = [CMTheme textSecondaryColor];
    _logTextView.font = [UIFont monospacedDigitSystemFontOfSize:11.0 weight:UIFontWeightRegular];
    _logTextView.editable = NO;
    _logTextView.layer.cornerRadius = 3.0;
    _logTextView.layer.borderWidth = kCMHairlineWidth;
    _logTextView.layer.borderColor = [CMTheme hairlineColor].CGColor;
    [self.view addSubview:_logTextView];

    _toastLabel = [[UILabel alloc] init];
    _toastLabel.font = [CMTheme telemetryFont];
    _toastLabel.textColor = [CMTheme textPrimaryColor];
    _toastLabel.backgroundColor = [CMTheme surfaceHighlightColor];
    _toastLabel.textAlignment = NSTextAlignmentCenter;
    _toastLabel.layer.cornerRadius = 3.0;
    _toastLabel.clipsToBounds = YES;
    _toastLabel.hidden = YES;
    [self.view addSubview:_toastLabel];

    [[NSNotificationCenter defaultCenter] addObserver:self
                                             selector:@selector(handleLanguageDidChange:)
                                                 name:CMAppLanguageDidChangeNotification
                                               object:nil];

    [self reloadData];
}

- (void)viewDidAppear:(BOOL)animated {
    [super viewDidAppear:animated];
    [self becomeFirstResponder];
    [_refreshTimer invalidate];
    _refreshTimer = [NSTimer scheduledTimerWithTimeInterval:0.5
                                                     target:self
                                                   selector:@selector(reloadData)
                                                   userInfo:nil
                                                    repeats:YES];
    [[NSRunLoop mainRunLoop] addTimer:_refreshTimer forMode:NSRunLoopCommonModes];
}

- (void)viewWillDisappear:(BOOL)animated {
    [super viewWillDisappear:animated];
    [_refreshTimer invalidate];
    _refreshTimer = nil;
}

- (void)handleLanguageDidChange:(NSNotification *)note {
    [self reloadLocalizedStrings];
}

- (void)reloadLocalizedStrings {
    _titleLabel.text = CML(@"diag.title");
    [_reportCopyButton setTitle:CML(@"diag.copy") forState:UIControlStateNormal];
    [_exportButton setTitle:CML(@"diag.export") forState:UIControlStateNormal];
    [_clearButton setTitle:CML(@"diag.clear") forState:UIControlStateNormal];
    [_closeButton setTitle:CML(@"diag.close") forState:UIControlStateNormal];
    _summarySectionLabel.text = CML(@"diag.section.summary");
    _logSectionLabel.text = CML(@"diag.section.logs");
    [self reloadData];
}

- (UIButton *)makeHeaderButtonWithTitle:(NSString *)title accentColor:(UIColor *)color action:(SEL)sel {
    UIButton *btn = [UIButton buttonWithType:UIButtonTypeCustom];
    btn.backgroundColor = [CMTheme chromeBgColor];
    btn.layer.cornerRadius = 3.0;
    btn.layer.borderWidth = kCMHairlineWidth;
    btn.layer.borderColor = [CMTheme hairlineColor].CGColor;
    btn.titleLabel.font = [CMTheme telemetryFont];
    btn.titleLabel.adjustsFontSizeToFitWidth = YES;
    btn.titleLabel.minimumScaleFactor = 0.70;
    [btn setTitle:title forState:UIControlStateNormal];
    [btn setTitleColor:color forState:UIControlStateNormal];
    [btn addTarget:self action:sel forControlEvents:UIControlEventTouchUpInside];
    CMAttachPressFeedback(btn);
    return btn;
}

- (void)viewDidLayoutSubviews {
    [super viewDidLayoutSubviews];
    CGFloat W = self.view.bounds.size.width;
    CGFloat H = self.view.bounds.size.height;
    BOOL compactHeader = (W < 720.0);
    CGFloat headerH = compactHeader ? 96.0 : 56.0;

    _headerBar.frame = CGRectMake(0, 0, W, headerH);
    if (compactHeader) {
        _titleLabel.frame = CGRectMake(12, 8, MAX(0.0, W - 24.0), 24.0);
        CGFloat gap = 6.0;
        CGFloat btnW = MAX(0.0, floor((W - 24.0 - gap * 3.0) / 4.0));
        CGFloat x = 12.0;
        _reportCopyButton.frame = CGRectMake(x, 44.0, btnW, 38.0); x += btnW + gap;
        _exportButton.frame = CGRectMake(x, 44.0, btnW, 38.0); x += btnW + gap;
        _clearButton.frame = CGRectMake(x, 44.0, btnW, 38.0); x += btnW + gap;
        _closeButton.frame = CGRectMake(x, 44.0, btnW, 38.0);
    } else {
        _titleLabel.frame = CGRectMake(20, 16, 260, 24);
        CGFloat rx = W - 16.0;
        _closeButton.frame = CGRectMake(rx - 76, 8, 76, 40); rx -= 84;
        _clearButton.frame = CGRectMake(rx - 86, 8, 86, 40); rx -= 94;
        _exportButton.frame = CGRectMake(rx - 96, 8, 96, 40); rx -= 104;
        _reportCopyButton.frame = CGRectMake(rx - 96, 8, 96, 40);
    }

    _headerDivider.frame = CGRectMake(0, headerH - kCMHairlineWidth, W, kCMHairlineWidth);

    CGFloat pad = (W < 360.0) ? 12.0 : 20.0;
    CGFloat contentW = MAX(0.0, W - pad * 2.0);
    CGFloat y = headerH + 10.0;
    _summarySectionLabel.frame = CGRectMake(pad, y, W - pad * 2, 16);
    y += 20.0;

    CGFloat remaining = MAX(80.0, H - y - 42.0);
    CGFloat minLogH = MIN(120.0, MAX(56.0, remaining * 0.52));
    CGFloat sumH = MIN(216.0, MAX(56.0, remaining - minLogH));
    _summaryTextView.frame = CGRectMake(pad, y, contentW, sumH);
    y += sumH + 10.0;

    _logSectionLabel.frame = CGRectMake(pad, y, contentW, 16);
    y += 20.0;
    _logTextView.frame = CGRectMake(pad, y, contentW, MAX(0.0, H - y - 12.0));

    CGFloat toastW = MAX(0.0, MIN(260.0, W - 24.0));
    _toastLabel.frame = CGRectMake((W - toastW) * 0.5, headerH + 8.0, toastW, 30.0);
}

- (nullable id)snapshotValueForKey:(NSString *)key {
    CMDiagnosticSnapshot *snap = [[CMDiagnosticLogger sharedLogger] currentSnapshot];
    if (!snap) return nil;
    SEL sel = NSSelectorFromString(key);
    if (![snap respondsToSelector:sel]) return nil;
    return [snap valueForKey:key];
}

- (NSString *)platformSummaryBlock {
    NSMutableArray<NSString *> *lines = [NSMutableArray array];
    NSString *osVer = CMOSVersionString();
    NSString *osBuild = CMOSBuildString();
    NSString *device = CMDeviceModelString();
    NSString *appVer = CMAppVersionString();
    [lines addObject:[NSString stringWithFormat:@"%@: iOS %@ (%@) · %@ · %@",
                      CML(@"diag.platform"), osVer, osBuild, device, appVer]];

    NSString *codec = [self snapshotValueForKey:@"videoCodec"];
    id backendVal = [self snapshotValueForKey:@"decodeBackend"];
    NSString *decoder = [self snapshotValueForKey:@"videoDecoderName"];
    NSString *colorText = [self snapshotValueForKey:@"colorSpaceText"];
    NSString *backendText = @"--";
    if ([backendVal isKindOfClass:[NSNumber class]]) {
        NSInteger b = [backendVal integerValue];
        backendText = (b == CMDecodeBackendHard) ? @"Hard" : ((b == CMDecodeBackendSoft) ? @"Soft" : @"None");
    }
    [lines addObject:[NSString stringWithFormat:@"%@: %@ · %@ · %@ · %@",
                      CML(@"diag.decode_path"),
                      ([codec isKindOfClass:[NSString class]] && [(NSString *)codec length]) ? (NSString *)codec : @"--",
                      backendText,
                      ([decoder isKindOfClass:[NSString class]] && [(NSString *)decoder length]) ? (NSString *)decoder : @"--",
                      ([colorText isKindOfClass:[NSString class]] && [(NSString *)colorText length]) ? (NSString *)colorText : @"--"]];

    NSString *caps = [self snapshotValueForKey:@"capabilities"];
    if (!([caps isKindOfClass:[NSString class]] && [(NSString *)caps length])) {
        caps = CMCapabilitiesString();
    }
    [lines addObject:[NSString stringWithFormat:@"%@: %@", CML(@"diag.compat"), caps]];
    return [[lines componentsJoinedByString:@"\n"] stringByAppendingString:@"\n\n"];
}

- (void)reloadData {
    CMDiagnosticLogger *logger = [CMDiagnosticLogger sharedLogger];
    NSString *fullReport = [logger generateFormattedReport];
    NSString *summary = fullReport;
    NSRange logSplit = [fullReport rangeOfString:@"\n--- " options:NSBackwardsSearch];
    if (logSplit.location != NSNotFound) {
        summary = [fullReport substringToIndex:logSplit.location];
    }
    NSString *summaryText = [[self platformSummaryBlock] stringByAppendingString:summary ?: @""];
    CGPoint summaryOffset = _summaryTextView.contentOffset;
    BOOL summaryNearBottom = (_summaryTextView.contentSize.height <= _summaryTextView.bounds.size.height + 1.0 ||
                              summaryOffset.y + _summaryTextView.bounds.size.height >= _summaryTextView.contentSize.height - 24.0);
    if (![_summaryTextView.text isEqualToString:summaryText]) {
        _summaryTextView.text = summaryText;
        [_summaryTextView layoutIfNeeded];
        if (summaryNearBottom && summaryText.length > 0) {
            [_summaryTextView scrollRangeToVisible:NSMakeRange(summaryText.length, 0)];
        } else {
            _summaryTextView.contentOffset = summaryOffset;
        }
    }

    NSArray<NSString *> *lines = [logger allLogLines];
    NSString *logText = (lines.count > 0) ? [lines componentsJoinedByString:@"\n"] : @"--";
    CGPoint logOffset = _logTextView.contentOffset;
    BOOL logNearBottom = (_logTextView.contentSize.height <= _logTextView.bounds.size.height + 1.0 ||
                          logOffset.y + _logTextView.bounds.size.height >= _logTextView.contentSize.height - 24.0);
    if (![_logTextView.text isEqualToString:logText]) {
        _logTextView.text = logText;
        [_logTextView layoutIfNeeded];
        if (logNearBottom && logText.length > 0) {
            [_logTextView scrollRangeToVisible:NSMakeRange(logText.length, 0)];
        } else {
            _logTextView.contentOffset = logOffset;
        }
    }
}

#pragma mark - Actions

- (void)handleCopyTap {
    NSString *report = [[CMDiagnosticLogger sharedLogger] generateFormattedReport];
    // P1-15 / §9.1: UIPasteboard setItems:options: with iOS 10+ expiration (2 minutes);
    // never reads the pasteboard (avoids iOS 16+ paste prompt).
    UIPasteboard *pb = [UIPasteboard generalPasteboard];
    NSDictionary *item = @{@"public.utf8-plain-text": report ?: @""};
    NSDictionary *options = @{UIPasteboardOptionExpirationDate: [NSDate dateWithTimeIntervalSinceNow:120.0]};
    BOOL copied = YES;
    @try {
        [pb setItems:@[item] options:options];
    } @catch (NSException *ex) {
        // Fallback for unexpected pasteboard failures; never crash.
        copied = NO;
        NSLog(@"[DIAG] pasteboard setItems failed: %@", ex.reason);
    }
    if (!copied) return;
    _toastLabel.text = CML(@"toast.report_copied");
    _toastLabel.hidden = NO;
    _toastLabel.alpha = 1.0;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(1.8 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
        [UIView animateWithDuration:0.25 animations:^{
            self->_toastLabel.alpha = 0.0;
        } completion:^(BOOL finished) {
            self->_toastLabel.hidden = YES;
        }];
    });
}

- (void)handleExportTap:(UIButton *)sender {
    NSString *report = [[CMDiagnosticLogger sharedLogger] generateFormattedReport];
    UIActivityViewController *avc = [[UIActivityViewController alloc] initWithActivityItems:@[report ?: @""] applicationActivities:nil];
    // Required on iPad to prevent popover crash
    avc.popoverPresentationController.sourceView = sender;
    avc.popoverPresentationController.sourceRect = sender.bounds;
    [self presentViewController:avc animated:YES completion:nil];
}

- (void)handleClearTap {
    [[CMDiagnosticLogger sharedLogger] clearLogs];
    [self reloadData];
}

- (void)handleCloseTap {
    [self dismissViewControllerAnimated:YES completion:nil];
}

@end
