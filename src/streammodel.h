#pragma once

#include <QAbstractListModel>
#include <QVariantList>

// The Supervisor panel's rows: what was said, what happened, and decisions,
// oldest first, each a map under the role `entry`.
//
// The stream changes all the time, mostly at the end: a reply grows as it's
// said, a decision becomes how it ended, a line said here is replaced by the
// same line back from the primary. So rows are kept by who they are, not
// rebuilt: a changed row changes in place, and the list keeps its scroll
// position and its rows' sizes.
class StreamModel : public QAbstractListModel {
    Q_OBJECT
    Q_PROPERTY(int count READ count NOTIFY countChanged)

public:
    enum Role { EntryRole = Qt::UserRole + 1 };

    explicit StreamModel(QObject *parent = nullptr);

    int rowCount(const QModelIndex &parent = {}) const override;
    QVariant data(const QModelIndex &index, int role) const override;
    QHash<int, QByteArray> roleNames() const override;

    int count() const { return int(m_rows.size()); }
    QVariantMap entry(int row) const { return m_rows.value(row).entry; }

    // The row of the first decision still waiting for the person, or -1.
    Q_INVOKABLE int firstOpenDecision() const;

    // Makes the rows these entries, with as few changes as it takes.
    void setEntries(const QVariantList &entries);

    // Who an entry is, for as long as it's in the stream. A line said here
    // and the same line back from the primary are the same row.
    static QString identity(const QVariantMap &entry);

signals:
    void countChanged();

private:
    struct Row {
        QString id;
        QVariantMap entry;
    };
    QList<Row> m_rows;
};
