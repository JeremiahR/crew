#pragma once

#include <QString>
#include <QTimer>

#include <memory>

#include "daemon.h"

// A crewd inside the window's own process, its loop turned by Qt's: look
// mode's, so a screenshot never starts or resizes the real agents, and the
// tests'. The window still reaches it through its socket, as it would any.
class EmbeddedCrewd {
public:
    EmbeddedCrewd(const QString &stateDirectory, const QString &socketPath,
                  const std::map<std::string, crewd::Strings> &programs = {})
        : m_daemon(std::make_unique<crewd::Daemon>(stateDirectory.toStdString(), socketPath.toStdString(), programs)) {
        m_daemon->listen();
        QObject::connect(&m_pump, &QTimer::timeout, [] { crewd::Loop::instance().runOnce(0); });
        m_pump.start(2);
    }
    ~EmbeddedCrewd() {
        m_daemon.reset();
        // What the daemon left for its loop, done while it's still turning.
        crewd::Loop::instance().runOnce(0);
    }

    crewd::Daemon &daemon() const { return *m_daemon; }
    QString socketPath() const { return QString::fromStdString(m_daemon->socketPath()); }

private:
    std::unique_ptr<crewd::Daemon> m_daemon;
    QTimer m_pump;
};
