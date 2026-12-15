#include "streammodel.h"

#include <QHash>
#include <QSet>

StreamModel::StreamModel(QObject *parent) : QAbstractListModel(parent) {}

int StreamModel::rowCount(const QModelIndex &parent) const {
    return parent.isValid() ? 0 : int(m_rows.size());
}

QVariant StreamModel::data(const QModelIndex &index, int role) const {
    if (role != EntryRole || !index.isValid() || index.row() >= m_rows.size())
        return {};
    return m_rows.at(index.row()).entry;
}

QHash<int, QByteArray> StreamModel::roleNames() const {
    return {{EntryRole, "entry"}};
}

int StreamModel::firstOpenDecision() const {
    for (qsizetype i = 0; i < m_rows.size(); ++i) {
        const QVariantMap &e = m_rows.at(i).entry;
        if (e.value("kind").toString() == QLatin1String("decision") && e.value("state").toString() == QLatin1String("open"))
            return int(i);
    }
    return -1;
}

QString StreamModel::identity(const QVariantMap &entry) {
    const QString kind = entry.value("kind").toString();
    const qint64 at = entry.value("at").toLongLong();
    // What was said keeps the moment it began, here and on the primary;
    // its key comes only once it's posted.
    if (at && (kind == QLatin1String("you") || kind == QLatin1String("crew") || kind == QLatin1String("action")
               || kind == QLatin1String("note")))
        return QStringLiteral("said/%1/%2").arg(kind).arg(at);
    const QString key = entry.value("key").toString();
    if (!key.isEmpty())
        return QStringLiteral("key/") + key;
    return QStringLiteral("at/%1/%2").arg(kind).arg(at);
}

void StreamModel::setEntries(const QVariantList &entries) {
    QList<Row> next;
    next.reserve(entries.size());
    QHash<QString, int> seen;
    for (const QVariant &v : entries) {
        Row row{identity(v.toMap()), v.toMap()};
        // Two that look the same are still two rows.
        if (const int n = seen.value(row.id); n > 0 || seen.contains(row.id)) {
            seen[row.id] = n + 1;
            row.id += QStringLiteral("#%1").arg(n + 1);
        } else {
            seen.insert(row.id, 0);
        }
        next.append(std::move(row));
    }

    const int before = count();
    QSet<QString> wanted;
    for (const Row &row : std::as_const(next))
        wanted.insert(row.id);

    // Rows that went, in runs, last first.
    for (qsizetype i = m_rows.size() - 1; i >= 0;) {
        if (wanted.contains(m_rows.at(i).id)) {
            --i;
            continue;
        }
        qsizetype first = i;
        while (first > 0 && !wanted.contains(m_rows.at(first - 1).id))
            --first;
        beginRemoveRows({}, int(first), int(i));
        m_rows.remove(first, i - first + 1);
        endRemoveRows();
        i = first - 1;
    }

    // Then, in order: the same row changed, one moved, or a new one.
    QSet<QString> present;
    for (const Row &row : std::as_const(m_rows))
        present.insert(row.id);
    for (qsizetype i = 0; i < next.size(); ++i) {
        const Row &want = next.at(i);
        if (i < m_rows.size() && m_rows.at(i).id == want.id) {
            if (m_rows.at(i).entry != want.entry) {
                m_rows[i].entry = want.entry;
                const QModelIndex at = index(int(i));
                emit dataChanged(at, at, {EntryRole});
            }
            continue;
        }
        qsizetype from = -1;
        if (present.contains(want.id))
            for (qsizetype j = i + 1; j < m_rows.size(); ++j)
                if (m_rows.at(j).id == want.id) {
                    from = j;
                    break;
                }
        if (from >= 0) {
            beginMoveRows({}, int(from), int(from), {}, int(i));
            m_rows.move(from, i);
            endMoveRows();
            if (m_rows.at(i).entry != want.entry) {
                m_rows[i].entry = want.entry;
                const QModelIndex at = index(int(i));
                emit dataChanged(at, at, {EntryRole});
            }
            continue;
        }
        // A run of new rows goes in at once.
        qsizetype last = i;
        while (last + 1 < next.size() && !present.contains(next.at(last + 1).id))
            ++last;
        beginInsertRows({}, int(i), int(last));
        for (qsizetype k = i; k <= last; ++k)
            m_rows.insert(k, next.at(k));
        endInsertRows();
        i = last;
    }

    if (count() != before)
        emit countChanged();
}
