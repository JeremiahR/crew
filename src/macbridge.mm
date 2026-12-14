#include "macbridge.h"

#import <AppKit/AppKit.h>

#include <QGuiApplication>

namespace {

bool isCocoaPlatform() {
    return QGuiApplication::platformName() == QLatin1String("cocoa");
}

NSWindow *nsWindowFor(QWindow *window) {
    if (!window || !isCocoaPlatform())
        return nil;
    NSView *view = (__bridge NSView *)reinterpret_cast<void *>(window->winId());
    return view ? [view window] : nil;
}

NSColor *nsColorFromQColor(const QColor &c) {
    if (!c.isValid())
        return [NSColor windowBackgroundColor];
    return [NSColor colorWithSRGBRed:c.redF() green:c.greenF() blue:c.blueF() alpha:c.alphaF()];
}

NSAppearance *appearanceFor(bool light) {
    return [NSAppearance appearanceNamed:(light ? NSAppearanceNameAqua : NSAppearanceNameDarkAqua)];
}

static NSString *const kCrewVibrancyId = @"crew.vibrancy";

} // namespace

MacBridge::MacBridge(QObject *parent) : QObject(parent) {}

int MacBridge::trafficLightWidth() const { return isCocoaPlatform() ? 78 : 0; }

int MacBridge::titleBarHeight() const { return isCocoaPlatform() ? 38 : 0; }

void MacBridge::attachWindow(QWindow *window, bool light, const QColor &background) {
    if (!isCocoaPlatform())
        return;
    @autoreleasepool {
        NSWindow *nsWin = nsWindowFor(window);
        if (!nsWin)
            return;

        nsWin.styleMask |= NSWindowStyleMaskFullSizeContentView;
        nsWin.titlebarAppearsTransparent = YES;
        nsWin.titleVisibility = NSWindowTitleHidden;
        nsWin.movableByWindowBackground = NO;
        nsWin.appearance = appearanceFor(light);

        bool hasVibrancy = false;
        NSView *contentView = nsWin.contentView;
        NSView *frameView = contentView ? contentView.superview : nil;
        if (contentView && frameView) {
            NSVisualEffectView *effectView = nil;
            for (NSView *sub in frameView.subviews) {
                if ([sub isKindOfClass:[NSVisualEffectView class]]
                    && [sub.identifier isEqualToString:kCrewVibrancyId]) {
                    effectView = static_cast<NSVisualEffectView *>(sub);
                    break;
                }
            }
            if (!effectView) {
                effectView = [[NSVisualEffectView alloc] initWithFrame:frameView.bounds];
                effectView.autoresizingMask = NSViewWidthSizable | NSViewHeightSizable;
                effectView.blendingMode = NSVisualEffectBlendingModeBehindWindow;
                effectView.material = NSVisualEffectMaterialSidebar;
                effectView.state = NSVisualEffectStateFollowsWindowActiveState;
                effectView.identifier = kCrewVibrancyId;
                [frameView addSubview:effectView positioned:NSWindowBelow relativeTo:contentView];
            }
            nsWin.opaque = NO;
            nsWin.backgroundColor = [NSColor clearColor];
            hasVibrancy = true;
        } else {
            nsWin.backgroundColor = nsColorFromQColor(background);
        }

        const bool wasActive = m_active;
        const bool wasVibrancy = m_vibrancy;
        m_active = true;
        m_vibrancy = hasVibrancy;
        if (m_active != wasActive || m_vibrancy != wasVibrancy)
            emit changed();
    }
}

void MacBridge::updateAppearance(QWindow *window, bool light, const QColor &background) {
    if (!isCocoaPlatform())
        return;
    @autoreleasepool {
        NSWindow *nsWin = nsWindowFor(window);
        if (!nsWin)
            return;
        nsWin.appearance = appearanceFor(light);
        if (!m_vibrancy)
            nsWin.backgroundColor = nsColorFromQColor(background);
    }
}

void MacBridge::setDockBadge(int count) {
    if (!isCocoaPlatform())
        return;
    @autoreleasepool {
        if (!NSApp)
            return;
        NSApp.dockTile.badgeLabel = count > 0 ? [NSString stringWithFormat:@"%d", count] : @"";
    }
}

void MacBridge::requestAttention() {
    if (!isCocoaPlatform())
        return;
    @autoreleasepool {
        if (NSApp && !NSApp.active)
            [NSApp requestUserAttention:NSInformationalRequest];
    }
}

void MacBridge::zoomWindow(QWindow *window) {
    if (!isCocoaPlatform())
        return;
    @autoreleasepool {
        if (NSWindow *nsWin = nsWindowFor(window))
            [nsWin performZoom:nil];
    }
}

void MacBridge::minimizeWindow(QWindow *window) {
    if (!isCocoaPlatform())
        return;
    @autoreleasepool {
        if (NSWindow *nsWin = nsWindowFor(window))
            [nsWin performMiniaturize:nil];
    }
}

void MacBridge::hideApp() {
    if (!isCocoaPlatform())
        return;
    @autoreleasepool {
        if (NSApp)
            [NSApp hide:nil];
    }
}
