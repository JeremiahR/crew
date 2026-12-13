import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// The strip above the terminal: which agent this is, and where it works.
Rectangle {
    id: bar
    color: win.bg

    // Nothing of an agent while a computer's page stands in for its terminal.
    readonly property var session: win.hostPage ? null : backend.currentSession

    Rectangle { anchors.bottom: parent.bottom; width: parent.width; height: 1; color: win.line }

    RowLayout {
        anchors.fill: parent
        anchors.leftMargin: 12
        anchors.rightMargin: 12
        spacing: 8

        FlatButton {
            id: menuButton
            implicitWidth: 34
            label: "☰"
            checked: !win.showSidebar
            onClicked: win.toggleSidebar()

            // With the sidebar put away, an agent waiting for you still shows.
            readonly property bool someoneWaits: backend.sessions.some(s => s.phase === "blocked")
            Rectangle {
                id: waitingDot
                objectName: "waitingDot"
                property real shakeX: 0
                x: parent.width - width - 4 + shakeX
                y: 4
                width: 7; height: 7; radius: 3.5
                color: win.amber
                visible: !win.showSidebar && menuButton.someoneWaits
                SequentialAnimation {
                    id: dotShake
                    NumberAnimation { target: waitingDot; property: "shakeX"; to: 3; duration: 45 }
                    NumberAnimation { target: waitingDot; property: "shakeX"; to: -3; duration: 80; easing.type: Easing.InOutSine }
                    NumberAnimation { target: waitingDot; property: "shakeX"; to: 2; duration: 80; easing.type: Easing.InOutSine }
                    NumberAnimation { target: waitingDot; property: "shakeX"; to: -1; duration: 80; easing.type: Easing.InOutSine }
                    NumberAnimation { target: waitingDot; property: "shakeX"; to: 0; duration: 80; easing.type: Easing.OutSine }
                }
                Connections {
                    target: backend
                    function onBlocked() { if (waitingDot.visible) dotShake.restart() }
                }
            }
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
        // Which agent, and whether it asks before it acts: quiet labels.
        Text {
            visible: !!bar.session
            text: bar.session ? bar.session.agentName : ""
            color: win.faint
            font.pixelSize: 12
        }
        Text {
            objectName: "skipPermissionsBadge"
            visible: !!bar.session && bar.session.skipPermissions
            text: "· " + qsTr("Auto-approves")
            color: win.faint
            font.pixelSize: 12
            HoverHandler { id: skipHover }
            ToolTip.visible: skipHover.hovered
            ToolTip.delay: 500
            ToolTip.text: qsTr("Runs without asking permission")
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
        // The transcript, put away while voice is on.
        FlatButton {
            objectName: "showTranscript"
            implicitWidth: 34
            visible: voice.on && !win.transcriptOpen
            label: "‹"
            description: qsTr("Show the transcript")
            onClicked: win.transcriptOpen = true
        }
        VoiceButton {}
        FlatButton {
            implicitWidth: 34
            label: "?"
            onClicked: win.helpVisible = true
        }
    }
}
