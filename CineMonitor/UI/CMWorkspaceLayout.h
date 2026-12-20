// Pure layout shared by the UIKit host and the geometry regression tests.
// All dimensions are points in a safe-area-local coordinate system.
#pragma once
#import <CoreGraphics/CoreGraphics.h>
#include <math.h>
#include <stdbool.h>

typedef struct {
    CGRect top, editor, dock, rail, video;
    bool side;
} CMWorkspaceLayout;

// The tool palette floats above the image. Only the parameter strip, an open
// rail and portrait tray reserve space. A spare gutter hosts bottom controls.
static inline CMWorkspaceLayout CMPreviewWorkspace(CGRect area, CGFloat aspect, bool open) {
    if (!isfinite(aspect) || aspect <= 0) aspect = 16./9.;
    CGFloat x=area.origin.x, y=area.origin.y, w=area.size.width, h=area.size.height;
    CGFloat header=fmin(h,w<570 && h>=420 ? 106 : h<520 ? 56 : 64);
    CGFloat bottom=fmin(h-header,h<520 ? 56 : 68);
    CGFloat rail=fmin(w/3,w<700 ? 92 : 104);
    CGFloat room=h-header;
    CGFloat excess=room-bottom-w/aspect;
    bool tray=open && w>=320 && excess>=164;
    CGFloat trayH=tray ? fmin(216,excess) : 0;
    CGFloat span=w-(open && !tray ? rail : 0);
    CGFloat fitH=room-trayH;
    CGFloat vw=fmin(span,fitH*aspect), vh=vw/aspect;
    CGFloat freeH=fitH-vh;
    CGFloat offset=fmax(0,(freeH-bottom)/2);
    CMWorkspaceLayout m={0};
    m.top=CGRectMake(x,y,w,header);
    m.editor=CGRectMake(x,y,w,fmin(h,h<520 ? 110 : 124));
    m.dock=CGRectMake(x,y+h-bottom,w,bottom);
    m.rail=tray ? CGRectMake(x,y+h-bottom-trayH,w,trayH)
                : CGRectMake(x+w-rail,y+header,rail,room-bottom);
    m.video=CGRectMake(x+(span-vw)/2,y+header+offset,vw,vh);
    return m;
}
