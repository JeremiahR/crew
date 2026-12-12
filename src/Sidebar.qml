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
    // The row being dragged and where it would land, or -1.
    property int dragFrom: -1
    property int dragTo: -1
    // Agents are grouped under their computer's name once there's more than
    // one computer.
    readonly property bool grouped: backend.hosts.length > 1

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
            // One button for every kind: the dialog picks which.
            FlatButton {
                objectName: "newAgent"
                Layout.fillWidth: true
                label: qsTr("New agent")
                onClicked: win.newSession()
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
            interactive: sidebar.dragFrom < 0
            ScrollBar.vertical: ScrollBar {}

            // Where the dragged row would land, from the height of its middle
            // in the list's content: the row under it, or the nearest past a
            // computer's name, or the first or last; and never among another
            // computer's agents, as it can't move there.
            function landing(middle, from) {
                let index = indexAt(width / 2, middle)
                for (let d = 8; index < 0 && d <= 40; d += 8) {
                    index = indexAt(width / 2, middle + d)
                    if (index < 0)
                        index = indexAt(width / 2, middle - d)
                }
                if (index < 0)
                    index = middle < 0 ? 0 : backend.sessions.length - 1
                const sessions = backend.sessions
                const key = sessions[from].hostKey
                let first = from, last = from
                while (first > 0 && sessions[first - 1].hostKey === key)
                    --first
                while (last < sessions.length - 1 && sessions[last + 1].hostKey === key)
                    ++last
                return Math.max(first, Math.min(last, index))
            }

            section.property: "hostKey"
            section.criteria: ViewSection.FullString
            section.delegate: Item {
                id: header
                required property string section
                readonly property var host: backend.hosts.length >= 0 ? backend.host(section) : null
                width: list.width
                height: sidebar.grouped ? 30 : 0
                visible: sidebar.grouped && !!host

                // Only when the computer can't be reached: hollow while the
                // window tries, red once it has failed.
                Rectangle {
                    readonly property bool trying: !!header.host && (header.host.status === "installing"
                        || (header.host.status === "connecting" && !header.host.error.length))
                    x: 18
                    anchors.verticalCenter: label.verticalCenter
                    width: 6; height: 6; radius: 3
                    visible: !!header.host && !header.host.connected
                    color: trying ? "transparent" : theme.colors.red
                    border.width: trying ? 1 : 0
                    border.color: win.faint
                }
                Text {
                    id: label
                    x: 30
                    width: parent.width - 46
                    anchors.bottom: parent.bottom
                    anchors.bottomMargin: 6
                    text: header.host ? header.host.name : ""
                    color: win.dim
                    font.pixelSize: 12
                    font.weight: Font.DemiBold
                    elide: Text.ElideRight
                }
            }

            // Scrolls while a dragged row is held near the top or bottom.
            Timer {
                id: edgeScroll
                property real step: 0
                interval: 16
                repeat: true
                running: sidebar.dragFrom >= 0 && step !== 0
                onTriggered: list.contentY = Math.max(0, Math.min(list.contentHeight - list.height,
                                                                  list.contentY + step))
            }

            delegate: Item {
                id: entry
                required property int index
                required property var modelData

                readonly property var session: modelData
                readonly property bool chosen: index === backend.current
                readonly property bool shown: sidebar.matches(session)
                readonly property bool editing: sidebar.renaming === index

                readonly property bool dragged: sidebar.dragFrom === index
                // How far the dragged row has been pulled, counting any scroll
                // since, and how far the others step aside to make room for it.
                property real startContentY: 0
                readonly property real pulled: dragged ? drag.activeTranslation.y + list.contentY - startContentY : 0
                readonly property real shift: {
                    const from = sidebar.dragFrom, to = sidebar.dragTo
                    if (from < 0 || dragged || !shown)
                        return 0
                    if (from < index && index <= to)
                        return -52
                    if (to <= index && index < from)
                        return 52
                    return 0
                }

                readonly property string phase: session.phase
                readonly property bool waiting: phase === "blocked"
                // A shake, once, when the agent begins to wait for you.
                property real shakeX: 0

                width: list.width
                height: shown ? 52 : 0
                visible: shown
                z: dragged ? 2 : 0
                transform: Translate {
                    x: entry.shakeX
                    y: entry.dragged ? entry.pulled : entry.shift
                    Behavior on y {
                        enabled: !entry.dragged
                        NumberAnimation { duration: 120; easing.type: Easing.OutCubic }
                    }
                }

                SequentialAnimation {
                    id: shake
                    NumberAnimation { target: entry; property: "shakeX"; to: 5; duration: 45; easing.type: Easing.OutSine }
                    NumberAnimation { target: entry; property: "shakeX"; to: -4; duration: 80; easing.type: Easing.InOutSine }
                    NumberAnimation { target: entry; property: "shakeX"; to: 3; duration: 80; easing.type: Easing.InOutSine }
                    NumberAnimation { target: entry; property: "shakeX"; to: -2; duration: 80; easing.type: Easing.InOutSine }
                    NumberAnimation { target: entry; property: "shakeX"; to: 1; duration: 80; easing.type: Easing.InOutSine }
                    NumberAnimation { target: entry; property: "shakeX"; to: 0; duration: 85; easing.type: Easing.OutSine }
                }
                Connections {
                    target: entry.session
                    function onBlocked() { if (!entry.dragged) shake.restart() }
                }

                onPulledChanged: if (dragged) {
                    sidebar.dragTo = list.landing(y + pulled + height / 2, index)
                    const top = y + pulled - list.contentY
                    edgeScroll.step = top < 0 ? -6 : top + height > list.height ? 6 : 0
                }

                Rectangle {
                    anchors.fill: parent
                    anchors.leftMargin: 8
                    anchors.rightMargin: 8
                    anchors.topMargin: 1
                    anchors.bottomMargin: 1
                    radius: win.smallRadius
                    color: entry.dragged ? win.raised
                        : entry.chosen ? Qt.alpha(theme.accent, 0.14)
                        : hover.hovered && sidebar.dragFrom < 0 ? win.raised : "transparent"
                    border.color: entry.dragged ? win.line : "transparent"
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
                            font.weight: entry.waiting || entry.phase === "unread" ? Font.DemiBold : Font.Normal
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
                            text: entry.session.skipPermissions ? qsTr("%1 · auto").arg(entry.session.agent)
                                                                : entry.session.agent
                            color: win.faint
                            font.pixelSize: 11
                            font.family: theme.fixedFamily
                            HoverHandler { id: agentHover; enabled: entry.session.skipPermissions }
                            ToolTip.visible: agentHover.hovered && entry.session.skipPermissions
                            ToolTip.delay: 500
                            ToolTip.text: qsTr("Runs without asking permission")
                        }
                    }
                    Text {
                        width: parent.width
                        text: entry.session.error.length ? entry.session.error
                            : !entry.session.started ? qsTr("Not started · %1").arg(entry.session.displayDirectory)
                            : !entry.session.running ? qsTr("Exited · %1").arg(entry.session.displayDirectory)
                            : entry.waiting ? (entry.session.message.length ? entry.session.message
                                               : entry.session.kind === "permission" ? qsTr("Needs your permission")
                                               : entry.session.kind === "question" ? qsTr("Has a question")
                                               : entry.session.kind === "auth" ? qsTr("Needs you to sign in")
                                               : qsTr("Waiting for you"))
                            : entry.session.title.length ? entry.session.title
                            : entry.session.displayDirectory
                        color: entry.session.error.length ? theme.colors.red
                            : entry.waiting ? win.amber : win.faint
                        font.pixelSize: 12
                        elide: Text.ElideRight
                    }
                }

                HoverHandler { id: hover }
                // Drag a row up or down the list to put it somewhere else.
                DragHandler {
                    id: drag
                    target: null
                    xAxis.enabled: false
                    enabled: !entry.editing
                    cursorShape: Qt.ClosedHandCursor
                    // The list would scroll rather than let go of the row.
                    grabPermissions: PointerHandler.CanTakeOverFromAnything
                    onActiveChanged: {
                        if (active) {
                            entry.startContentY = list.contentY
                            sidebar.dragTo = entry.index
                            sidebar.dragFrom = entry.index
                        } else if (sidebar.dragFrom === entry.index) {
                            const from = sidebar.dragFrom, to = sidebar.dragTo
                            sidebar.dragFrom = -1
                            sidebar.dragTo = -1
                            edgeScroll.step = 0
                            sidebar.finished()
                            // Last: the list is made again, and this row with it.
                            backend.move(from, to)
                        }
                    }
                }
                TapHandler {
                    onTapped: { backend.current = entry.index; sidebar.finished() }
                    onDoubleTapped: sidebar.rename(entry.index)
                }
                TapHandler {
                    acceptedButtons: Qt.RightButton
                    onTapped: (point) => rowMenu.show(entry.index, entry, point.position)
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

        // Computers the window can't reach just now, and why.
        Repeater {
            model: backend.hosts
            delegate: Item {
                id: trouble
                required property var modelData
                readonly property var host: modelData
                readonly property bool shown: host.status === "installing"
                                              || (!host.dismissed && (host.status === "offline"
                                                                      || (!host.connected && host.error.length > 0)))
                readonly property bool installing: host.status === "installing"
                objectName: "hostTrouble:" + host.key
                Layout.fillWidth: true
                Layout.preferredHeight: shown ? troubleColumn.implicitHeight + 20 : 0
                visible: shown

                Rectangle { width: parent.width; height: 1; color: win.line }
                ColumnLayout {
                    id: troubleColumn
                    x: 16
                    y: 10
                    width: parent.width - 30
                    spacing: 8

                    RowLayout {
                        Layout.fillWidth: true
                        spacing: 6
                        Text {
                            Layout.fillWidth: true
                            Layout.alignment: Qt.AlignTop
                            text: trouble.installing ? trouble.host.progress
                                : qsTr("Can't reach %1. %2").arg(trouble.host.name).arg(trouble.host.error)
                            color: trouble.installing ? win.faint : theme.colors.red
                            font.pixelSize: 12
                            wrapMode: Text.Wrap
                            maximumLineCount: 3
                            elide: Text.ElideRight
                        }
                        // Puts the note away; Crew keeps trying meanwhile.
                        FlatButton {
                            objectName: "dismissTrouble:" + trouble.host.key
                            Layout.alignment: Qt.AlignTop
                            visible: !trouble.installing
                            implicitWidth: 24
                            implicitHeight: 24
                            label: "×"
                            description: qsTr("Dismiss")
                            onClicked: trouble.host.dismiss()
                        }
                    }
                    FlatButton {
                        objectName: "retryTrouble:" + trouble.host.key
                        visible: !trouble.installing
                        label: !trouble.host.installable ? qsTr("Try again")
                            : trouble.host.incompatible ? qsTr("Update crewd") : qsTr("Install crewd")
                        onClicked: trouble.host.installable ? trouble.host.install() : trouble.host.retry()
                    }
                }
            }
        }

        Rectangle { Layout.fillWidth: true; Layout.preferredHeight: 1; color: win.line }

        RowLayout {
            Layout.fillWidth: true
            Layout.margins: 14
            Layout.topMargin: 10
            Layout.bottomMargin: 12
            spacing: 6

            // How many wait for you, in amber, then how many are at work and
            // how many have nothing to do.
            Text {
                objectName: "summaryWaiting"
                visible: sidebar.counts.blocked > 0
                text: qsTr("%Ln need you", "", sidebar.counts.blocked)
                color: win.amber
                font.pixelSize: 12
                font.weight: Font.DemiBold
            }
            Text {
                objectName: "summary"
                Layout.fillWidth: true
                text: {
                    if (backend.sessions.length === 0)
                        return qsTr("No agents")
                    const c = sidebar.counts, parts = []
                    if (c.working)
                        parts.push(qsTr("%Ln working", "", c.working))
                    if (c.idle)
                        parts.push(qsTr("%Ln idle", "", c.idle))
                    if (c.stopped)
                        parts.push(qsTr("%Ln stopped", "", c.stopped))
                    if (c.offline)
                        parts.push(qsTr("%Ln offline", "", c.offline))
                    return (c.blocked && parts.length ? "· " : "") + parts.join(" · ")
                }
                color: win.faint
                font.pixelSize: 12
                elide: Text.ElideRight
            }
        }
    }

    // Agents by what they're doing, for the line at the bottom.
    readonly property var counts: {
        const c = { blocked: 0, working: 0, idle: 0, stopped: 0, offline: 0 }
        for (const session of backend.sessions) {
            const phase = session.phase
            if (phase === "blocked") ++c.blocked
            else if (phase === "working") ++c.working
            else if (phase === "idle" || phase === "unread" || phase === "notStarted") ++c.idle
            else if (phase === "offline") ++c.offline
            else ++c.stopped
        }
        return c
    }

    // What can be done to one agent, on a right click on its row.
    Menu {
        id: rowMenu
        objectName: "rowMenu"
        property int index: -1
        readonly property var session: backend.sessions[index] || null
        readonly property bool reachable: !!session && session.reachable

        // At the pointer, which the desktop may not tell Qt about otherwise.
        function show(index, row, at) {
            rowMenu.index = index
            popup(row, at.x, at.y)
        }

        padding: 4
        implicitWidth: 200
        background: Rectangle {
            implicitWidth: 200
            radius: Math.min(8, theme.radius)
            color: win.raised
            border.color: win.line
        }
        delegate: MenuItem {
            id: menuItem
            implicitHeight: 30
            leftPadding: 10
            rightPadding: 10
            contentItem: Text {
                text: menuItem.text
                color: menuItem.enabled ? win.ink : win.faint
                font.pixelSize: 13
                verticalAlignment: Text.AlignVCenter
                elide: Text.ElideRight
            }
            background: Rectangle {
                radius: win.smallRadius
                color: menuItem.highlighted && menuItem.enabled ? Qt.alpha(theme.accent, 0.14) : "transparent"
            }
        }
        onClosed: sidebar.finished()

        Action {
            text: qsTr("Rename")
            onTriggered: sidebar.rename(rowMenu.index)
        }
        Action {
            text: rowMenu.session && rowMenu.session.running ? qsTr("Restart") : qsTr("Start again")
            enabled: rowMenu.reachable && rowMenu.session.started
            onTriggered: backend.restart(rowMenu.index)
        }
        Action {
            text: qsTr("Copy folder path")
            enabled: !!rowMenu.session
            onTriggered: backend.copy(rowMenu.session.directory)
        }
        MenuSeparator {
            topPadding: 4
            bottomPadding: 4
            contentItem: Rectangle { implicitHeight: 1; color: win.line }
        }
        Action {
            text: qsTr("Close")
            enabled: rowMenu.reachable
            onTriggered: win.closeAt(rowMenu.index)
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
