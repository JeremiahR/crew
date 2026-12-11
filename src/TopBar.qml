import QtQuick
import QtQuick.Layouts

// The strip above the terminal: which agent this is, and where it works.
Rectangle {
    id: bar
    color: win.bg

    readonly property var session: backend.currentSession

    Rectangle { anchors.bottom: parent.bottom; width: parent.width; height: 1; color: win.line }

    RowLayout {
        anchors.fill: parent
        anchors.leftMargin: 12
        anchors.rightMargin: 12
        spacing: 8

        FlatButton {
            implicitWidth: 34
            label: "☰"
            checked: !win.showSidebar
            onClicked: win.toggleSidebar()
        }
        FlatButton {
            implicitWidth: 34
            label: "‹"
            enabled: backend.sessions.length > 1
            onClicked: backend.previous()
        }
        FlatButton {
            implicitWidth: 34
            label: "›"
            enabled: backend.sessions.length > 1
            onClicked: backend.next()
        }
        Text {
            Layout.leftMargin: 6
            // The name keeps its room; the path gives way first.
            Layout.preferredWidth: Math.min(implicitWidth, 320)
            visible: !!bar.session
            text: bar.session ? bar.session.name : ""
            color: win.ink
            font.pixelSize: 14
            font.weight: Font.DemiBold
            elide: Text.ElideRight
        }
        Text {
            Layout.fillWidth: true
            text: bar.session ? bar.session.place : ""
            color: win.dim
            font.pixelSize: 14
            elide: Text.ElideMiddle
        }
        Rectangle {
            visible: !!bar.session
            implicitWidth: agentLabel.implicitWidth + 16
            implicitHeight: 22
            radius: win.smallRadius
            color: Qt.alpha(theme.accent, 0.14)
            Text {
                id: agentLabel
                anchors.centerIn: parent
                text: bar.session ? bar.session.agentName : ""
                color: theme.accent
                font.pixelSize: 12
                font.weight: Font.DemiBold
            }
        }
        Rectangle {
            objectName: "skipPermissionsBadge"
            visible: !!bar.session && bar.session.skipPermissions
            implicitWidth: skipLabel.implicitWidth + 16
            implicitHeight: 22
            radius: win.smallRadius
            color: Qt.alpha(theme.colors.red, 0.14)
            Text {
                id: skipLabel
                anchors.centerIn: parent
                text: qsTr("Skips permissions")
                color: theme.colors.red
                font.pixelSize: 12
                font.weight: Font.DemiBold
            }
        }
        FlatButton {
            visible: !!bar.session && bar.session.started
            enabled: !!bar.session && bar.session.reachable
            label: bar.session && bar.session.running ? qsTr("Restart") : qsTr("Start again")
            onClicked: { backend.restart(backend.current); win.focusTerminal() }
        }
        FlatButton {
            visible: !!bar.session
            enabled: !!bar.session && bar.session.reachable
            label: qsTr("Close")
            onClicked: win.closeCurrent()
        }
        FlatButton {
            implicitWidth: 34
            label: "?"
            onClicked: win.helpVisible = true
        }
    }
}
