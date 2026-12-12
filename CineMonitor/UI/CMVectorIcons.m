//
//  CMVectorIcons.m
//  CineMonitor
//

#import "CMVectorIcons.h"

@implementation CMVectorIcons

+ (UIImage *)iconOfType:(CMVectorIconType)type size:(CGSize)size color:(UIColor *)color {
    UIGraphicsBeginImageContextWithOptions(size, NO, [UIScreen mainScreen].scale);
    CGContextRef ctx = UIGraphicsGetCurrentContext();
    if (!ctx) {
        UIGraphicsEndImageContext();
        return [[UIImage alloc] init];
    }

    CGFloat w = size.width;
    CGFloat h = size.height;
    CGFloat pad = 2.0;
    CGFloat lw = 1.6;

    [color setStroke];
    [color setFill];
    CGContextSetLineWidth(ctx, lw);
    CGContextSetLineCap(ctx, kCGLineCapSquare);
    CGContextSetLineJoin(ctx, kCGLineJoinMiter);

    switch (type) {
        case CMVectorIconPeaking: {
            // Focus corner brackets + sharp mountain peak
            CGFloat b = 5.0;
            UIBezierPath *p = [UIBezierPath bezierPath];
            [p moveToPoint:CGPointMake(pad, pad + b)];
            [p addLineToPoint:CGPointMake(pad, pad)];
            [p addLineToPoint:CGPointMake(pad + b, pad)];

            [p moveToPoint:CGPointMake(w - pad - b, pad)];
            [p addLineToPoint:CGPointMake(w - pad, pad)];
            [p addLineToPoint:CGPointMake(w - pad, pad + b)];

            [p moveToPoint:CGPointMake(pad, h - pad - b)];
            [p addLineToPoint:CGPointMake(pad, h - pad)];
            [p addLineToPoint:CGPointMake(pad + b, h - pad)];

            [p moveToPoint:CGPointMake(w - pad - b, h - pad)];
            [p addLineToPoint:CGPointMake(w - pad, h - pad)];
            [p addLineToPoint:CGPointMake(w - pad, h - pad - b)];

            // Sharp peak waveform inside
            [p moveToPoint:CGPointMake(pad + 3, h * 0.68)];
            [p addLineToPoint:CGPointMake(w * 0.36, h * 0.68)];
            [p addLineToPoint:CGPointMake(w * 0.50, h * 0.28)];
            [p addLineToPoint:CGPointMake(w * 0.64, h * 0.68)];
            [p addLineToPoint:CGPointMake(w - pad - 3, h * 0.68)];
            p.lineWidth = lw;
            [p stroke];
            break;
        }
        case CMVectorIconZebra: {
            CGRect box = CGRectInset(CGRectMake(0, 0, w, h), pad + 0.5, pad + 2.0);
            UIBezierPath *frame = [UIBezierPath bezierPathWithRect:box];
            frame.lineWidth = lw;
            [frame stroke];

            CGContextSaveGState(ctx);
            CGContextClipToRect(ctx, box);
            UIBezierPath *stripes = [UIBezierPath bezierPath];
            for (CGFloat x = -h; x < w + h; x += 5.0) {
                [stripes moveToPoint:CGPointMake(x, box.origin.y + box.size.height)];
                [stripes addLineToPoint:CGPointMake(x + box.size.height, box.origin.y)];
            }
            stripes.lineWidth = 1.5;
            [stripes stroke];
            CGContextRestoreGState(ctx);
            break;
        }
        case CMVectorIconFalseColor: {
            // Segmented IRE vertical bars
            CGRect box = CGRectInset(CGRectMake(0, 0, w, h), pad + 0.5, pad + 2.0);
            UIBezierPath *frame = [UIBezierPath bezierPathWithRect:box];
            frame.lineWidth = lw;
            [frame stroke];
            CGFloat barW = box.size.width / 4.0;
            for (int i = 0; i < 4; i++) {
                CGFloat alpha = (i == 0) ? 0.30 : (i == 1 ? 0.55 : (i == 2 ? 0.80 : 1.0));
                [[color colorWithAlphaComponent:alpha] setFill];
                CGRect r = CGRectMake(box.origin.x + i * barW + 1, box.origin.y + 1, barW - 1, box.size.height - 2);
                UIRectFillUsingBlendMode(r, kCGBlendModeNormal);
            }
            break;
        }
        case CMVectorIconHistogram: {
            CGRect box = CGRectInset(CGRectMake(0, 0, w, h), pad + 0.5, pad + 2.0);
            UIBezierPath *base = [UIBezierPath bezierPath];
            [base moveToPoint:CGPointMake(box.origin.x, CGRectGetMaxY(box))];
            [base addLineToPoint:CGPointMake(CGRectGetMaxX(box), CGRectGetMaxY(box))];
            base.lineWidth = lw;
            [base stroke];

            UIBezierPath *curve = [UIBezierPath bezierPath];
            [curve moveToPoint:CGPointMake(box.origin.x + 1, CGRectGetMaxY(box) - 1)];
            [curve addLineToPoint:CGPointMake(box.origin.x + box.size.width * 0.20, box.origin.y + box.size.height * 0.55)];
            [curve addLineToPoint:CGPointMake(box.origin.x + box.size.width * 0.42, box.origin.y + box.size.height * 0.15)];
            [curve addLineToPoint:CGPointMake(box.origin.x + box.size.width * 0.65, box.origin.y + box.size.height * 0.42)];
            [curve addLineToPoint:CGPointMake(box.origin.x + box.size.width * 0.82, box.origin.y + box.size.height * 0.25)];
            [curve addLineToPoint:CGPointMake(CGRectGetMaxX(box) - 1, CGRectGetMaxY(box) - 1)];
            [curve closePath];
            [[color colorWithAlphaComponent:0.45] setFill];
            [curve fill];
            curve.lineWidth = 1.4;
            [curve stroke];
            break;
        }
        case CMVectorIconWaveform: {
            CGRect box = CGRectInset(CGRectMake(0, 0, w, h), pad + 0.5, pad + 2.0);
            UIBezierPath *frame = [UIBezierPath bezierPathWithRect:box];
            frame.lineWidth = 1.2;
            [frame stroke];

            UIBezierPath *wave = [UIBezierPath bezierPath];
            [wave moveToPoint:CGPointMake(box.origin.x + 2, CGRectGetMidY(box))];
            [wave addLineToPoint:CGPointMake(box.origin.x + box.size.width * 0.25, box.origin.y + 4)];
            [wave addLineToPoint:CGPointMake(box.origin.x + box.size.width * 0.45, CGRectGetMaxY(box) - 4)];
            [wave addLineToPoint:CGPointMake(box.origin.x + box.size.width * 0.70, box.origin.y + 5)];
            [wave addLineToPoint:CGPointMake(CGRectGetMaxX(box) - 2, CGRectGetMidY(box))];
            wave.lineWidth = 1.6;
            [wave stroke];
            break;
        }
        case CMVectorIconFrameGuide: {
            CGRect box = CGRectInset(CGRectMake(0, 0, w, h), pad + 0.5, pad + 2.0);
            UIBezierPath *p = [UIBezierPath bezierPathWithRect:box];
            // Rule of thirds lines
            CGFloat x1 = box.origin.x + box.size.width / 3.0;
            CGFloat x2 = box.origin.x + box.size.width * 2.0 / 3.0;
            CGFloat y1 = box.origin.y + box.size.height / 3.0;
            CGFloat y2 = box.origin.y + box.size.height * 2.0 / 3.0;
            [p moveToPoint:CGPointMake(x1, box.origin.y)]; [p addLineToPoint:CGPointMake(x1, CGRectGetMaxY(box))];
            [p moveToPoint:CGPointMake(x2, box.origin.y)]; [p addLineToPoint:CGPointMake(x2, CGRectGetMaxY(box))];
            [p moveToPoint:CGPointMake(box.origin.x, y1)]; [p addLineToPoint:CGPointMake(CGRectGetMaxX(box), y1)];
            [p moveToPoint:CGPointMake(box.origin.x, y2)]; [p addLineToPoint:CGPointMake(CGRectGetMaxX(box), y2)];
            p.lineWidth = 1.25;
            [p stroke];
            break;
        }
        case CMVectorIconLUT: {
            // Isometric 3D cube
            CGFloat cx = w * 0.5, cy = h * 0.5;
            CGFloat r = MIN(w, h) * 0.38;
            CGFloat dx = r * 0.866;
            CGFloat dy = r * 0.5;
            UIBezierPath *cube = [UIBezierPath bezierPath];
            [cube moveToPoint:CGPointMake(cx, cy - r)];
            [cube addLineToPoint:CGPointMake(cx + dx, cy - dy)];
            [cube addLineToPoint:CGPointMake(cx + dx, cy + dy)];
            [cube addLineToPoint:CGPointMake(cx, cy + r)];
            [cube addLineToPoint:CGPointMake(cx - dx, cy + dy)];
            [cube addLineToPoint:CGPointMake(cx - dx, cy - dy)];
            [cube closePath];
            [cube moveToPoint:CGPointMake(cx - dx, cy - dy)];
            [cube addLineToPoint:CGPointMake(cx, cy)];
            [cube addLineToPoint:CGPointMake(cx + dx, cy - dy)];
            [cube moveToPoint:CGPointMake(cx, cy)];
            [cube addLineToPoint:CGPointMake(cx, cy + r)];
            cube.lineWidth = 1.5;
            [cube stroke];
            break;
        }
        case CMVectorIconTransform: {
            // Mirror / flip arrows
            CGFloat cx = w * 0.5;
            UIBezierPath *p = [UIBezierPath bezierPath];
            [p moveToPoint:CGPointMake(cx, pad + 1)];
            [p addLineToPoint:CGPointMake(cx, h - pad - 1)];
            // Left triangle
            [p moveToPoint:CGPointMake(cx - 3, h * 0.28)];
            [p addLineToPoint:CGPointMake(pad + 1, h * 0.72)];
            [p addLineToPoint:CGPointMake(cx - 3, h * 0.72)];
            [p closePath];
            // Right triangle
            [p moveToPoint:CGPointMake(cx + 3, h * 0.28)];
            [p addLineToPoint:CGPointMake(w - pad - 1, h * 0.72)];
            [p addLineToPoint:CGPointMake(cx + 3, h * 0.72)];
            [p closePath];
            p.lineWidth = 1.4;
            [p stroke];
            break;
        }
        case CMVectorIconCleanFeed: {
            // Four outward corner arrows (clean fullscreen monitor)
            CGFloat b = 5.5;
            UIBezierPath *p = [UIBezierPath bezierPath];
            [p moveToPoint:CGPointMake(pad, pad + b)]; [p addLineToPoint:CGPointMake(pad, pad)]; [p addLineToPoint:CGPointMake(pad + b, pad)];
            [p moveToPoint:CGPointMake(w - pad - b, pad)]; [p addLineToPoint:CGPointMake(w - pad, pad)]; [p addLineToPoint:CGPointMake(w - pad, pad + b)];
            [p moveToPoint:CGPointMake(pad, h - pad - b)]; [p addLineToPoint:CGPointMake(pad, h - pad)]; [p addLineToPoint:CGPointMake(pad + b, h - pad)];
            [p moveToPoint:CGPointMake(w - pad - b, h - pad)]; [p addLineToPoint:CGPointMake(w - pad, h - pad)]; [p addLineToPoint:CGPointMake(w - pad, h - pad - b)];
            p.lineWidth = 1.8;
            [p stroke];
            break;
        }
        case CMVectorIconControlRail: {
            // Vertical sidebar with slider ticks
            CGRect box = CGRectInset(CGRectMake(0, 0, w, h), pad + 0.5, pad + 2.0);
            UIBezierPath *p = [UIBezierPath bezierPathWithRect:box];
            CGFloat splitX = box.origin.x + box.size.width * 0.62;
            [p moveToPoint:CGPointMake(splitX, box.origin.y)];
            [p addLineToPoint:CGPointMake(splitX, CGRectGetMaxY(box))];
            [p moveToPoint:CGPointMake(splitX + 2.5, box.origin.y + 4)];
            [p addLineToPoint:CGPointMake(CGRectGetMaxX(box) - 2.5, box.origin.y + 4)];
            [p moveToPoint:CGPointMake(splitX + 2.5, CGRectGetMidY(box))];
            [p addLineToPoint:CGPointMake(CGRectGetMaxX(box) - 2.5, CGRectGetMidY(box))];
            [p moveToPoint:CGPointMake(splitX + 2.5, CGRectGetMaxY(box) - 4)];
            [p addLineToPoint:CGPointMake(CGRectGetMaxX(box) - 2.5, CGRectGetMaxY(box) - 4)];
            p.lineWidth = 1.4;
            [p stroke];
            break;
        }
        case CMVectorIconSettings: {
            CGPoint c = CGPointMake(w * 0.5, h * 0.5);
            CGFloat rOuter = MIN(w, h) * 0.34;
            CGFloat rInner = MIN(w, h) * 0.16;
            UIBezierPath *p = [UIBezierPath bezierPathWithArcCenter:c radius:rOuter startAngle:0 endAngle:M_PI * 2 clockwise:YES];
            [p moveToPoint:CGPointMake(c.x + rInner, c.y)];
            [p addArcWithCenter:c radius:rInner startAngle:0 endAngle:M_PI * 2 clockwise:YES];
            for (int i = 0; i < 6; i++) {
                CGFloat ang = i * M_PI / 3.0;
                [p moveToPoint:CGPointMake(c.x + cos(ang) * rOuter, c.y + sin(ang) * rOuter)];
                [p addLineToPoint:CGPointMake(c.x + cos(ang) * (rOuter + 2.5), c.y + sin(ang) * (rOuter + 2.5))];
            }
            p.lineWidth = 1.5;
            [p stroke];
            break;
        }
        case CMVectorIconAudioOn:
        case CMVectorIconAudioMuted: {
            UIBezierPath *sp = [UIBezierPath bezierPath];
            [sp moveToPoint:CGPointMake(pad + 1, h * 0.38)];
            [sp addLineToPoint:CGPointMake(w * 0.34, h * 0.38)];
            [sp addLineToPoint:CGPointMake(w * 0.56, pad + 2)];
            [sp addLineToPoint:CGPointMake(w * 0.56, h - pad - 2)];
            [sp addLineToPoint:CGPointMake(w * 0.34, h * 0.62)];
            [sp addLineToPoint:CGPointMake(pad + 1, h * 0.62)];
            [sp closePath];
            sp.lineWidth = 1.5;
            [sp stroke];

            if (type == CMVectorIconAudioOn) {
                UIBezierPath *arc = [UIBezierPath bezierPathWithArcCenter:CGPointMake(w * 0.60, h * 0.5)
                                                                   radius:w * 0.24
                                                               startAngle:-M_PI_4
                                                                 endAngle:M_PI_4
                                                                clockwise:YES];
                arc.lineWidth = 1.5;
                [arc stroke];
            } else {
                UIBezierPath *x = [UIBezierPath bezierPath];
                [x moveToPoint:CGPointMake(w * 0.68, h * 0.34)];
                [x addLineToPoint:CGPointMake(w - pad, h * 0.66)];
                [x moveToPoint:CGPointMake(w - pad, h * 0.34)];
                [x addLineToPoint:CGPointMake(w * 0.68, h * 0.66)];
                x.lineWidth = 1.6;
                [x stroke];
            }
            break;
        }
        case CMVectorIconBattery: {
            CGRect body = CGRectMake(pad, h * 0.26, w - pad * 2 - 2.5, h * 0.48);
            UIBezierPath *p = [UIBezierPath bezierPathWithRect:body];
            p.lineWidth = 1.3;
            [p stroke];
            UIRectFill(CGRectMake(CGRectGetMaxX(body) + 0.5, h * 0.38, 2.0, h * 0.24));
            break;
        }
        case CMVectorIconStorage: {
            CGRect body = CGRectMake(pad + 1, h * 0.24, w - pad * 2 - 2, h * 0.52);
            UIBezierPath *p = [UIBezierPath bezierPathWithRect:body];
            [p moveToPoint:CGPointMake(body.origin.x + 3, CGRectGetMaxY(body) - 3)];
            [p addLineToPoint:CGPointMake(CGRectGetMaxX(body) - 3, CGRectGetMaxY(body) - 3)];
            p.lineWidth = 1.3;
            [p stroke];
            break;
        }
        case CMVectorIconLink: {
            UIBezierPath *p = [UIBezierPath bezierPathWithArcCenter:CGPointMake(w * 0.5, h * 0.72)
                                                             radius:w * 0.38
                                                         startAngle:-M_PI * 0.78
                                                           endAngle:-M_PI * 0.22
                                                          clockwise:YES];
            [p moveToPoint:CGPointMake(w * 0.5 - w * 0.22 * cos(M_PI * 0.22), h * 0.72 - w * 0.22 * sin(M_PI * 0.22))];
            [p addArcWithCenter:CGPointMake(w * 0.5, h * 0.72)
                         radius:w * 0.22
                     startAngle:-M_PI * 0.78
                       endAngle:-M_PI * 0.22
                      clockwise:YES];
            p.lineWidth = 1.5;
            [p stroke];
            UIBezierPath *dot = [UIBezierPath bezierPathWithOvalInRect:CGRectMake(w * 0.5 - 1.5, h * 0.70, 3, 3)];
            [dot fill];
            break;
        }
        case CMVectorIconLock: {
            CGRect body = CGRectMake(w * 0.24, h * 0.48, w * 0.52, h * 0.38);
            UIBezierPath *p = [UIBezierPath bezierPathWithRect:body];
            [p moveToPoint:CGPointMake(w * 0.34, h * 0.48)];
            [p addLineToPoint:CGPointMake(w * 0.34, h * 0.34)];
            [p addArcWithCenter:CGPointMake(w * 0.5, h * 0.34)
                         radius:w * 0.16
                     startAngle:M_PI
                       endAngle:0
                      clockwise:YES];
            [p addLineToPoint:CGPointMake(w * 0.66, h * 0.48)];
            p.lineWidth = 1.5;
            [p stroke];
            break;
        }
    }

    UIImage *img = UIGraphicsGetImageFromCurrentImageContext();
    UIGraphicsEndImageContext();
    return [img imageWithRenderingMode:UIImageRenderingModeAlwaysOriginal];
}

@end
