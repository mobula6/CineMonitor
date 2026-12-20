//
//  CMCleanFeedConfig.h
//  CineMonitor
//
//  P1-9 / contract §1.5 clean-feed render config copy.
//  Disables every assist layer / FX / guide / matte / scope while preserving the
//  LUT and geometric picture transform (rotation / mirror / flip / zoom / pan).
//

#ifndef CMCleanFeedConfig_h
#define CMCleanFeedConfig_h

#import "CMRenderConfig.h"

static inline CMRenderConfig CMRenderConfigCleanFeedCopy(CMRenderConfig cfg) {
    // Assist FX / shader layers off
    cfg.peakingEnabled = NO;
    cfg.zebraEnabled = NO;
    cfg.zebraMidEnabled = NO;
    cfg.falseColorEnabled = NO;
    // Guides / aspect matte off (renderer skips Step 7 when frameGuideAspect == None)
    cfg.frameGuideAspect = CMFrameGuideAspectNone;
    cfg.ruleOfThirdsEnabled = NO;
    cfg.centerCrossEnabled = NO;
    cfg.safeAreaEnabled = NO;
    // Scopes hidden in clean feed; stop the compute pass as well
    cfg.scopeMode = CMScopeModeOff;
    // lutEnabled, rotation, mirrorHorizontal, flipVertical, zoomScale, panOffset,
    // isFullRangeYUV and all other fields are intentionally preserved.
    return cfg;
}

#endif /* CMCleanFeedConfig_h */
