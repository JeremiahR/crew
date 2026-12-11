import QtQuick
import QtQuick.Layouts

// Every shortcut, on one sheet. Everything else goes to the agent.
Rectangle {
    id: help
    objectName: "help"
    color: win.scrim

    readonly property var shortcuts: [
        [qsTr("New agent"), "Ctrl+Shift+N"],
        [qsTr("Previous or next agent"), "Ctrl+PgUp / PgDn"],
        [qsTr("Go to an agent"), "Ctrl+1 … 9"],
        [qsTr("Move an agent up or down"), "Ctrl+Shift+PgUp / PgDn"],
        [qsTr("Find an agent"), "Ctrl+Shift+F"],
        [qsTr("Rename an agent"), "F2"],
        [qsTr("Restart the agent"), "Ctrl+Shift+R"],
        [qsTr("Close the agent"), "Ctrl+Shift+W"],
        [qsTr("Copy or paste"), "Ctrl+Shift+C / V"],
        [qsTr("Scroll back"), "Shift+PgUp / PgDn"],
        [qsTr("Larger or smaller text"), "Ctrl+= / Ctrl+-"],
        [qsTr("Show or hide the sidebar"), "Ctrl+\\"],
        [qsTr("This sheet"), "F1"],
        [qsTr("Quit"), "Ctrl+Q"],
    ]

    readonly property string footnote: qsTr("Every other key goes to the agent. Select with the mouse to copy; hold Shift when the agent has the mouse.")

    MouseArea { anchors.fill: parent; hoverEnabled: true; onClicked: win.helpVisible = false }

    Rectangle {
        anchors.centerIn: parent
        width: Math.min(540, parent.width - 48)
        height: Math.min(grid.implicitHeight + 88 + note.height + 20, parent.height - 48)
        radius: theme.radius
        color: win.raised
        border.color: win.line
        clip: true

        Text {
            x: 28
            y: 24
            text: qsTr("Keyboard")
            color: win.ink
            font.pixelSize: 18
            font.weight: Font.DemiBold
        }

        GridLayout {
            id: grid
            x: 28
            y: 64
            width: parent.width - 56
            columns: 2
            columnSpacing: 24
            rowSpacing: 9

            Repeater {
                model: help.shortcuts.length * 2
                delegate: Text {
                    required property int index
                    readonly property bool isKey: index % 2 === 1
                    Layout.fillWidth: !isKey
                    Layout.alignment: isKey ? Qt.AlignRight : Qt.AlignLeft
                    text: help.shortcuts[Math.floor(index / 2)][isKey ? 1 : 0]
                    color: isKey ? theme.accent : win.dim
                    font.pixelSize: 13
                    font.family: isKey ? "monospace" : win.font.family
                    elide: Text.ElideRight
                }
            }
        }

        Text {
            id: note
            x: 28
            y: grid.y + grid.implicitHeight + 20
            width: parent.width - 56
            text: help.footnote
            color: win.faint
            font.pixelSize: 12
            wrapMode: Text.Wrap
        }
    }
}
