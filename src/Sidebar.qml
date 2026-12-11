import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// The left column: every agent, what each is doing, and a way to start more.
Rectangle {
    id: sidebar
    color: win.panel

    // The keyboard is done here and should go back to the terminal.
    signal finished()

    property string filter: ""
    // The row whose name is being edited, or -1.
    property int renaming: -1

    function search() {
        win.sidebarVisible = true
        field.forceActiveFocus()
        field.selectAll()
    }

    function rename(index) {
        if (index < 0)
            return
        win.sidebarVisible = true
        renaming = index
    }

    function matches(session) {
        if (!filter.length)
            return true
        const needle = filter.toLowerCase()
        return session.name.toLowerCase().indexOf(needle) >= 0
            || session.directory.toLowerCase().indexOf(needle) >= 0
            || session.title.toLowerCase().indexOf(needle) >= 0
            || session.agentName.toLowerCase().indexOf(needle) >= 0
    }

    // The first agent the filter leaves, for Enter in the field.
    function firstMatch() {
        for (let i = 0; i < backend.sessions.length; ++i)
            if (matches(backend.sessions[i]))
                return i
        return -1
    }

    Rectangle { anchors.right: parent.right; width: 1; height: parent.height; color: win.line }

    ColumnLayout {
        anchors.fill: parent
        anchors.rightMargin: 1
        spacing: 0

        RowLayout {
            Layout.margins: 14
            Layout.bottomMargin: 10
            spacing: 10
            Rectangle {
                implicitWidth: 26; implicitHeight: 26
                radius: Math.min(7, theme.radius)
                color: theme.accent
                Text {
                    anchors.centerIn: parent
                    text: "C"
                    color: theme.accentForeground
                    font.pixelSize: 15
                    font.weight: Font.Bold
                }
            }
            Text {
                text: "Crew"
                color: win.ink
                font.pixelSize: 15
                font.weight: Font.DemiBold
            }
        }

        Rectangle {
            Layout.fillWidth: true
            Layout.leftMargin: 12
            Layout.rightMargin: 12
            Layout.preferredHeight: 34
            radius: win.smallRadius
            color: win.raised
            border.color: field.activeFocus ? theme.accent : win.line

            TextInput {
                id: field
                objectName: "filterField"
                anchors.fill: parent
                anchors.leftMargin: 10
                anchors.rightMargin: 10
                verticalAlignment: TextInput.AlignVCenter
                color: win.ink
                selectionColor: theme.accent
                selectedTextColor: theme.accentForeground
                font.pixelSize: 14
                clip: true
                selectByMouse: true
                onTextChanged: sidebar.filter = text
                Keys.onReturnPressed: sidebar.pick()
                Keys.onEnterPressed: sidebar.pick()
                Keys.onEscapePressed: { text = ""; sidebar.finished() }
            }
            Text {
                anchors.fill: field
                verticalAlignment: Text.AlignVCenter
                visible: !field.text.length
                text: qsTr("Find an agent…")
                color: win.faint
                font.pixelSize: 14
                elide: Text.ElideRight
            }
        }

        RowLayout {
            Layout.fillWidth: true
            Layout.margins: 12
            Layout.topMargin: 8
            Layout.bottomMargin: 6
            spacing: 8
            FlatButton {
                objectName: "newClaude"
                Layout.fillWidth: true
                Layout.preferredWidth: 1
                label: qsTr("New Claude")
                onClicked: win.newSession("claude")
            }
            FlatButton {
                objectName: "newAgy"
                Layout.fillWidth: true
                Layout.preferredWidth: 1
                label: qsTr("New Antigravity")
                onClicked: win.newSession("agy")
            }
        }

        Item {
            Layout.fillWidth: true
            Layout.preferredHeight: 34
            Text {
                x: 16
                anchors.bottom: parent.bottom
                anchors.bottomMargin: 6
                text: qsTr("Agents").toUpperCase()
                color: win.faint
                font.pixelSize: 11
                font.letterSpacing: 1
                font.weight: Font.DemiBold
            }
        }

        ListView {
            id: list
            objectName: "sessionList"
            Layout.fillWidth: true
            Layout.fillHeight: true
            clip: true
            model: backend.sessions
            boundsBehavior: Flickable.StopAtBounds
            ScrollBar.vertical: ScrollBar {}

            delegate: Item {
                id: entry
                required property int index
                required property var modelData

                readonly property var session: modelData
                readonly property bool chosen: index === backend.current
                readonly property bool shown: sidebar.matches(session)
                readonly property bool editing: sidebar.renaming === index

                width: list.width
                height: shown ? 52 : 0
                visible: shown

                Rectangle {
                    anchors.fill: parent
                    anchors.leftMargin: 8
                    anchors.rightMargin: 8
                    anchors.topMargin: 1
                    anchors.bottomMargin: 1
                    radius: win.smallRadius
                    color: entry.chosen ? Qt.alpha(theme.accent, 0.14) : hover.hovered ? win.raised : "transparent"
                }

                StatusDot {
                    x: 18
                    y: 14
                    session: entry.session
                }

                Column {
                    anchors.verticalCenter: parent.verticalCenter
                    x: 34
                    width: parent.width - 50
                    spacing: 2

                    RowLayout {
                        width: parent.width
                        spacing: 6
                        Text {
                            Layout.fillWidth: true
                            visible: !entry.editing
                            text: entry.session.name
                            color: entry.chosen ? theme.accent : win.ink
                            font.pixelSize: 14
                            font.weight: entry.session.attention ? Font.DemiBold : Font.Normal
                            elide: Text.ElideRight
                        }
                        TextInput {
                            id: nameField
                            Layout.fillWidth: true
                            visible: entry.editing
                            text: entry.session.name
                            color: win.ink
                            selectionColor: theme.accent
                            selectedTextColor: theme.accentForeground
                            font.pixelSize: 14
                            clip: true
                            onVisibleChanged: if (visible) { text = entry.session.name; forceActiveFocus(); selectAll() }
                            onActiveFocusChanged: if (!activeFocus && entry.editing) sidebar.renaming = -1
                            Keys.onReturnPressed: sidebar.commitRename(entry.index, text)
                            Keys.onEnterPressed: sidebar.commitRename(entry.index, text)
                            Keys.onEscapePressed: { sidebar.renaming = -1; sidebar.finished() }
                        }
                        Text {
                            // Red when the agent doesn't ask before it acts.
                            text: entry.session.skipPermissions ? entry.session.agent + " !" : entry.session.agent
                            color: entry.session.skipPermissions ? theme.colors.red : win.faint
                            font.pixelSize: 11
                            font.family: "monospace"
                        }
                    }
                    Text {
                        width: parent.width
                        text: entry.session.error.length ? entry.session.error
                            : !entry.session.started ? qsTr("Not started · %1").arg(backend.displayPath(entry.session.directory))
                            : !entry.session.running ? qsTr("Exited · %1").arg(backend.displayPath(entry.session.directory))
                            : entry.session.title.length ? entry.session.title
                            : backend.displayPath(entry.session.directory)
                        color: entry.session.error.length ? theme.colors.red : win.faint
                        font.pixelSize: 12
                        elide: Text.ElideRight
                    }
                }

                HoverHandler { id: hover }
                TapHandler {
                    onTapped: { backend.current = entry.index; sidebar.finished() }
                    onDoubleTapped: sidebar.rename(entry.index)
                }
            }

            Text {
                anchors.top: parent.top
                anchors.topMargin: 6
                x: 18
                width: parent.width - 36
                visible: backend.sessions.length > 0 && sidebar.filter.length > 0 && sidebar.firstMatch() < 0
                text: qsTr("No agent matches.")
                color: win.faint
                font.pixelSize: 13
                wrapMode: Text.Wrap
            }
        }

        Rectangle { Layout.fillWidth: true; Layout.preferredHeight: 1; color: win.line }

        RowLayout {
            Layout.fillWidth: true
            Layout.margins: 14
            Layout.topMargin: 10
            Layout.bottomMargin: 12
            spacing: 6

            Text {
                Layout.fillWidth: true
                text: backend.sessions.length === 0 ? qsTr("No agents")
                    : qsTr("%Ln running", "", backend.runningCount)
                color: win.faint
                font.pixelSize: 12
                elide: Text.ElideRight
            }
            Text {
                text: qsTr("Keys")
                color: keys.hovered ? win.ink : win.faint
                font.pixelSize: 12
                HoverHandler { id: keys; cursorShape: Qt.PointingHandCursor }
                TapHandler { onTapped: win.helpVisible = true }
            }
        }
    }

    function pick() {
        const index = firstMatch()
        if (index >= 0)
            backend.current = index
        field.text = ""
        finished()
    }

    function commitRename(index, name) {
        backend.rename(index, name)
        renaming = -1
        finished()
    }
}
