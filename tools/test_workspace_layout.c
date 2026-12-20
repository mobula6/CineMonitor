#include <CoreGraphics/CoreGraphics.h>
#include <math.h>
#include <stdbool.h>
#include <stdio.h>

#include "../CineMonitor/UI/CMWorkspaceLayout.h"

// Prior embedded toolbars. Retained only as test baselines.
static inline CMWorkspaceLayout CMComputeWorkspace(CGRect area, CGFloat aspect, bool railOpen) {
    const CGFloat w = fmax(0,area.size.width), h = fmax(0,area.size.height);
    const CGFloat x = area.origin.x, y = area.origin.y;
    if (!isfinite(aspect) || aspect <= 0) aspect = 16.0/9.0;
    CGFloat status = fmin(h,44), extra = w < 660 && h >= 425 ? 46 : 0;
    CGFloat paramY = fmin(h, status + extra);
    CGFloat upper = fmin(h, paramY + (h < 640 ? 64 : 76));
    CGFloat space = h - upper;
    CGFloat row = fmin(space * .72, w < 428 ? 178 : w < 660 ? 124 : h < 640 ? 70 : 88);
    CGFloat rail = fmin(88, w/3);
    CGFloat usable = w - (railOpen ? rail : 0);
    CGFloat cols = space >= 368 ? 2 : space >= 266 ? 3 : 4;
    CGFloat minDock = cols * 52 + 8;
    // Keep the dock on the same edge while folding the camera rail.
    CGFloat wideFit = fmin(w, (space - row) * aspect);
    CGFloat sideFit = fmin(w - minDock, space * aspect);
    bool side = space >= 210 && w >= minDock + 216 && usable >= minDock + 96 && sideFit > 1.035 * wideFit;
    CGFloat dock = side ? fmax(minDock, fmin(cols * 68 + 8, round(w - space*aspect))) : 0;
    CGFloat lower = side ? 0 : row, middle = space - lower;
    CGFloat vw = fmin(usable - dock, middle * aspect), vh = vw / aspect;
    CGFloat vx = fmin((w - dock - vw)/2, usable - dock - vw);
    CMWorkspaceLayout m;
    m.side = side;
    m.top = CGRectMake(x,y,w,upper);
    m.editor = m.top;
    m.dock = side ? CGRectMake(x+w-dock,y+upper,dock,middle) : CGRectMake(x,y+h-lower,w,lower);
    m.rail = CGRectMake(x+w-dock-rail,y+upper,rail,middle);
    m.video = CGRectMake(x+vx,y+upper+(middle-vh)/2,vw,vh);
    return m;
}

// Fit the control surfaces to the image edges without changing the projection.
// Tall portrait gutters remain available for scopes. Never scale or crop the source.
static inline CMWorkspaceLayout CMFittedChrome(CMWorkspaceLayout m, bool railOpen) {
    // Two horizontal rulers can live entirely in surplus height. Test
    // *after* fitting the full source width, never against the smaller rail fit.
    if (railOpen && !m.side && m.top.size.width >= 420 && m.video.size.width > 0) {
        CGFloat fullH = m.top.size.width * m.video.size.height / m.video.size.width;
        CGFloat surplus = m.rail.size.height - fullH;
        if (surplus >= 164) {
            CGFloat tray = fmin(216, floor(surplus));
            CGFloat gap = surplus - tray;
            m.video = CGRectMake(m.top.origin.x, CGRectGetMaxY(m.top) + (gap >= 144 ? fmin(gap/2,gap-144) : gap/2), m.top.size.width, fullH);
            m.rail = CGRectMake(m.top.origin.x, CGRectGetMinY(m.dock) - tray, m.top.size.width, tray);
            return m;
        }
    }
    if (m.top.size.width < 660 || m.video.size.height <= 0) return m;
    CGFloat gap = CGRectGetMinY(m.video) - CGRectGetMaxY(m.top);
    if (gap <= .01 || gap > 36) return m;
    CGFloat topGrowth = m.side ? 2 * gap : gap;
    if (m.side && (topGrowth > 36 ||
        (m.rail.size.height >= 368 && m.video.size.height < 368) ||
        (m.rail.size.height >= 266 && m.video.size.height < 266))) return m;
    m.top.size.height += topGrowth;
    m.editor = m.top;
    m.rail.origin.y += topGrowth;
    m.rail.size.height = m.video.size.height;
    if (m.side) {
        m.dock.origin.y += topGrowth;
        m.dock.size.height -= topGrowth;
        m.video.origin.y = CGRectGetMaxY(m.top);
    } else {
        m.dock.origin.y = CGRectGetMaxY(m.video);
        m.dock.size.height += gap;
    }
    return m;
}

static int g_total_checks = 0;
static int g_total_failures = 0;
static int g_total_cases = 0;
static int g_passed_cases = 0;

static void expectTrue(const char *case_name, const char *field, bool condition, bool *case_passed) {
    g_total_checks++;
    if (!condition) {
        g_total_failures++;
        *case_passed = false;
        printf("FAIL [%s] %s\n", case_name, field);
    }
}

static void expectNear(const char *case_name, const char *field, double actual,
                       double expected, bool *case_passed) {
    double tolerance = 1e-7 * fmax(1.0, fmax(fabs(actual), fabs(expected)));
    g_total_checks++;
    if (!isfinite(actual) || !isfinite(expected) || fabs(actual - expected) > tolerance) {
        g_total_failures++;
        *case_passed = false;
        printf("FAIL [%s] %s: actual=%.9f expected=%.9f\n",
               case_name, field, actual, expected);
    }
}

static void expectRect(const char *case_name, const char *field, CGRect actual,
                       CGRect expected, bool *case_passed) {
    char label[160];
    snprintf(label, sizeof(label), "%s.origin.x", field);
    expectNear(case_name, label, actual.origin.x, expected.origin.x, case_passed);
    snprintf(label, sizeof(label), "%s.origin.y", field);
    expectNear(case_name, label, actual.origin.y, expected.origin.y, case_passed);
    snprintf(label, sizeof(label), "%s.size.width", field);
    expectNear(case_name, label, actual.size.width, expected.size.width, case_passed);
    snprintf(label, sizeof(label), "%s.size.height", field);
    expectNear(case_name, label, actual.size.height, expected.size.height, case_passed);
}

static void expectShiftedRect(const char *case_name, const char *field, CGRect actual,
                              CGRect base, double offset_x, double offset_y,
                              bool *case_passed) {
    CGRect shifted = CGRectOffset(base, offset_x, offset_y);
    expectRect(case_name, field, actual, shifted, case_passed);
}

static void expectValidRect(const char *case_name, const char *field, CGRect rect,
                            CGRect bounds, bool *case_passed) {
    char label[160];
    expectTrue(case_name, field, isfinite(rect.origin.x) && isfinite(rect.origin.y) &&
               isfinite(rect.size.width) && isfinite(rect.size.height), case_passed);
    expectTrue(case_name, field, rect.size.width >= 0.0 && rect.size.height >= 0.0,
               case_passed);
    double tolerance = 1e-7 * fmax(1.0, fmax(bounds.size.width, bounds.size.height));
    snprintf(label, sizeof(label), "%s.inside.bounds", field);
    expectTrue(case_name, label,
               CGRectGetMinX(rect) >= CGRectGetMinX(bounds) - tolerance &&
               CGRectGetMinY(rect) >= CGRectGetMinY(bounds) - tolerance &&
               CGRectGetMaxX(rect) <= CGRectGetMaxX(bounds) + tolerance &&
               CGRectGetMaxY(rect) <= CGRectGetMaxY(bounds) + tolerance,
               case_passed);
}

static void printCaseResult(const char *case_name, bool passed,
                            const CMWorkspaceLayout *layout, double source_aspect) {
    double ratio = layout->video.size.height > 0.0
        ? layout->video.size.width / layout->video.size.height
        : NAN;
    char ratio_text[48];
    if (isfinite(ratio)) {
        snprintf(ratio_text, sizeof(ratio_text), "%.6f", ratio);
    } else if (layout->video.size.width == 0.0 && layout->video.size.height == 0.0) {
        snprintf(ratio_text, sizeof(ratio_text), "empty/aspect=%.6f", source_aspect);
    } else {
        snprintf(ratio_text, sizeof(ratio_text), "n/a");
    }
    g_total_cases++;
    if (passed) {
        g_passed_cases++;
    }
    printf("%s %-46s viewport=(%8.3f,%8.3f,%8.3f,%8.3f) ratio=%s dock=%c(%8.3f,%8.3f,%8.3f,%8.3f) rail=(%8.3f,%8.3f,%7.3f,%8.3f)\n",
           passed ? "PASS" : "FAIL", case_name,
           layout->video.origin.x, layout->video.origin.y,
           layout->video.size.width, layout->video.size.height, ratio_text,
           layout->side ? 'S' : 'B',
           layout->dock.origin.x, layout->dock.origin.y,
           layout->dock.size.width, layout->dock.size.height,
           layout->rail.origin.x, layout->rail.origin.y,
           layout->rail.size.width, layout->rail.size.height);
}

static void validateCase(const char *case_name, CGRect area, double source_aspect,
                         bool rail_open) {
    bool passed = true;
    CMWorkspaceLayout layout = CMComputeWorkspace(area, source_aspect, rail_open);
    double width = fmax(0.0, area.size.width);
    double height = fmax(0.0, area.size.height);
    double aspect = (!isfinite(source_aspect) || source_aspect <= 0.0)
        ? 16.0 / 9.0 : source_aspect;
    double status = fmin(height, 44.0);
    double extra = (width < 660.0 && height >= 425.0) ? 46.0 : 0.0;
    double param_y = fmin(height, status + extra);
    double upper = fmin(height, param_y + (height < 640.0 ? 64.0 : 76.0));
    double space = height - upper;
    double row_cap = width < 428.0 ? 178.0 : width < 660.0 ? 124.0 : height < 640.0 ? 70.0 : 88.0;
    double row = fmin(space * 0.72, row_cap);
    double rail_width = fmin(88.0, width / 3.0);
    double usable = width - (rail_open ? rail_width : 0.0);
    double columns = space >= 368.0 ? 2.0 : space >= 266.0 ? 3.0 : 4.0;
    double minimum_dock = columns * 52.0 + 8.0;
    double maximum_dock = columns * 68.0 + 8.0;
    double wide_fit = fmin(width, (space - row) * aspect);
    double side_fit = fmin(width - minimum_dock, space * aspect);
    bool expected_side = space >= 210.0 && width >= minimum_dock + 216.0 && usable >= minimum_dock + 96.0 &&
        side_fit > 1.035 * wide_fit;
    double dock_width = expected_side
        ? fmax(minimum_dock, fmin(maximum_dock, round(width - space * aspect)))
        : 0.0;
    double middle = space - (expected_side ? 0.0 : row);
    double horizontal_available = usable - dock_width;
    double video_width = fmin(horizontal_available, middle * aspect);
    double video_height = video_width / aspect;
    double video_x = area.origin.x + fmin((width - dock_width - video_width) / 2.0,
                                          horizontal_available - video_width);
    double video_y = area.origin.y + upper + (middle - video_height) / 2.0;
    CGRect bounds = CGRectMake(area.origin.x, area.origin.y, width, height);
    CGRect expected_top = CGRectMake(area.origin.x, area.origin.y, width, upper);
    CGRect expected_editor = expected_top;
    CGRect expected_dock = expected_side
        ? CGRectMake(area.origin.x + width - dock_width, area.origin.y + upper,
                     dock_width, space)
        : CGRectMake(area.origin.x, area.origin.y + height - row, width, row);
    CGRect expected_rail = CGRectMake(area.origin.x + width - dock_width - rail_width,
                                      area.origin.y + upper, rail_width, middle);
    CGRect expected_video = CGRectMake(video_x, video_y, video_width, video_height);

    if (rail_open) {
        CMWorkspaceLayout folded = CMComputeWorkspace(area, source_aspect, false);
        expectTrue(case_name, "rail.toggle.same.edge", folded.side == layout.side, &passed);
        expectRect(case_name, "rail.toggle.stationary.dock", layout.dock, folded.dock, &passed);
    }
    CMWorkspaceLayout fitted = CMFittedChrome(layout, rail_open);
    expectValidRect(case_name, "chrome.top", fitted.top, bounds, &passed);
    expectValidRect(case_name, "chrome.dock", fitted.dock, bounds, &passed);
    expectValidRect(case_name, "chrome.video", fitted.video, bounds, &passed);
    expectValidRect(case_name, "chrome.rail", fitted.rail, bounds, &passed);
    expectNear(case_name,"chrome.aspect",fitted.video.size.width,fitted.video.size.height*aspect,&passed);
    expectTrue(case_name,"chrome.area",fitted.video.size.width >= layout.video.size.width-1e-6,&passed);
    if (rail_open) expectTrue(case_name, "chrome.noOcclusion",
        CGRectGetMaxX(fitted.video) <= CGRectGetMinX(fitted.rail)+1e-6 ||
        CGRectGetMaxY(fitted.video) <= CGRectGetMinY(fitted.rail)+1e-6,&passed);
    expectTrue(case_name, "side.mode", layout.side == expected_side, &passed);
    expectRect(case_name, "top", layout.top, expected_top, &passed);
    expectRect(case_name, "editor", layout.editor, expected_editor, &passed);
    expectRect(case_name, "dock", layout.dock, expected_dock, &passed);
    expectRect(case_name, "rail", layout.rail, expected_rail, &passed);
    expectRect(case_name, "video", layout.video, expected_video, &passed);

    expectValidRect(case_name, "top", layout.top, bounds, &passed);
    expectValidRect(case_name, "editor", layout.editor, bounds, &passed);
    expectValidRect(case_name, "dock", layout.dock, bounds, &passed);
    expectValidRect(case_name, "rail", layout.rail, bounds, &passed);
    expectValidRect(case_name, "video", layout.video, bounds, &passed);

    expectTrue(case_name, "editor.height.nonnegative",
               layout.editor.size.height >= 0.0, &passed);
    if (layout.side) {
        char label[160];
        expectTrue(case_name, "dock.capacity.minimum",
                   layout.dock.size.width >= minimum_dock - 1e-7, &passed);
        expectNear(case_name, "dock.anchor.right", CGRectGetMaxX(layout.dock),
                   CGRectGetMaxX(bounds), &passed);
        expectNear(case_name, "dock.anchor.top", CGRectGetMinY(layout.dock),
                   area.origin.y + upper, &passed);
        expectNear(case_name, "dock.height", layout.dock.size.height, space, &passed);
        snprintf(label, sizeof(label), "dock.width.maximum");
        expectTrue(case_name, label, layout.dock.size.width <= maximum_dock + 1e-7,
                   &passed);
        expectNear(case_name, "rail.adjacent.left", CGRectGetMaxX(layout.rail),
                   CGRectGetMinX(layout.dock), &passed);
        expectTrue(case_name, "video.before.dock",
                   CGRectGetMaxX(layout.video) <= CGRectGetMinX(layout.dock) + 1e-7,
                   &passed);
        if (rail_open) {
            expectTrue(case_name, "video.before.open.rail",
                       CGRectGetMaxX(layout.video) <= CGRectGetMinX(layout.rail) + 1e-7,
                       &passed);
        }
    } else {
        expectNear(case_name, "dock.anchor.bottom", CGRectGetMaxY(layout.dock),
                   CGRectGetMaxY(bounds), &passed);
        expectNear(case_name, "dock.width.full", layout.dock.size.width, width, &passed);
        expectNear(case_name, "dock.height.row", layout.dock.size.height, row, &passed);
        expectTrue(case_name, "video.above.dock",
                   CGRectGetMaxY(layout.video) <= CGRectGetMinY(layout.dock) + 1e-7,
                   &passed);
        expectTrue(case_name, "rail.above.dock",
                   CGRectGetMaxY(layout.rail) <= CGRectGetMinY(layout.dock) + 1e-7,
                   &passed);
    }
    expectNear(case_name, "rail.width", layout.rail.size.width, rail_width, &passed);
    expectNear(case_name, "video.aspect.relation",
               layout.video.size.height * aspect, layout.video.size.width, &passed);
    if (layout.video.size.height > 0.0) {
        expectNear(case_name, "video.aspect.actual",
                   layout.video.size.width / layout.video.size.height, aspect, &passed);
    }
    expectNear(case_name, "video.center.in.content",
               CGRectGetMidY(layout.video),
               area.origin.y + upper + middle / 2.0, &passed);
    expectTrue(case_name, "video.inside.available.width",
               CGRectGetMinX(layout.video) >= area.origin.x - 1e-7 &&
               CGRectGetMaxX(layout.video) <= area.origin.x + horizontal_available + 1e-7,
               &passed);

    if ((area.origin.x != 0.0 || area.origin.y != 0.0) &&
        area.size.width >= 0.0 && area.size.height >= 0.0) {
        CMWorkspaceLayout base = CMComputeWorkspace(
            CGRectMake(0.0, 0.0, area.size.width, area.size.height), source_aspect, rail_open);
        expectTrue(case_name, "offset.side", layout.side == base.side, &passed);
        expectShiftedRect(case_name, "offset.top", layout.top, base.top,
                          area.origin.x, area.origin.y, &passed);
        expectShiftedRect(case_name, "offset.editor", layout.editor, base.editor,
                          area.origin.x, area.origin.y, &passed);
        expectShiftedRect(case_name, "offset.dock", layout.dock, base.dock,
                          area.origin.x, area.origin.y, &passed);
        expectShiftedRect(case_name, "offset.rail", layout.rail, base.rail,
                          area.origin.x, area.origin.y, &passed);
        expectShiftedRect(case_name, "offset.video", layout.video, base.video,
                          area.origin.x, area.origin.y, &passed);
    }

    printCaseResult(case_name, passed, &layout, aspect);
}

typedef struct {
    const char *name;
    double aspect;
} AspectEntry;

typedef struct {
    const char *name;
    CGRect area;
} WindowEntry;

typedef struct {
    const char *name;
    CGRect area;
    double aspect;
    bool rail_open;
    bool side;
    CGRect top;
    CGRect editor;
    CGRect dock;
    CGRect rail;
    CGRect video;
} Snapshot;

static void validateSnapshot(const Snapshot *snapshot) {
    bool passed = true;
    CMWorkspaceLayout layout = CMComputeWorkspace(
        snapshot->area, snapshot->aspect, snapshot->rail_open);
    expectTrue(snapshot->name, "snapshot.side", layout.side == snapshot->side, &passed);
    expectRect(snapshot->name, "snapshot.top", layout.top, snapshot->top, &passed);
    expectRect(snapshot->name, "snapshot.editor", layout.editor, snapshot->editor, &passed);
    expectRect(snapshot->name, "snapshot.dock", layout.dock, snapshot->dock, &passed);
    expectRect(snapshot->name, "snapshot.rail", layout.rail, snapshot->rail, &passed);
    expectRect(snapshot->name, "snapshot.video", layout.video, snapshot->video, &passed);
    printCaseResult(snapshot->name, passed, &layout, snapshot->aspect);
}

int main(void) {
    const AspectEntry standards[] = {
        {"4:3", 4.0 / 3.0},
        {"3:2", 3.0 / 2.0},
        {"16:10", 16.0 / 10.0},
        {"16:9", 16.0 / 9.0},
        {"18:9", 18.0 / 9.0},
        {"19.5:9", 19.5 / 9.0},
        {"20:9", 20.0 / 9.0},
        {"21:9", 21.0 / 9.0},
    };
    const WindowEntry orientations[] = {
        {"portrait-768x1024", CGRectMake(0.0, 0.0, 768.0, 1024.0)},
        {"landscape-1024x768", CGRectMake(0.0, 0.0, 1024.0, 768.0)},
    };
    const WindowEntry safe_areas[] = {
        {"safe/portrait-offset-24x40-720x944", CGRectMake(24.0, 40.0, 720.0, 944.0)},
        {"safe/landscape-offset-44x20-936x720", CGRectMake(44.0, 20.0, 936.0, 720.0)},
    };
    const WindowEntry extremes[] = {
        {"extreme/zero-0x0", CGRectMake(0.0, 0.0, 0.0, 0.0)},
        {"extreme/width-only-320x0", CGRectMake(5.0, 7.0, 320.0, 0.0)},
        {"extreme/height-only-0x300", CGRectMake(5.0, 7.0, 0.0, 300.0)},
        {"extreme/negative-40x20", CGRectMake(9.0, 11.0, -40.0, -20.0)},
        {"extreme/tiny-72x54", CGRectMake(11.0, 17.0, 72.0, 54.0)},
        {"extreme/small-300x90", CGRectMake(30.0, 12.0, 300.0, 90.0)},
        {"extreme/compact-500x320", CGRectMake(20.0, 10.0, 500.0, 320.0)},
        {"extreme/narrow-640x480", CGRectMake(0.0, 0.0, 640.0, 480.0)},
        {"extreme/large-4096x2732", CGRectMake(0.0, 0.0, 4096.0, 2732.0)},
        {"extreme/boundary-427.5x639.5", CGRectMake(0.0, 0.0, 427.5, 639.5)},
    };
    const AspectEntry extra_aspects[] = {
        {"1:1", 1.0},
        {"9:16", 9.0 / 16.0},
        {"4:5", 4.0 / 5.0},
        {"2.39:1", 2.39},
        {"3:1", 3.0},
        {"32:9", 32.0 / 9.0},
        {"0.1:1", 0.1},
        {"100:1", 100.0},
    };
    const AspectEntry invalid_aspects[] = {
        {"zero", 0.0},
        {"negative", -1.0},
        {"NaN", NAN},
        {"positive-infinity", INFINITY},
        {"negative-infinity", -INFINITY},
    };
    char case_name[160];

    for (size_t orientation_index = 0;
         orientation_index < sizeof(orientations) / sizeof(orientations[0]);
         orientation_index++) {
        for (size_t aspect_index = 0;
             aspect_index < sizeof(standards) / sizeof(standards[0]);
             aspect_index++) {
            for (int rail_index = 0; rail_index < 2; rail_index++) {
                bool rail_open = rail_index == 1;
                snprintf(case_name, sizeof(case_name), "grid/%s/src=%s/rail=%s",
                         orientations[orientation_index].name,
                         standards[aspect_index].name,
                         rail_open ? "open" : "closed");
                validateCase(case_name, orientations[orientation_index].area,
                             standards[aspect_index].aspect, rail_open);
            }
        }
    }

    const double safe_aspects[] = {16.0 / 9.0, 4.0 / 3.0};
    for (size_t safe_index = 0;
         safe_index < sizeof(safe_areas) / sizeof(safe_areas[0]);
         safe_index++) {
        for (int rail_index = 0; rail_index < 2; rail_index++) {
            bool rail_open = rail_index == 1;
            snprintf(case_name, sizeof(case_name), "%s/src=%.2f/rail=%s",
                     safe_areas[safe_index].name, safe_aspects[safe_index],
                     rail_open ? "open" : "closed");
            validateCase(case_name, safe_areas[safe_index].area,
                         safe_aspects[safe_index], rail_open);
        }
    }

    for (size_t extreme_index = 0;
         extreme_index < sizeof(extremes) / sizeof(extremes[0]);
         extreme_index++) {
        for (int rail_index = 0; rail_index < 2; rail_index++) {
            bool rail_open = rail_index == 1;
            snprintf(case_name, sizeof(case_name), "%s/src=16:9/rail=%s",
                     extremes[extreme_index].name, rail_open ? "open" : "closed");
            validateCase(case_name, extremes[extreme_index].area,
                         16.0 / 9.0, rail_open);
        }
    }

    for (size_t orientation_index = 0;
         orientation_index < sizeof(orientations) / sizeof(orientations[0]);
         orientation_index++) {
        for (size_t aspect_index = 0;
             aspect_index < sizeof(extra_aspects) / sizeof(extra_aspects[0]);
             aspect_index++) {
            for (int rail_index = 0; rail_index < 2; rail_index++) {
                bool rail_open = rail_index == 1;
                snprintf(case_name, sizeof(case_name), "source/%s/src=%s/rail=%s",
                         orientations[orientation_index].name,
                         extra_aspects[aspect_index].name,
                         rail_open ? "open" : "closed");
                validateCase(case_name, orientations[orientation_index].area,
                             extra_aspects[aspect_index].aspect, rail_open);
            }
        }
    }

    for (size_t aspect_index = 0;
         aspect_index < sizeof(invalid_aspects) / sizeof(invalid_aspects[0]);
         aspect_index++) {
        for (int rail_index = 0; rail_index < 2; rail_index++) {
            bool rail_open = rail_index == 1;
            snprintf(case_name, sizeof(case_name), "fallback/landscape/src=%s/rail=%s",
                     invalid_aspects[aspect_index].name, rail_open ? "open" : "closed");
            validateCase(case_name, orientations[1].area,
                         invalid_aspects[aspect_index].aspect, rail_open);
        }
    }

    const Snapshot snapshots[] = {
        {
            "golden/portrait-16:9-rail-closed",
            CGRectMake(0.0, 0.0, 768.0, 1024.0), 16.0 / 9.0, false, false,
            CGRectMake(0.0, 0.0, 768.0, 120.0),
            CGRectMake(0.0, 0.0, 768.0, 120.0),
            CGRectMake(0.0, 936.0, 768.0, 88.0),
            CGRectMake(680.0, 120.0, 88.0, 816.0),
            CGRectMake(0.0, 312.0, 768.0, 432.0),
        },
        {
            "golden/portrait-16:9-rail-open",
            CGRectMake(0.0, 0.0, 768.0, 1024.0), 16.0 / 9.0, true, false,
            CGRectMake(0.0, 0.0, 768.0, 120.0),
            CGRectMake(0.0, 0.0, 768.0, 120.0),
            CGRectMake(0.0, 936.0, 768.0, 88.0),
            CGRectMake(680.0, 120.0, 88.0, 816.0),
            CGRectMake(0.0, 336.75, 680.0, 382.5),
        },
        {
            "golden/landscape-16:9-rail-closed",
            CGRectMake(0.0, 0.0, 1024.0, 768.0), 16.0 / 9.0, false, false,
            CGRectMake(0.0, 0.0, 1024.0, 120.0),
            CGRectMake(0.0, 0.0, 1024.0, 120.0),
            CGRectMake(0.0, 680.0, 1024.0, 88.0),
            CGRectMake(936.0, 120.0, 88.0, 560.0),
            CGRectMake(128.0 / 9.0, 120.0, 8960.0 / 9.0, 560.0),
        },
        {
            "golden/landscape-16:9-rail-open",
            CGRectMake(0.0, 0.0, 1024.0, 768.0), 16.0 / 9.0, true, false,
            CGRectMake(0.0, 0.0, 1024.0, 120.0),
            CGRectMake(0.0, 0.0, 1024.0, 120.0),
            CGRectMake(0.0, 680.0, 1024.0, 88.0),
            CGRectMake(936.0, 120.0, 88.0, 560.0),
            CGRectMake(0.0, 136.75, 936.0, 526.5),
        },
        {
            "golden/landscape-4:3-side-rail-closed",
            CGRectMake(0.0, 0.0, 1024.0, 768.0), 4.0 / 3.0, false, true,
            CGRectMake(0.0, 0.0, 1024.0, 120.0),
            CGRectMake(0.0, 0.0, 1024.0, 120.0),
            CGRectMake(880.0, 120.0, 144.0, 648.0),
            CGRectMake(792.0, 120.0, 88.0, 648.0),
            CGRectMake(8.0, 120.0, 864.0, 648.0),
        },
        {
            "golden/landscape-4:3-side-rail-open",
            CGRectMake(0.0, 0.0, 1024.0, 768.0), 4.0 / 3.0, true, true,
            CGRectMake(0.0, 0.0, 1024.0, 120.0),
            CGRectMake(0.0, 0.0, 1024.0, 120.0),
            CGRectMake(880.0, 120.0, 144.0, 648.0),
            CGRectMake(792.0, 120.0, 88.0, 648.0),
            CGRectMake(0.0, 147.0, 792.0, 594.0),
        },
    };
    for (size_t snapshot_index = 0;
         snapshot_index < sizeof(snapshots) / sizeof(snapshots[0]);
         snapshot_index++) {
        validateSnapshot(&snapshots[snapshot_index]);
    }

    const CGSize windows[] = {{1112,834},{1000,600},{900,600},{960,540},{800,400},
        {780,360},{880,396},{840,360},{772,480},{392,850},{569,419},{570,420},
        {320,668},{699,519},{700,520},{571,527}};
    const CGFloat sources[] = {16./9.,4./3.,1.,2.39,9./16.,NAN};
    for (size_t i=0; i<sizeof(windows)/sizeof(*windows); i++)
    for (int j=0; j<6; j++) for (int swap=0; swap<2; swap++) for (int open=0; open<2; open++) {
        CGSize size=windows[i];
        CGRect safe=CGRectMake(9,13,swap?size.height:size.width,swap?size.width:size.height);
        CMWorkspaceLayout m=CMPreviewWorkspace(safe,sources[j],open);
        const bool tray=m.rail.size.width==safe.size.width;
        bool ok=true;
        char name[96];
        snprintf(name,sizeof(name),"preview/%gx%g/%g/%d",safe.size.width,safe.size.height,sources[j],open);
        g_total_cases++;
        expectTrue(name,"fit",CGRectContainsRect(CGRectInset(safe,-.01,-.01),m.video),&ok);
        expectNear(name,"aspect",m.video.size.width/m.video.size.height,isfinite(sources[j])?sources[j]:16./9.,&ok);
        expectTrue(name,"header",CGRectGetMinY(m.video)>=CGRectGetMaxY(m.top)-.01,&ok);
        expectTrue(name,"controls",m.dock.size.height>=56 && m.top.size.height>=56,&ok);
        if (open) expectTrue(name,"rail",tray ? CGRectGetMaxY(m.video)<=CGRectGetMinY(m.rail)+.01 :
            CGRectGetMaxX(m.video)<=CGRectGetMinX(m.rail)+.01,&ok);
        if (tray) expectNear(name,"full width",m.video.size.width,safe.size.width,&ok);
        if (ok) g_passed_cases++;
    }
    printf("SUMMARY cases=%d passed=%d failed=%d checks=%d check_failures=%d\n",
           g_total_cases, g_passed_cases, g_total_cases - g_passed_cases,
           g_total_checks, g_total_failures);
    return g_total_failures == 0 ? 0 : 1;
}
