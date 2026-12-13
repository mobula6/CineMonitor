//
//  CMDiagnosticsViewController.m
//  CineMonitor
//

#import "CMDiagnosticsViewController.h"
#import "CMDiagnosticLogger.h"
#import "CMTheme.h"
#import "CMLocalization.h"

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

- (BOOL)prefersStatusBarHidden {
    return YES;
}

- (UIInterfaceOrientationMask)supportedInterfaceOrientations {
    return UIInterfaceOrientationMaskLandscape;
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

    _reportCopyButton = [self makeHeaderButtonWithTitle:CML(@"diag.copy") accentColor:[CMTheme paramAmberColor] action:@selector(handleCopyTap)];
    [_headerBar addSubview:_reportCopyButton];

    _exportButton = [self makeHeaderButtonWithTitle:CML(@"diag.export") accentColor:[CMTheme assistCyanColor] action:@selector(handleExportTap:)];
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
    _toastLabel.textColor = [CMTheme canvasBlackColor];
    _toastLabel.backgroundColor = [CMTheme safeGreenColor];
    _toastLabel.textAlignment = NSTextAlignmentCenter;
    _toastLabel.layer.cornerRadius = 3.0;
    _toastLabel.clipsToBounds = YES;
    _toastLabel.hidden = YES;
    [self.view addSubview:_toastLabel];

    [self reloadData];
}

- (void)viewDidAppear:(BOOL)animated {
    [super viewDidAppear:animated];
    _refreshTimer = [NSTimer scheduledTimerWithTimeInterval:1.0
                                                     target:self
                                                   selector:@selector(reloadData)
                                                   userInfo:nil
                                                    repeats:YES];
}

- (void)viewWillDisappear:(BOOL)animated {
    [super viewWillDisappear:animated];
    [_refreshTimer invalidate];
    _refreshTimer = nil;
}

- (UIButton *)makeHeaderButtonWithTitle:(NSString *)title accentColor:(UIColor *)color action:(SEL)sel {
    UIButton *btn = [UIButton buttonWithType:UIButtonTypeCustom];
    btn.backgroundColor = [CMTheme chromeBgColor];
    btn.layer.cornerRadius = 3.0;
    btn.layer.borderWidth = kCMHairlineWidth;
    btn.layer.borderColor = [CMTheme hairlineColor].CGColor;
    btn.titleLabel.font = [CMTheme telemetryFont];
    [btn setTitle:title forState:UIControlStateNormal];
    [btn setTitleColor:color forState:UIControlStateNormal];
    [btn addTarget:self action:sel forControlEvents:UIControlEventTouchUpInside];
    return btn;
}

- (void)viewDidLayoutSubviews {
    [super viewDidLayoutSubviews];
    CGFloat W = self.view.bounds.size.width;
    CGFloat H = self.view.bounds.size.height;

    _headerBar.frame = CGRectMake(0, 0, W, 56.0);
    _titleLabel.frame = CGRectMake(20, 16, 260, 24);

    CGFloat rx = W - 16.0;
    _closeButton.frame = CGRectMake(rx - 76, 12, 76, 32); rx -= 84;
    _clearButton.frame = CGRectMake(rx - 86, 12, 86, 32); rx -= 94;
    _exportButton.frame = CGRectMake(rx - 96, 12, 96, 32); rx -= 104;
    _reportCopyButton.frame = CGRectMake(rx - 96, 12, 96, 32);

    _headerDivider.frame = CGRectMake(0, 56.0, W, kCMHairlineWidth);

    CGFloat pad = 20.0;
    CGFloat y = 68.0;
    _summarySectionLabel.frame = CGRectMake(pad, y, W - pad * 2, 16);
    y += 22.0;
    CGFloat sumH = 196.0;
    _summaryTextView.frame = CGRectMake(pad, y, W - pad * 2, sumH);
    y += sumH + 14.0;

    _logSectionLabel.frame = CGRectMake(pad, y, W - pad * 2, 16);
    y += 22.0;
    _logTextView.frame = CGRectMake(pad, y, W - pad * 2, MAX(120.0, H - y - 24.0));

    _toastLabel.frame = CGRectMake((W - 260.0) * 0.5, 64.0, 260.0, 30.0);
}

- (void)reloadData {
    CMDiagnosticLogger *logger = [CMDiagnosticLogger sharedLogger];
    NSString *fullReport = [logger generateFormattedReport];
    NSRange logSplit = [fullReport rangeOfString:@"\n--- " options:NSBackwardsSearch];
    if (logSplit.location != NSNotFound) {
        _summaryTextView.text = [fullReport substringToIndex:logSplit.location];
    } else {
        _summaryTextView.text = fullReport;
    }

    NSArray<NSString *> *lines = [logger allLogLines];
    _logTextView.text = (lines.count > 0) ? [lines componentsJoinedByString:@"\n"] : @"--";
}

#pragma mark - Actions

- (void)handleCopyTap {
    NSString *report = [[CMDiagnosticLogger sharedLogger] generateFormattedReport];
    [UIPasteboard generalPasteboard].string = report;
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
    UIActivityViewController *avc = [[UIActivityViewController alloc] initWithActivityItems:@[report] applicationActivities:nil];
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
