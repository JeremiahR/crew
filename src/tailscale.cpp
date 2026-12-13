#include "tailscale.h"

#include <QFileInfo>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QRegularExpression>
#include <QSet>
#include <QStandardPaths>
#include <QVariantMap>

#include <algorithm>

namespace {

bool isMobileOrTv(const QString &os) {
    return os.compare(QLatin1String("iOS"), Qt::CaseInsensitive) == 0
        || os.compare(QLatin1String("tvOS"), Qt::CaseInsensitive) == 0
        || os.compare(QLatin1String("android"), Qt::CaseInsensitive) == 0;
}

QString preferredIp(const QJsonArray &ips) {
    QString fallback;
    for (const QJsonValue &value : ips) {
        const QString ip = value.toString().trimmed();
        if (ip.isEmpty())
            continue;
        if (!ip.contains(QLatin1Char(':')))
            return ip;
        if (fallback.isEmpty())
            fallback = ip;
    }
    return fallback;
}

QString trimDots(QString s) {
    while (s.startsWith(QLatin1Char('.')))
        s.remove(0, 1);
    while (s.endsWith(QLatin1Char('.')))
        s.chop(1);
    return s;
}

} // namespace

QString tailscaleProgram() {
    if (qEnvironmentVariableIsSet("CREW_TAILSCALE"))
        return qEnvironmentVariable("CREW_TAILSCALE");
    if (const QString found = QStandardPaths::findExecutable(QStringLiteral("tailscale")); !found.isEmpty())
        return found;
#ifdef Q_OS_MACOS
    // Apps opened from Finder have a minimal PATH, and the standalone/App Store
    // macOS Tailscale ships its CLI inside the bundle.
    for (const QString &candidate : {QStringLiteral("/opt/homebrew/bin/tailscale"),
                                     QStringLiteral("/usr/local/bin/tailscale"),
                                     QStringLiteral("/Applications/Tailscale.app/Contents/MacOS/Tailscale")}) {
        if (QFileInfo(candidate).isExecutable())
            return candidate;
    }
#endif
    return {};
}

QVariantList parseTailscaleStatus(const QByteArray &json) {
    const QJsonDocument doc = QJsonDocument::fromJson(json);
    if (!doc.isObject())
        return {};
    const QJsonObject root = doc.object();
    if (root.value(QStringLiteral("BackendState")).toString() != QLatin1String("Running"))
        return {};

    const QJsonObject tailnet = root.value(QStringLiteral("CurrentTailnet")).toObject();
    QString magicSuffix = tailnet.value(QStringLiteral("MagicDNSSuffix")).toString();
    if (magicSuffix.isEmpty())
        magicSuffix = root.value(QStringLiteral("MagicDNSSuffix")).toString();
    magicSuffix = trimDots(magicSuffix);

    const bool magicDnsEnabled = tailnet.contains(QStringLiteral("MagicDNSEnabled"))
        ? tailnet.value(QStringLiteral("MagicDNSEnabled")).toBool()
        : !magicSuffix.isEmpty();

    const QJsonObject peers = root.value(QStringLiteral("Peer")).toObject();
    static const QRegularExpression whitespace(QStringLiteral("\\s"));

    QVariantList result;
    QSet<QString> seen;
    for (auto it = peers.begin(); it != peers.end(); ++it) {
        const QJsonObject peer = it.value().toObject();
        if (!peer.value(QStringLiteral("Online")).toBool())
            continue;

        const QString os = peer.value(QStringLiteral("OS")).toString().trimmed();
        if (isMobileOrTv(os))
            continue;

        const QString ip = preferredIp(peer.value(QStringLiteral("TailscaleIPs")).toArray());
        const QString dnsName = trimDots(peer.value(QStringLiteral("DNSName")).toString().trimmed());
        const QString hostName = peer.value(QStringLiteral("HostName")).toString().trimmed();

        QString shortName;
        if (!dnsName.isEmpty()) {
            const QString suffix = QLatin1Char('.') + magicSuffix;
            if (!magicSuffix.isEmpty() && dnsName.endsWith(suffix, Qt::CaseInsensitive))
                shortName = dnsName.left(dnsName.size() - suffix.size());
            else
                shortName = dnsName;
        }

        QString destination;
        if (magicDnsEnabled && !shortName.isEmpty())
            destination = shortName;
        else if (!ip.isEmpty())
            destination = ip;
        else if (!hostName.isEmpty())
            destination = hostName;

        if (destination.isEmpty() || destination.contains(whitespace)
            || destination.startsWith(QLatin1Char('-')) || destination == QLatin1String("local"))
            continue;

        const QString dedupKey = destination.toLower();
        if (seen.contains(dedupKey))
            continue;
        seen.insert(dedupKey);

        const QString displayName = !shortName.isEmpty() ? shortName
                                  : !hostName.isEmpty()  ? hostName
                                                         : destination;

        result.append(QVariantMap{
            {QStringLiteral("name"), displayName},
            {QStringLiteral("destination"), destination},
            {QStringLiteral("os"), os},
            {QStringLiteral("ip"), ip},
        });
    }

    std::sort(result.begin(), result.end(), [](const QVariant &a, const QVariant &b) {
        const QVariantMap ma = a.toMap(), mb = b.toMap();
        const int cmp = QString::compare(ma.value(QStringLiteral("name")).toString(),
                                         mb.value(QStringLiteral("name")).toString(), Qt::CaseInsensitive);
        if (cmp != 0)
            return cmp < 0;
        return QString::compare(ma.value(QStringLiteral("destination")).toString(),
                                mb.value(QStringLiteral("destination")).toString(), Qt::CaseInsensitive) < 0;
    });

    return result;
}
