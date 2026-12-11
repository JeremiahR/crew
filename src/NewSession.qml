import QtQuick
import QtQuick.Layouts

// Which agent, in which folder, and what to call it. Tab completes the
// folder, and moves on to the name once there's nothing left to complete;
// Up and Down pick from the suggestions under the folder.
Rectangle {
    id: dialog
    objectName: "newSession"

    property string agent: "claude"
    // Off each time the dialog opens, so it's never on by accident.
    property bool skipPermissions: false
    property string error: ""
    property var suggestions: []
    property int highlighted: -1

    signal done()

    anchors.fill: parent
    color: win.scrim

    function open(which) {
        agent = which
        error = ""
        skipPermissions = false
        const recent = backend.recentDirectories
        folder.text = recent.length ? backend.displayPath(recent[0]) : "~/"
        nameField.text = ""
        refresh()
        visible = true
        folder.forceActiveFocus()
        folder.selectAll()
    }

    readonly property var agents: ["claude", "agy", "codex"]

    // Shift+Tab goes round them.
    function nextAgent() {
        agent = agents[(agents.indexOf(agent) + 1) % agents.length]
    }

    // Ctrl+D, from either field, turns skipping permissions on or off.
    function toggleKey(event) {
        if (event.key === Qt.Key_D && event.modifiers === Qt.ControlModifier) {
            skipPermissions = !skipPermissions
            event.accepted = true
        }
    }

    function close() {
        visible = false
        done()
    }

    // Recent folders while the field holds one of them; the folders under
    // what's typed once it doesn't.
    function refresh() {
        highlighted = -1
        const typed = folder.text
        const recent = backend.recentDirectories.map(p => backend.displayPath(p))
        if (!typed.length || recent.indexOf(typed) >= 0 || folder.selectedText === typed) {
            suggestions = recent
            return
        }
        suggestions = backend.completions(typed).slice(0, 8)
    }

    // The folder that Enter would start in.
    function chosenPath() {
        return highlighted >= 0 ? suggestions[highlighted] : folder.text
    }

    // What the agent is called when no name is given: its folder's name.
    function defaultName() {
        const parts = chosenPath().replace(/\/+$/, "").split("/")
        return parts[parts.length - 1] || chosenPath()
    }

    function complete() {
        const found = backend.completions(folder.text)
        if (!found.length) {
            nameField.forceActiveFocus()
            return
        }
        // As far as every candidate agrees.
        let common = found[0]
        for (const candidate of found)
            while (candidate.toLowerCase().indexOf(common.toLowerCase()) !== 0)
                common = common.slice(0, -1)
        if (common.length > folder.text.length)
            folder.text = common
        else
            nameField.forceActiveFocus()
        refresh()
    }

    function start() {
        const problem = backend.create(agent, chosenPath(), nameField.text, skipPermissions)
        if (problem.length) {
            error = problem
            return
        }
        close()
    }

    MouseArea { anchors.fill: parent; hoverEnabled: true; onClicked: dialog.close() }

    Rectangle {
        anchors.centerIn: parent
        width: Math.min(520, parent.width - 48)
        height: column.implicitHeight + 48
        radius: theme.radius
        color: win.raised
        border.color: win.line

        // Clicks inside the card stay in it.
        MouseArea { anchors.fill: parent }

        ColumnLayout {
            id: column
            anchors.fill: parent
            anchors.margins: 24
            spacing: 12

            Text {
                Layout.fillWidth: true
                text: qsTr("New agent")
                color: win.ink
                font.pixelSize: 17
                font.weight: Font.DemiBold
            }

            RowLayout {
                spacing: 8
                FlatButton {
                    label: "Claude Code"
                    checked: dialog.agent === "claude"
                    onClicked: { dialog.agent = "claude"; folder.forceActiveFocus() }
                }
                FlatButton {
                    label: "Antigravity"
                    checked: dialog.agent === "agy"
                    onClicked: { dialog.agent = "agy"; folder.forceActiveFocus() }
                }
                FlatButton {
                    label: "Codex"
                    checked: dialog.agent === "codex"
                    onClicked: { dialog.agent = "codex"; folder.forceActiveFocus() }
                }
                Text {
                    Layout.leftMargin: 4
                    text: qsTr("Shift+Tab switches")
                    color: win.faint
                    font.pixelSize: 12
                }
            }

            RowLayout {
                spacing: 8
                FlatButton {
                    objectName: "skipPermissionsButton"
                    label: qsTr("Skip permissions")
                    checked: dialog.skipPermissions
                    onClicked: { dialog.skipPermissions = !dialog.skipPermissions; folder.forceActiveFocus() }
                }
                Text {
                    Layout.leftMargin: 4
                    Layout.fillWidth: true
                    text: dialog.skipPermissions
                          ? qsTr("It won't ask before it runs commands or changes files.")
                          : qsTr("Ctrl+D switches")
                    color: dialog.skipPermissions ? theme.colors.red : win.faint
                    font.pixelSize: 12
                    wrapMode: Text.Wrap
                }
            }

            Text {
                Layout.topMargin: 4
                text: qsTr("Folder")
                color: win.dim
                font.pixelSize: 12
            }

            Rectangle {
                Layout.fillWidth: true
                Layout.preferredHeight: 36
                radius: win.smallRadius
                color: win.bg
                border.color: folder.activeFocus ? theme.accent : win.line

                TextInput {
                    id: folder
                    objectName: "folderField"
                    anchors.fill: parent
                    anchors.leftMargin: 10
                    anchors.rightMargin: 10
                    verticalAlignment: TextInput.AlignVCenter
                    color: win.ink
                    selectionColor: theme.accent
                    selectedTextColor: theme.accentForeground
                    font.pixelSize: 14
                    font.family: "monospace"
                    clip: true
                    selectByMouse: true
                    onTextEdited: { dialog.error = ""; dialog.refresh() }
                    Keys.onTabPressed: dialog.complete()
                    Keys.onPressed: event => dialog.toggleKey(event)
                    Keys.onBacktabPressed: dialog.nextAgent()
                    Keys.onDownPressed: dialog.highlighted = Math.min(dialog.suggestions.length - 1, dialog.highlighted + 1)
                    Keys.onUpPressed: dialog.highlighted = Math.max(-1, dialog.highlighted - 1)
                    Keys.onReturnPressed: dialog.start()
                    Keys.onEnterPressed: dialog.start()
                    Keys.onEscapePressed: dialog.close()
                }
            }

            Column {
                Layout.fillWidth: true
                visible: dialog.suggestions.length > 0
                spacing: 0
                Repeater {
                    model: dialog.suggestions
                    delegate: Rectangle {
                        required property int index
                        required property string modelData
                        width: parent.width
                        height: 28
                        radius: win.smallRadius
                        color: index === dialog.highlighted ? Qt.alpha(theme.accent, 0.14)
                             : pick.hovered ? win.bg : "transparent"
                        Text {
                            anchors.verticalCenter: parent.verticalCenter
                            x: 10
                            width: parent.width - 20
                            text: parent.modelData
                            color: parent.index === dialog.highlighted ? theme.accent : win.dim
                            font.pixelSize: 13
                            font.family: "monospace"
                            elide: Text.ElideMiddle
                        }
                        HoverHandler { id: pick; cursorShape: Qt.PointingHandCursor }
                        TapHandler {
                            onTapped: { folder.text = parent.modelData; dialog.refresh(); folder.forceActiveFocus() }
                            onDoubleTapped: { folder.text = parent.modelData; dialog.highlighted = -1; dialog.start() }
                        }
                    }
                }
            }

            Text {
                Layout.topMargin: 4
                text: qsTr("Name")
                color: win.dim
                font.pixelSize: 12
            }

            Rectangle {
                Layout.fillWidth: true
                Layout.preferredHeight: 36
                radius: win.smallRadius
                color: win.bg
                border.color: nameField.activeFocus ? theme.accent : win.line

                TextInput {
                    id: nameField
                    objectName: "nameField"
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
                    Keys.onTabPressed: folder.forceActiveFocus()
                    Keys.onPressed: event => dialog.toggleKey(event)
                    Keys.onBacktabPressed: folder.forceActiveFocus()
                    Keys.onReturnPressed: dialog.start()
                    Keys.onEnterPressed: dialog.start()
                    Keys.onEscapePressed: dialog.close()

                    // Until something is typed, the name the agent gets anyway.
                    Text {
                        anchors.fill: parent
                        verticalAlignment: Text.AlignVCenter
                        visible: !nameField.text.length
                        text: dialog.defaultName()
                        color: win.faint
                        font: nameField.font
                        elide: Text.ElideRight
                    }
                }
            }

            Text {
                Layout.fillWidth: true
                visible: dialog.error.length > 0
                text: dialog.error
                color: theme.colors.red
                font.pixelSize: 13
                wrapMode: Text.Wrap
            }

            RowLayout {
                Layout.topMargin: 8
                Layout.alignment: Qt.AlignRight
                spacing: 8
                FlatButton {
                    label: qsTr("Cancel")
                    onClicked: dialog.close()
                }
                FlatButton {
                    objectName: "startButton"
                    label: qsTr("Start")
                    primary: true
                    onClicked: dialog.start()
                }
            }
        }
    }
}
