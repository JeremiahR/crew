#pragma once

#include <QColor>
#include <QObject>
#include <QWindow>

// Native macOS AppKit integration (unified transparent titlebar, sidebar
// vibrancy, window appearance sync, Dock badge, and standard window actions).
// Safely no-ops on non-macOS platforms and when Qt runs offscreen (tests).
class MacBridge : public QObject {
    Q_OBJECT
    Q_PROPERTY(bool active READ active NOTIFY changed)
    Q_PROPERTY(bool vibrancy READ vibrancy NOTIFY changed)
    Q_PROPERTY(int trafficLightWidth READ trafficLightWidth CONSTANT)
    Q_PROPERTY(int titleBarHeight READ titleBarHeight CONSTANT)

public:
    explicit MacBridge(QObject *parent = nullptr);
    ~MacBridge() override = default;

    bool active() const { return m_active; }
    bool vibrancy() const { return m_vibrancy; }
    int trafficLightWidth() const;
    int titleBarHeight() const;

    Q_INVOKABLE void attachWindow(QWindow *window, bool light, const QColor &background);
    Q_INVOKABLE void updateAppearance(QWindow *window, bool light, const QColor &background);
    Q_INVOKABLE void setDockBadge(int count);
    Q_INVOKABLE void requestAttention();
    Q_INVOKABLE void zoomWindow(QWindow *window);
    Q_INVOKABLE void minimizeWindow(QWindow *window);
    Q_INVOKABLE void hideApp();

signals:
    void changed();

private:
    bool m_active = false;
    bool m_vibrancy = false;
};
