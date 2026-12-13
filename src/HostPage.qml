import QtQuick
import QtQuick.Layouts

// A computer the window can't reach, in place of the terminal: why, and what
// to do about it. Opened from the mark beside its name in the sidebar.
Rectangle {
    id: page
    objectName: "hostPage"

    property var host
    property bool confirming: false

    readonly property bool installing: !!host && host.status === "installing"
    readonly property bool trying: !!host && (installing || (host.status === "connecting" && !host.error.length))

    signal closed()

    color: win.bg
    onHostChanged: confirming = false
    Keys.onEscapePressed: confirming ? confirming = false : page.closed()

    // Clicks stay on the page, and give it the keyboard.
    MouseArea { anchors.fill: parent; onClicked: page.forceActiveFocus() }

    FlatButton {
        objectName: "closeHostPage"
        anchors.right: parent.right
        anchors.top: parent.top
        anchors.margins: 16
        implicitWidth: 32
        label: "×"
        description: qsTr("Close")
        onClicked: page.closed()
    }

    // In the middle of where the terminal would be.
    ColumnLayout {
        anchors.centerIn: parent
        width: Math.min(560, parent.width - 96)
        spacing: 12

        RowLayout {
            Layout.alignment: Qt.AlignHCenter
            spacing: 10
            StatusDot {
                Layout.alignment: Qt.AlignVCenter
                width: 10
                height: 10
                phase: page.trying ? "offline" : "unreachable"
            }
            Text {
                Layout.maximumWidth: 520
                horizontalAlignment: Text.AlignHCenter
                text: !page.host ? ""
                    : page.installing ? qsTr("Installing crewd on %1").arg(page.host.name)
                    : page.trying ? qsTr("Connecting to %1…").arg(page.host.name)
                    : qsTr("Can't reach %1").arg(page.host.name)
                color: win.ink
                font.pixelSize: 26
                font.weight: Font.Bold
                wrapMode: Text.Wrap
            }
        }

        // What went wrong, as ssh or crewd said it: selectable, to copy.
        Rectangle {
            Layout.fillWidth: true
            Layout.topMargin: 4
            visible: why.text.length > 0
            implicitHeight: why.implicitHeight + 24
            radius: win.smallRadius
            color: win.raised
            border.color: win.line

            TextEdit {
                id: why
                objectName: "hostError"
                x: 12
                y: 12
                width: parent.width - 24
                readOnly: true
                selectByMouse: true
                wrapMode: TextEdit.Wrap
                horizontalAlignment: TextEdit.AlignHCenter
                text: !page.host ? "" : page.installing ? page.host.progress : page.host.error
                color: page.trying ? win.dim : win.ink
                selectionColor: theme.accent
                selectedTextColor: theme.accentForeground
                font.pixelSize: 13
                font.family: theme.fixedFamily
            }
        }

        Text {
            Layout.fillWidth: true
            text: !page.host ? ""
                : page.host.sessionCount > 0
                    ? qsTr("Its agents are shown as they were last seen, and most likely still at work there. Crew keeps trying to reach it.")
                    : qsTr("Crew keeps trying to reach it. Its agents, if it has any, show up once it's reached.")
            color: win.dim
            font.pixelSize: 14
            wrapMode: Text.Wrap
            lineHeight: 1.3
            horizontalAlignment: Text.AlignHCenter
        }

        RowLayout {
            Layout.topMargin: 10
            Layout.alignment: Qt.AlignHCenter
            spacing: 8
            visible: !page.confirming && !page.installing

            // crewd isn't there, or is another version: the window puts its
            // own there. Otherwise, try again.
            FlatButton {
                objectName: "hostRetry"
                primary: true
                enabled: !page.trying || page.host.installable
                label: !page.host ? ""
                    : !page.host.installable ? qsTr("Try again")
                    : page.host.incompatible ? qsTr("Update crewd") : qsTr("Install crewd")
                onClicked: page.host.installable ? page.host.install() : page.host.retry()
            }
            FlatButton {
                objectName: "hostRemove"
                visible: !!page.host && !page.host.local
                label: page.host ? qsTr("Remove %1…").arg(page.host.name) : ""
                onClicked: page.confirming = true
            }
        }

        // Removing only forgets it here: crewd and its agents stay there.
        ColumnLayout {
            Layout.topMargin: 10
            Layout.fillWidth: true
            visible: page.confirming
            spacing: 10
            Text {
                Layout.fillWidth: true
                text: page.host ? qsTr("Remove %1 from Crew? Any agents running there keep running, and come back if you add it again.").arg(page.host.name) : ""
                color: win.ink
                font.pixelSize: 14
                wrapMode: Text.Wrap
                horizontalAlignment: Text.AlignHCenter
            }
            RowLayout {
                Layout.alignment: Qt.AlignHCenter
                spacing: 8
                FlatButton {
                    objectName: "hostRemoveConfirm"
                    primary: true
                    label: qsTr("Remove")
                    onClicked: {
                        const key = page.host.key
                        page.closed()
                        backend.removeHost(key)
                    }
                }
                FlatButton {
                    label: qsTr("Keep it")
                    onClicked: page.confirming = false
                }
            }
        }
    }
}
