import QtQuick
import QtQuick.Layouts

// Every shortcut, on one sheet. Everything else goes to the agent.
Rectangle {
    id: help
    objectName: "help"
    color: win.scrim

    // On macOS Cmd stands where Ctrl does on Linux, written as the Mac does.
    function keyLabel(keys) {
        if (!win.mac)
            return keys
        return keys.replace(/Ctrl\+/g, "\u2318").replace(/Shift\+/g, "\u21e7").replace(/Alt\+/g, "\u2325")
    }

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
        [qsTr("Talk to your agents"), "Ctrl+Shift+Space"],
        [qsTr("This sheet"), "F1"],
        [qsTr("Quit"), "Ctrl+Q"],
    ]

    readonly property string footnote: qsTr("Every other key goes to the agent. Select with the mouse to copy; hold Shift when the agent has the mouse.")

    MouseArea { anchors.fill: parent; hoverEnabled: true; onClicked: win.helpVisible = false }

    // What the dots beside the agents mean.
    readonly property var dots: [
        ["blocked", qsTr("Waits for you: a permission, a question, or signing in")],
        ["working", qsTr("At work")],
        ["unread", qsTr("Finished while you were looking at another")],
        ["idle", qsTr("Nothing to do")],
        ["failed", qsTr("Something went wrong")],
        ["stopped", qsTr("Not running, or its computer can't be reached")],
    ]

    Rectangle {
        anchors.centerIn: parent
        width: Math.min(540, parent.width - 48)
        height: Math.min(content.implicitHeight + 48, parent.height - 48)
        radius: theme.radius
        color: win.raised
        border.color: win.line
        clip: true

        ColumnLayout {
            id: content
            x: 28
            y: 24
            width: parent.width - 56
            spacing: 0

            Text {
                text: qsTr("Keyboard")
                color: win.ink
                font.pixelSize: 18
                font.weight: Font.DemiBold
            }

            GridLayout {
                id: grid
                Layout.fillWidth: true
                Layout.topMargin: 16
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
                        text: isKey ? help.keyLabel(help.shortcuts[Math.floor(index / 2)][1])
                                    : help.shortcuts[Math.floor(index / 2)][0]
                        color: isKey ? theme.accent : win.dim
                        font.pixelSize: 13
                        font.family: isKey ? theme.fixedFamily : win.font.family
                        elide: Text.ElideRight
                    }
                }
            }

            Text {
                id: note
                Layout.fillWidth: true
                Layout.topMargin: 20
                text: help.footnote
                color: win.faint
                font.pixelSize: 12
                wrapMode: Text.Wrap
            }

            Text {
                Layout.topMargin: 22
                text: qsTr("Dots")
                color: win.ink
                font.pixelSize: 15
                font.weight: Font.DemiBold
            }

            GridLayout {
                objectName: "dotLegend"
                Layout.fillWidth: true
                Layout.topMargin: 12
                columns: 2
                columnSpacing: 14
                rowSpacing: 9

                Repeater {
                    model: help.dots.length * 2
                    delegate: Item {
                        required property int index
                        readonly property bool isDot: index % 2 === 0
                        readonly property var entry: help.dots[Math.floor(index / 2)]
                        Layout.fillWidth: !isDot
                        implicitWidth: isDot ? 12 : meaning.implicitWidth
                        implicitHeight: Math.max(12, meaning.implicitHeight)
                        StatusDot {
                            visible: parent.isDot
                            anchors.centerIn: parent
                            phase: parent.entry[0]
                        }
                        Text {
                            id: meaning
                            visible: !parent.isDot
                            width: parent.width
                            anchors.verticalCenter: parent.verticalCenter
                            text: parent.entry[1]
                            color: win.dim
                            font.pixelSize: 13
                            elide: Text.ElideRight
                        }
                    }
                }
            }
        }
    }
}
