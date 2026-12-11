#include <QDir>
#include <QFile>
#include <QJsonDocument>
#include <QJsonObject>
#include <QLocalServer>
#include <QLocalSocket>
#include <QQmlApplicationEngine>
#include <QQmlContext>
#include <QQuickItem>
#include <QQuickStyle>
#include <QQuickWindow>
#include <QRegularExpression>
#include <QTemporaryDir>
#include <QSignalSpy>
#include <QtQml/qqml.h>
#include <QtTest>

#include "backend.h"
#include "terminalview.h"
#include "theme.h"
#include "translator.h"

namespace {

bool write(const QString &path, const QByteArray &contents) {
    QFile file(path);
    return file.open(QIODevice::WriteOnly) && file.write(contents) == contents.size();
}

int lines(const QString &path) {
    QFile file(path);
    return file.open(QIODevice::ReadOnly) ? file.readAll().count('\n') : 0;
}

// The window's item with this objectName. What a Repeater, ListView or Loader
// makes isn't a QObject child of the window, so findChild never finds it; walk
// the items instead. Popups aren't items: find those with findChild.
QQuickItem *item(QQuickItem *from, const QString &name) {
    for (auto *child : from->childItems()) {
        if (child->objectName() == name)
            return child;
        if (auto *found = item(child, name))
            return found;
    }
    return nullptr;
}

// A hyprctl that answers with response.json beside it and counts its calls.
QString fakeHyprctl(const QString &directory) {
    const QString command = directory + "/hyprctl";
    write(command, "#!/bin/bash\necho >> '" + directory.toUtf8() + "/calls'\ncat '" + directory.toUtf8()
                       + "/response.json'\n");
    QFile::setPermissions(command, QFile::ReadOwner | QFile::WriteOwner | QFile::ExeOwner);
    return command;
}

QJsonObject readCatalog(const QString &path) {
    QFile file(path);
    return file.open(QIODevice::ReadOnly) ? QJsonDocument::fromJson(file.readAll()).object() : QJsonObject();
}

// The placeholders in a text, sorted: %1 to %99, and the count (%n, %Ln).
QStringList placeholders(const QString &text) {
    static const QRegularExpression placeholder("%L?(?:[1-9][0-9]?|n)");
    QStringList found;
    for (auto it = placeholder.globalMatch(text); it.hasNext();)
        found << it.next().captured();
    found.sort();
    return found;
}

// Every text the sources hand to qsTr() or tr(), and whether a call passes it
// a count. It walks the code a token at a time, so a string never hides a
// comment or the other way round, C++'s adjacent literals join, and QML's
// single quotes count. A text that isn't a literal can't be in a catalog.
QMap<QString, bool> translatables(const QString &folder, QStringList *problems) {
    QMap<QString, bool> found;
    for (const QFileInfo &info : QDir(folder).entryInfoList({"*.qml", "*.js", "*.cpp", "*.h"}, QDir::Files)) {
        QFile file(info.filePath());
        if (!file.open(QIODevice::ReadOnly))
            continue;
        const QString code = QString::fromUtf8(file.readAll());
        qsizetype i = 0;
        auto literal = [&](QString *text) {
            const QChar quote = code[i++];
            for (; i < code.size() && code[i] != quote; ++i) {
                if (code[i] == '\\' && i + 1 < code.size()) {
                    const QChar escaped = code[++i];
                    const int digits = escaped == 'u' ? 4 : escaped == 'x' ? 2 : 0;
                    bool hex = false;
                    const ushort unit = code.mid(i + 1, digits).toUShort(&hex, 16);
                    if (digits && hex) {
                        *text += QChar(unit);
                        i += digits;
                    } else {
                        *text += escaped == 'n' ? QChar('\n') : escaped == 't' ? QChar('\t') : escaped;
                    }
                } else {
                    *text += code[i];
                }
            }
            ++i;
        };
        auto skipSpace = [&] {
            while (i < code.size() && code[i].isSpace())
                ++i;
        };
        while (i < code.size()) {
            const QChar c = code[i];
            if (code.mid(i, 2) == "//") {
                i = code.indexOf('\n', i);
                if (i < 0)
                    break;
            } else if (code.mid(i, 2) == "/*") {
                i = code.indexOf("*/", i + 2);
                if (i < 0)
                    break;
                i += 2;
            } else if (c == '"' || c == '\'') {
                QString skipped;
                literal(&skipped);
            } else if (c.isLetter() || c == '_') {
                const qsizetype start = i;
                while (i < code.size() && (code[i].isLetterOrNumber() || code[i] == '_'))
                    ++i;
                const QString word = code.mid(start, i - start);
                skipSpace();
                if ((word != "qsTr" && word != "tr") || i >= code.size() || code[i] != '(')
                    continue;
                ++i;
                skipSpace();
                if (i >= code.size() || (code[i] != '"' && code[i] != '\'')) {
                    *problems << info.fileName() + ": not a literal: " + code.mid(start, 40);
                    continue;
                }
                QString text;
                do {
                    literal(&text);
                    skipSpace();
                } while (i < code.size() && code[i] == '"');
                // The arguments after the text, to the call's closing parenthesis.
                int depth = 0, commas = 0;
                while (i < code.size()) {
                    const QChar d = code[i];
                    if (d == '"' || d == '\'') {
                        QString skipped;
                        literal(&skipped);
                        continue;
                    }
                    if (d == '(' || d == '[' || d == '{')
                        ++depth;
                    else if ((d == ')' || d == ']' || d == '}') && depth-- == 0)
                        break;
                    else if (d == ',' && depth == 0)
                        ++commas;
                    ++i;
                }
                found[text] = found.value(text) || commas >= 2;
            } else {
                ++i;
            }
        }
    }
    return found;
}

} // namespace

class CrewTests : public QObject {
    Q_OBJECT

private slots:
    void initTestCase() {
        QQuickStyle::setStyle("Material");
        qmlRegisterType<TerminalView>("Crew", 1, 0, "TerminalView");
    }

    // The whole screen and its scrollback as text, one line per row.
    static QString screen(Session *session) {
        const int lines = session->scrollbackLines() + session->rows();
        return session->text(0, 0, lines - 1, session->cols() - 1);
    }

    void sessionDrawsWhatItIsSent() {
        Session session("id", "claude", QDir::tempPath());
        session.resize(5, 20);
        session.feed("hello \x1b[31mred\x1b[0m");
        QCOMPARE(session.text(0, 0, 0, 19), QString("hello red"));
        const VTermScreenCell cell = session.cell(0, 6);
        QVERIFY(VTERM_COLOR_IS_INDEXED(&cell.fg));
        QCOMPARE(int(cell.fg.indexed.idx), 1);
        const VTermScreenCell plain = session.cell(0, 0);
        QVERIFY(VTERM_COLOR_IS_DEFAULT_FG(&plain.fg));
    }

    void sessionKeepsWhatScrollsOff() {
        Session session("id", "claude", QDir::tempPath());
        session.resize(5, 20);
        QSignalSpy pushed(&session, &Session::scrollbackChanged);
        for (int i = 1; i <= 10; ++i)
            session.feed(QByteArray::number(i) + (i < 10 ? "\r\n" : ""));
        QCOMPARE(session.scrollbackLines(), 5);
        QCOMPARE(pushed.count(), 5);
        QCOMPARE(session.text(0, 0, 0, 19), QString("1"));
        QCOMPARE(session.text(9, 0, 9, 19), QString("10"));
        // Wide characters copy once, not once per cell.
        session.feed("\r\n漢字 ok");
        QCOMPARE(session.text(10, 0, 10, 19), QString("漢字 ok"));
    }

    void sessionFollowsTheTitle() {
        Session session("id", "claude", QDir::tempPath());
        QSignalSpy changed(&session, &Session::titleChanged);
        session.feed("\x1b]0;\xe2\x9c\xb3 Fixing tests\x07");
        QCOMPARE(session.title(), QString("✳ Fixing tests"));
        QCOMPARE(changed.count(), 1);
    }

    void sessionRunsOnATerminal() {
        QTemporaryDir dir;
        Backend backend(dir.path(), {{"claude", {"/bin/sh", "-c",
                                                 "printf 'ready %s\\n' \"$(stty size)\"; pwd; read line; "
                                                 "echo \"got:$line\"; exit 3"}}});
        QCOMPARE(backend.create("claude", dir.path()), QString());
        Session *session = backend.session(0);
        QVERIFY(session);
        QVERIFY(!session->started());
        session->attach(10, 40);
        QVERIFY(session->running());
        QCOMPARE(backend.runningCount(), 1);
        QTRY_VERIFY(screen(session).contains("ready 10 40"));
        QVERIFY(screen(session).contains(QDir(dir.path()).canonicalPath()) || screen(session).contains(dir.path()));

        session->character('h', VTERM_MOD_NONE);
        session->character('i', VTERM_MOD_NONE);
        session->key(VTERM_KEY_ENTER, VTERM_MOD_NONE);
        QTRY_VERIFY(screen(session).contains("got:hi"));
        QTRY_VERIFY(!session->running());
        QCOMPARE(session->exitCode(), 3);
        QCOMPARE(backend.runningCount(), 0);

        // Starting again runs it afresh in the same terminal.
        backend.restart(0);
        QVERIFY(session->running());
        QTRY_COMPARE(screen(session).count("ready 10 40"), 2);
    }

    void sessionSaysWhenTheAgentIsMissing() {
        QTemporaryDir dir;
        Backend backend(dir.path(), {{"agy", {dir.path() + "/no-such-agy"}}});
        QCOMPARE(backend.create("agy", dir.path()), QString());
        Session *session = backend.session(0);
        session->attach(10, 40);
        QTRY_VERIFY(!session->running());
        QCOMPARE(session->exitCode(), 127);
        QVERIFY(session->error().contains("no-such-agy"));
    }

    void sessionIsBusyWhileTheAgentWrites() {
        QTemporaryDir dir;
        Backend backend(dir.path(), {{"claude", {"/bin/sh", "-c", "sleep 0.2; echo working; sleep 30"}}});
        backend.create("claude", dir.path());
        Session *session = backend.session(0);
        session->attach(10, 40);
        session->setVisible(false);
        QTRY_VERIFY(session->busy());
        // Quiet afterwards, and marked for attention since it isn't shown.
        QTRY_VERIFY_WITH_TIMEOUT(!session->busy(), 4000);
        QVERIFY(session->attention());
        session->setVisible(true);
        QVERIFY(!session->attention());
    }

    void backendRefusesAFolderThatIsntThere() {
        QTemporaryDir dir;
        Backend backend(dir.path(), {{"claude", {"/bin/true"}}});
        QVERIFY(!backend.create("claude", dir.path() + "/missing").isEmpty());
        QVERIFY(!backend.create("aider", dir.path()).isEmpty());
        QCOMPARE(backend.sessions().size(), 0);
        QCOMPARE(backend.current(), -1);
    }

    void backendRemembersItsAgents() {
        QTemporaryDir state, work;
        QVERIFY(QDir(work.path()).mkpath("alpha"));
        QVERIFY(QDir(work.path()).mkpath("beta"));
        QString firstId;
        {
            Backend backend(state.path(), {{"claude", {"/bin/true"}}, {"agy", {"/bin/true"}}});
            QCOMPARE(backend.create("claude", work.path() + "/alpha"), QString());
            QCOMPARE(backend.create("agy", work.path() + "/beta", {}, true), QString());
            QCOMPARE(backend.current(), 1);
            backend.rename(0, "Alpha work");
            backend.setFontSize(16);
            firstId = backend.session(0)->id();
        }
        Backend backend(state.path(), {{"claude", {"/bin/true"}}, {"agy", {"/bin/true"}}});
        QCOMPARE(backend.sessions().size(), 2);
        QCOMPARE(backend.session(0)->name(), QString("Alpha work"));
        QCOMPARE(backend.session(0)->id(), firstId);
        QCOMPARE(backend.session(1)->agent(), QString("agy"));
        QCOMPARE(backend.session(1)->name(), QString("beta"));
        QVERIFY(!backend.session(0)->skipPermissions());
        QVERIFY(backend.session(1)->skipPermissions());
        QCOMPARE(backend.current(), 1);
        QCOMPARE(backend.fontSize(), 16);
        QCOMPARE(backend.lastAgent(), QString("agy"));
        QCOMPARE(backend.recentDirectories().first(), work.path() + "/beta");
        // Nothing runs until it's shown.
        QVERIFY(!backend.session(0)->started());
        QVERIFY(!backend.session(1)->started());
    }

    void backendClosesAndMoves() {
        QTemporaryDir dir;
        Backend backend(dir.path(), {{"claude", {"/bin/true"}}});
        for (int i = 0; i < 3; ++i)
            backend.create("claude", dir.path(), QString("s%1").arg(i));
        backend.setCurrent(1);
        backend.move(1, 0);
        QCOMPARE(backend.session(0)->name(), QString("s1"));
        QCOMPARE(backend.current(), 0);
        backend.close(0);
        QCOMPARE(backend.sessions().size(), 2);
        QCOMPARE(backend.session(0)->name(), QString("s0"));
        QCOMPARE(backend.current(), 0);
        backend.setCurrent(1);
        backend.close(1);
        QCOMPARE(backend.current(), 0);
        backend.close(0);
        QCOMPARE(backend.current(), -1);
        QVERIFY(!backend.currentSession());
    }

    void claudeResumesItsOwnConversation() {
        QTemporaryDir dir;
        Backend backend(dir.path());
        backend.create("claude", dir.path());
        backend.create("agy", dir.path());
        const QStringList claude = backend.commandFor(backend.session(0));
        QCOMPARE(claude.mid(1, 3), (QStringList{"-l", "-i", "-c"}));
        QVERIFY(claude.last().contains("--resume \"$id\""));
        QVERIFY(claude.last().contains("--session-id \"$id\""));
        QVERIFY(claude.last().contains("id='" + backend.session(0)->id() + "'"));
        QCOMPARE(backend.commandFor(backend.session(1)).last(), QString("exec agy\n"));
        QVERIFY(!claude.last().contains("skip-permissions"));
    }

    void agentsCanSkipPermissions() {
        QTemporaryDir dir;
        Backend backend(dir.path());
        backend.create("claude", dir.path(), {}, true);
        backend.create("agy", dir.path(), {}, true);
        const QString claude = backend.commandFor(backend.session(0)).last();
        QVERIFY(claude.contains("exec claude --resume \"$id\" --dangerously-skip-permissions\n"));
        QVERIFY(claude.contains("exec claude --session-id \"$id\" --dangerously-skip-permissions\n"));
        QCOMPARE(backend.commandFor(backend.session(1)).last(), QString("exec agy --dangerously-skip-permissions\n"));
        backend.create("codex", dir.path(), {}, true);
        QCOMPARE(backend.commandFor(backend.session(2)).last(),
                 QString("exec codex --dangerously-bypass-approvals-and-sandbox\n"));
    }

    // Writes a Codex session file the way Codex does: filed by date, its
    // first line saying which conversation it is and where it began.
    static void writeCodexSession(const QString &home, const QString &id, const QString &cwd, const QDateTime &began) {
        const QString folder = home + "/sessions" + began.date().toString("/yyyy/MM/dd");
        QVERIFY(QDir().mkpath(folder));
        QFile file(folder + "/rollout-" + began.toString("yyyy-MM-ddThh-mm-ss") + "-" + id + ".jsonl");
        QVERIFY(file.open(QIODevice::WriteOnly));
        const QJsonObject meta{{"id", id}, {"cwd", cwd}, {"timestamp", began.toString(Qt::ISODateWithMs)}};
        file.write(QJsonDocument(QJsonObject{{"type", "session_meta"}, {"payload", meta}}).toJson(QJsonDocument::Compact));
        file.write("\n");
    }

    void codexFindsItsOwnConversation() {
        QTemporaryDir state, work, home;
        QVERIFY(QDir(work.path()).mkpath("one"));
        QVERIFY(QDir(work.path()).mkpath("two"));
        const QString one = work.path() + "/one", two = work.path() + "/two";
        qputenv("CODEX_HOME", home.path().toLocal8Bit());
        {
            Backend backend(state.path(), {{"codex", {"/bin/sh", "-c", "sleep 30"}}});
            QCOMPARE(backend.create("codex", one), QString());
            QCOMPARE(backend.create("codex", one), QString());
            QCOMPARE(backend.create("codex", two), QString());
            for (int i = 0; i < 3; ++i)
                backend.session(i)->attach(24, 80);
            QTRY_VERIFY(backend.session(2)->running());

            // One from before any of them started, which none may take.
            const QDateTime now = QDateTime::currentDateTimeUtc();
            writeCodexSession(home.path(), "old", one, now.addSecs(-60));
            backend.findCodexConversations();
            QVERIFY(backend.session(0)->conversation().isEmpty());

            // Then the second folder's, and two in the first: the first
            // agent there gets the earlier one.
            writeCodexSession(home.path(), "for-two", two, now.addMSecs(100));
            writeCodexSession(home.path(), "later", one, now.addMSecs(300));
            writeCodexSession(home.path(), "earlier", one, now.addMSecs(200));
            backend.findCodexConversations();
            QCOMPARE(backend.session(0)->conversation(), QString("earlier"));
            QCOMPARE(backend.session(1)->conversation(), QString("later"));
            QCOMPARE(backend.session(2)->conversation(), QString("for-two"));
            for (int i = 0; i < 3; ++i)
                backend.session(i)->stop();
        }
        // Remembered, and used to resume once Crew runs the real thing.
        Backend backend(state.path());
        QCOMPARE(backend.session(0)->conversation(), QString("earlier"));
        QCOMPARE(backend.commandFor(backend.session(0)).last(), QString("exec codex resume 'earlier'\n"));
        // A conversation Codex no longer has starts a new one instead.
        backend.session(1)->setConversation("gone");
        QCOMPARE(backend.commandFor(backend.session(1)).last(), QString("exec codex\n"));
        qunsetenv("CODEX_HOME");
    }

    void completionsListFolders() {
        QTemporaryDir dir;
        QVERIFY(QDir(dir.path()).mkpath("project-one"));
        QVERIFY(QDir(dir.path()).mkpath("project-two"));
        QVERIFY(QDir(dir.path()).mkpath(".hidden"));
        QVERIFY(QDir(dir.path()).mkpath("other"));
        Backend backend(dir.path());
        QCOMPARE(backend.completions(dir.path() + "/proj"),
                 (QStringList{dir.path() + "/project-one/", dir.path() + "/project-two/"}));
        QCOMPARE(backend.completions(dir.path() + "/").size(), 3);
        QCOMPARE(backend.completions(dir.path() + "/.h"), QStringList{dir.path() + "/.hidden/"});
        QCOMPARE(backend.expandPath("~/x"), QDir::homePath() + "/x");
        QCOMPARE(backend.displayPath(QDir::homePath() + "/x"), QString("~/x"));
    }

    void themeFallsBack() {
        QTemporaryDir dir;
        Theme theme(dir.path());
        QCOMPARE(theme.accent(), QColor("#FFD60A"));
        QCOMPARE(theme.accentForeground(), QColor("black"));
        QVERIFY(!theme.light());
        QCOMPARE(theme.radius(), 0);
    }

    void themeReadsThePalette() {
        QTemporaryDir dir;
        QVERIFY(QDir(dir.path()).mkpath("theme"));
        QVERIFY(write(dir.path() + "/theme/colors.toml", "mode = \"light\"\n"
                                                         "theme_type = \"dark\"\n"
                                                         "accent = \"#112233\"\n"
                                                         "bg = #fafafa # paper\n"
                                                         "foreground = '#202020'\n"
                                                         "color1 = \"#aa0000\"\n"));

        Theme theme(dir.path());
        QCOMPARE(theme.accent(), QColor("#112233"));
        QCOMPARE(theme.accentForeground(), QColor("white"));
        QCOMPARE(theme.background(), QColor("#fafafa"));
        QCOMPARE(theme.foreground(), QColor("#202020"));
        QCOMPARE(theme.colors().value("red").value<QColor>(), QColor("#aa0000"));
        QVERIFY(theme.light());
    }

    void themeAsksHyprlandAgainOnlyWhenItReloads() {
        // The fake Hyprland lives outside the theme directory, whose changes
        // the Theme also follows.
        QTemporaryDir dir, hypr;
        const QString command = fakeHyprctl(hypr.path());
        QVERIFY(write(hypr.filePath("response.json"), "{\"int\":4}"));
        QLocalServer events;
        QVERIFY(events.listen(hypr.filePath("events.sock")));

        // Once on start, and once more when the event socket connects.
        Theme theme(dir.path(), nullptr, command, events.fullServerName());
        QTRY_VERIFY(events.hasPendingConnections());
        QLocalSocket *hyprland = events.nextPendingConnection();
        QTRY_COMPARE(lines(hypr.filePath("calls")), 2);
        QTRY_COMPARE(theme.radius(), 4);

        QVERIFY(write(hypr.filePath("response.json"), "{\"int\":10}"));
        QTest::qWait(300);
        QCOMPARE(lines(hypr.filePath("calls")), 2);
        // Events arrive in pieces; only a whole configreloaded line counts.
        hyprland->write("activewindow>>kitty,~\nconfigrel");
        hyprland->flush();
        QTest::qWait(100);
        QCOMPARE(lines(hypr.filePath("calls")), 2);
        hyprland->write("oaded>>\n");
        QTRY_COMPARE(theme.radius(), 10);
        QCOMPARE(lines(hypr.filePath("calls")), 3);
    }

    void themeReachesHyprlandOnceItListens() {
        QTemporaryDir dir, hypr;
        const QString command = fakeHyprctl(hypr.path());
        QVERIFY(write(hypr.filePath("response.json"), "{\"int\":4}"));
        Theme theme(dir.path(), nullptr, command, hypr.filePath("events.sock"));
        QTRY_COMPARE(theme.radius(), 4);

        QVERIFY(write(hypr.filePath("response.json"), "{\"int\":8}"));
        QLocalServer events;
        QVERIFY(events.listen(hypr.filePath("events.sock")));
        QTRY_VERIFY_WITH_TIMEOUT(events.hasPendingConnections(), 5000);
        QTRY_COMPARE(theme.radius(), 8);
    }

    void translatorFallsBackToEnglish() {
        QTemporaryDir dir;
        Translator translator(dir.path() + "/language", dir.path());
        QCOMPARE(translator.language(), QString("en"));
        QVERIFY(translator.translate("Main", "Save").isNull());
    }

    void translatorFollowsTheLanguageFile() {
        QTemporaryDir dir;
        QVERIFY(write(dir.path() + "/language", "pt-BR\n"));
        QVERIFY(write(dir.path() + "/pt.json", R"({"Save": "Guardar", "Open": "Abrir"})"));
        QVERIFY(write(dir.path() + "/pt-BR.json", R"({"Save": "Salvar"})"));

        Translator translator(dir.path() + "/language", dir.path());
        QCOMPARE(translator.language(), QString("pt-BR"));
        QCOMPARE(translator.translate("Main", "Save"), QString("Salvar"));
        QCOMPARE(translator.translate("Main", "Open"), QString("Abrir"));
        QVERIFY(translator.translate("Main", "Quit").isNull());
    }

    void translatorSeesAFirstPick() {
        // Before the first pick there is no ~/.config/omarchy to watch.
        QTemporaryDir dir;
        QVERIFY(write(dir.path() + "/da.json", R"({"Save": "Gem"})"));
        Translator translator(dir.path() + "/omarchy/language", dir.path());
        QVERIFY(QDir(dir.path()).mkpath("omarchy"));
        QVERIFY(write(dir.path() + "/omarchy/language", "da\n"));
        QTRY_COMPARE(translator.translate("Main", "Save"), QString("Gem"));
    }

    void translatorPicksPluralForms() {
        QTemporaryDir dir;
        QVERIFY(write(dir.path() + "/language", "ru\n"));
        QVERIFY(write(dir.path() + "/en.json", R"({"%n clips": {"one": "%n clip", "other": "%n clips"},
                                                   "%n files": {"one": "%n file", "other": "%n files"}})"));
        QVERIFY(write(dir.path() + "/ru.json", R"({"%n clips": {"one": "%n клип", "few": "%n клипа", "many": "%n клипов", "other": "%n клипа"}})"));

        Translator translator(dir.path() + "/language", dir.path());
        QCOMPARE(translator.translate("Main", "%n clips", nullptr, 21), QString("%n клип"));
        QCOMPARE(translator.translate("Main", "%n clips", nullptr, 22), QString("%n клипа"));
        QCOMPARE(translator.translate("Main", "%n clips", nullptr, 25), QString("%n клипов"));
        // An untranslated counted string falls back to English, with English rules.
        QCOMPARE(translator.translate("Main", "%n files", nullptr, 21), QString("%n files"));
    }

    void englishCatalogListsEveryString() {
        // en.json is what translators work from: every text the sources
        // translate is in it, as itself or, when counted, as its English
        // plural forms, and nothing else is.
        const QString sources = QFileInfo(QFINDTESTDATA("../src/Main.qml")).absolutePath();
        QStringList problems;
        const QMap<QString, bool> used = translatables(sources, &problems);
        const QJsonObject english = readCatalog(sources + "/i18n/en.json");
        for (auto it = used.begin(); it != used.end(); ++it) {
            const QJsonValue value = english.value(it.key());
            if (value.isUndefined())
                problems << "missing from en.json: " + it.key();
            else if (it.value() && (value.toObject().keys() != QStringList{"one", "other"}
                                    || value.toObject().value("other").toString() != it.key()))
                problems << "counted, so needs its one and other forms: " + it.key();
            else if (!it.value() && value.toString() != it.key())
                problems << "should be itself: " + it.key();
        }
        for (const QString &key : english.keys())
            if (!used.contains(key))
                problems << "in en.json but no source translates it: " + key;
        QVERIFY2(problems.isEmpty(), qPrintable(problems.join('\n')));
    }

    void catalogsMatchTheEnglishOne() {
        // A catalog may lack a string (it shows in English meanwhile), but what
        // it has translates something in en.json, with the same placeholders,
        // and a counted string has every form its language uses.
        const QString folder = QFileInfo(QFINDTESTDATA("../src/i18n/en.json")).absolutePath();
        const QJsonObject english = readCatalog(folder + "/en.json");
        QStringList problems;
        for (const QFileInfo &file : QDir(folder).entryInfoList({"*.json"}, QDir::Files)) {
            const QString code = file.completeBaseName();
            const QJsonObject catalog = readCatalog(file.filePath());
            if (catalog.isEmpty())
                problems << code + ": not a JSON object, or empty";
            // Some languages reach a form only at a million ("many" in French).
            QSet<QString> categories{"other", Translator::pluralCategory(code, 1000000)};
            for (long long n = 0; n <= 1000; ++n)
                categories << Translator::pluralCategory(code, n);
            for (auto it = catalog.begin(); it != catalog.end(); ++it) {
                const QString where = code + ": " + it.key() + ": ";
                const QJsonValue source = english.value(it.key());
                if (source.isUndefined()) {
                    problems << where + "not in en.json";
                } else if (source.isString()) {
                    if (!it.value().isString() || it.value().toString().isEmpty())
                        problems << where + "needs a translation";
                    else if (placeholders(it.value().toString()) != placeholders(it.key()))
                        problems << where + "has other placeholders than the English";
                } else {
                    const QJsonObject forms = it.value().toObject();
                    const QStringList wanted = placeholders(source.toObject().value("other").toString());
                    for (const QString &category : categories)
                        if (forms.value(category).toString().isEmpty())
                            problems << where + "needs its " + category + " form";
                    // A form other than "other" may say its number in words.
                    for (auto form = forms.begin(); form != forms.end(); ++form) {
                        const QStringList has = placeholders(form.value().toString());
                        QStringList needed = wanted;
                        if (form.key() != "other")
                            needed.removeIf([&](const QString &p) { return p.endsWith('n') && !has.contains(p); });
                        if (has != needed)
                            problems << where + form.key() + " has other placeholders than the English";
                    }
                }
            }
        }
        QVERIFY2(problems.isEmpty(), qPrintable(problems.join('\n')));
    }

    void windowStartsAnAgentAndShowsIt() {
        // A temp language and theme, so the test never depends on the desktop's.
        QTemporaryDir dir;
        Translator translator(dir.path() + "/language");
        QCoreApplication::installTranslator(&translator);
        Theme theme(dir.path());
        Backend backend(dir.path(), {{"claude", {"/bin/sh", "-c", "printf 'hello from the agent\\n'; cat"}},
                                     {"agy", {"/bin/sh", "-c", "printf 'agy here\\n'; cat"}}});

        QQmlApplicationEngine engine;
        QStringList warnings;
        connect(&engine, &QQmlEngine::warnings, this, [&](const QList<QQmlError> &errors) {
            for (const auto &error : errors)
                warnings << error.toString();
        });
        engine.rootContext()->setContextProperty("translator", &translator);
        engine.rootContext()->setContextProperty("theme", &theme);
        engine.rootContext()->setContextProperty("backend", &backend);
        engine.load(QUrl("qrc:/Main.qml"));
        QVERIFY(!engine.rootObjects().isEmpty());
        auto *window = qobject_cast<QQuickWindow *>(engine.rootObjects().first());
        QVERIFY(window);
        QVERIFY(QTest::qWaitForWindowExposed(window));
        window->requestActivate();
        QVERIFY(QTest::qWaitForWindowActive(window));

        auto *empty = item(window->contentItem(), "emptyState");
        QVERIFY(empty && empty->isVisible());

        // Ctrl+Shift+N asks for a folder; Enter starts the agent there.
        QTest::keyClick(window, Qt::Key_N, Qt::ControlModifier | Qt::ShiftModifier);
        auto *dialog = item(window->contentItem(), "newSession");
        QTRY_VERIFY(dialog->isVisible());
        auto *folder = item(window->contentItem(), "folderField");
        QTRY_VERIFY(folder->hasActiveFocus());
        folder->setProperty("text", dir.path());
        QTest::keyClick(window, Qt::Key_Return);
        QTRY_VERIFY(!dialog->isVisible());
        QCOMPARE(backend.sessions().size(), 1);
        QVERIFY(!empty->isVisible());

        auto *terminal = qobject_cast<TerminalView *>(item(window->contentItem(), "terminal"));
        QVERIFY(terminal);
        Session *session = backend.session(0);
        QCOMPARE(terminal->session(), session);
        QVERIFY(session->running());
        QCOMPARE(session->cols(), terminal->columns());
        QTRY_VERIFY(screen(session).contains("hello from the agent"));
        QTRY_VERIFY(terminal->hasActiveFocus());

        // Keys go to the agent; cat sends them back.
        for (const char c : QByteArray("echo me"))
            QTest::keyClick(window, c);
        QTest::keyClick(window, Qt::Key_Return);
        QTRY_COMPARE(screen(session).count("echo me"), 2);

        // A second agent, then back to the first with Ctrl+PgUp.
        QTest::keyClick(window, Qt::Key_N, Qt::ControlModifier | Qt::ShiftModifier);
        QTRY_VERIFY(folder->hasActiveFocus());
        QTest::keyClick(window, Qt::Key_Backtab, Qt::ShiftModifier);
        QCOMPARE(dialog->property("agent").toString(), QString("agy"));
        folder->setProperty("text", dir.path() + "/");
        // With nothing left to complete, Tab moves on to the name.
        // Ctrl+D asks for an agent that doesn't ask; a second press undoes it.
        QTest::keyClick(window, Qt::Key_D, Qt::ControlModifier);
        QVERIFY(dialog->property("skipPermissions").toBool());
        QTest::keyClick(window, Qt::Key_D, Qt::ControlModifier);
        QVERIFY(!dialog->property("skipPermissions").toBool());
        QTest::keyClick(window, Qt::Key_D, Qt::ControlModifier);
        auto *name = item(window->contentItem(), "nameField");
        QVERIFY(name);
        QCOMPARE(name->property("text").toString(), QString());
        QTest::keyClick(window, Qt::Key_Tab);
        QTRY_VERIFY(name->hasActiveFocus());
        for (const char c : QByteArray("reviewer"))
            QTest::keyClick(window, c);
        QTest::keyClick(window, Qt::Key_Return);
        QTRY_COMPARE(backend.sessions().size(), 2);
        QCOMPARE(backend.session(1)->agent(), QString("agy"));
        QCOMPARE(backend.session(1)->name(), QString("reviewer"));
        QVERIFY(backend.session(1)->skipPermissions());
        QVERIFY(!session->skipPermissions());
        auto *badge = item(window->contentItem(), "skipPermissionsBadge");
        QVERIFY(badge);
        QTRY_VERIFY(badge->isVisible());
        QCOMPARE(session->name(), QFileInfo(dir.path()).fileName());
        QTRY_VERIFY(screen(backend.session(1)).contains("agy here"));
        QTest::keyClick(window, Qt::Key_PageUp, Qt::ControlModifier);
        QCOMPARE(backend.current(), 0);
        QCOMPARE(terminal->session(), session);

        // Ctrl and a number go straight to that agent.
        QTest::keyClick(window, Qt::Key_2, Qt::ControlModifier);
        QTRY_COMPARE(backend.current(), 1);
        QTest::keyClick(window, Qt::Key_1, Qt::ControlModifier);
        QTRY_COMPARE(backend.current(), 0);
        QCOMPARE(terminal->session(), session);

        // Dragging a row in the sidebar moves the agent; the one shown stays shown.
        auto *list = item(window->contentItem(), "sessionList");
        QVERIFY(list);
        const auto dragRow = [&](int from, int to) {
            const QPoint start = list->mapToScene(QPointF(list->width() / 2, 52 * from + 26)).toPoint();
            const QPoint end = list->mapToScene(QPointF(list->width() / 2, 52 * to + 26)).toPoint();
            QTest::mousePress(window, Qt::LeftButton, {}, start);
            for (int step = 1; step <= 10; ++step)
                QTest::mouseMove(window, start + (end - start) * step / 10, 10);
            QTest::mouseRelease(window, Qt::LeftButton, {}, end, 10);
        };
        dragRow(1, 0);
        QTRY_COMPARE(backend.session(0)->name(), QString("reviewer"));
        QCOMPARE(backend.session(1), session);
        QCOMPARE(backend.current(), 1);
        QCOMPARE(terminal->session(), session);
        dragRow(0, 1);
        QTRY_COMPARE(backend.session(0), session);
        QCOMPARE(backend.current(), 0);

        // Closing a running agent asks first.
        QTest::keyClick(window, Qt::Key_W, Qt::ControlModifier | Qt::ShiftModifier);
        auto *confirm = item(window->contentItem(), "confirmClose");
        QTRY_VERIFY(confirm->isVisible());
        QTest::keyClick(window, Qt::Key_Escape);
        QTRY_VERIFY(!confirm->isVisible());
        QCOMPARE(backend.sessions().size(), 2);

        auto *help = item(window->contentItem(), "help");
        QTest::keyClick(window, Qt::Key_F1);
        QTRY_VERIFY(help->isVisible());
        QTest::keyClick(window, Qt::Key_Escape);
        QTRY_VERIFY(!help->isVisible());

        // An agent that stops says so, and Enter starts it again.
        session->stop();
        auto *exited = item(window->contentItem(), "exitedBar");
        QTRY_VERIFY(exited->isVisible());
        QTRY_VERIFY(terminal->hasActiveFocus());
        QTest::keyClick(window, Qt::Key_Return);
        QTRY_VERIFY(session->running());
        QTRY_VERIFY(!exited->isVisible());

        QVERIFY2(warnings.isEmpty(), qPrintable(warnings.join('\n')));
        QCoreApplication::removeTranslator(&translator);
    }
};

QTEST_MAIN(CrewTests)
#include "crew_tests.moc"
