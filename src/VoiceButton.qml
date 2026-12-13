import QtQuick
import QtQuick.Controls

// The Supervisor's voice switch, and what it's doing: quiet when off, a slow
// ring while it listens, filled while it speaks, red when something's wrong.
Rectangle {
    id: button
    objectName: "voiceButton"

    // Off while the conversation goes on typed.
    readonly property string state_: voice.voiceOn ? voice.state : voice.state === "error" ? "error" : "off"
    readonly property bool lit: state_ === "listening" || state_ === "thinking" || state_ === "speaking"
    readonly property color tint: state_ === "error" ? win.danger
        : state_ === "speaking" ? theme.accentForeground
        : lit ? theme.accent
        : state_ === "connecting" ? win.dim
        : win.ink

    implicitWidth: 34
    implicitHeight: 32
    radius: win.smallRadius
    color: state_ === "speaking" ? theme.accent
         : area.pressed ? win.line
         : area.containsMouse ? win.raised : "transparent"
    border.width: state_ === "speaking" ? 0 : 1
    border.color: state_ === "error" ? Qt.alpha(win.danger, 0.6) : lit ? theme.accent : win.line
    Accessible.role: Accessible.Button
    Accessible.name: qsTr("Voice")

    // Listening: a ring that breathes out from the button.
    Rectangle {
        id: ring
        anchors.fill: parent
        radius: parent.radius
        color: "transparent"
        border.width: 1
        border.color: theme.accent
        opacity: 0
        visible: button.state_ === "listening" && !voice.muted
        ParallelAnimation {
            running: ring.visible
            loops: Animation.Infinite
            onRunningChanged: if (!running) { ring.scale = 1; ring.opacity = 0 }
            NumberAnimation { target: ring; property: "scale"; from: 1; to: 1.3; duration: 1600; easing.type: Easing.OutCubic }
            NumberAnimation { target: ring; property: "opacity"; from: 0.6; to: 0; duration: 1600; easing.type: Easing.OutCubic }
        }
    }

    // A microphone: a capsule on a cradle and a stem.
    Item {
        id: mic
        anchors.centerIn: parent
        width: 14
        height: 18

        SequentialAnimation on opacity {
            running: button.state_ === "connecting" || button.state_ === "thinking"
            loops: Animation.Infinite
            onRunningChanged: if (!running) mic.opacity = 1
            NumberAnimation { to: 0.4; duration: 600; easing.type: Easing.InOutSine }
            NumberAnimation { to: 1; duration: 600; easing.type: Easing.InOutSine }
        }

        Rectangle {
            x: 4; y: 0
            width: 6; height: 11
            radius: 3
            color: button.tint
        }
        Item {
            x: 1; y: 6
            width: 12; height: 7
            clip: true
            Rectangle {
                y: -7
                width: 12; height: 14
                radius: 6
                color: "transparent"
                border.width: 1.5
                border.color: button.tint
            }
        }
        Rectangle { x: 6.25; y: 13; width: 1.5; height: 3; color: button.tint }
        Rectangle { x: 4; y: 16; width: 6; height: 1.5; color: button.tint }
        // Muted: struck through.
        Rectangle {
            visible: voice.muted && voice.on
            anchors.centerIn: parent
            width: 1.5; height: 22
            rotation: -45
            color: button.tint
        }
    }

    MouseArea {
        id: area
        anchors.fill: parent
        hoverEnabled: true
        cursorShape: Qt.PointingHandCursor
        onClicked: voice.toggle()
    }

    ToolTip.visible: area.containsMouse
    ToolTip.delay: 500
    ToolTip.text: (state_ === "error" || (state_ === "connecting" && voice.error.length)) ? voice.error
        : state_ === "off" ? qsTr("Turn voice on (%1)").arg(win.keyLabel("Ctrl+Shift+Space"))
        : state_ === "connecting" ? qsTr("Connecting…")
        : state_ === "speaking" ? qsTr("Speaking")
        : state_ === "thinking" ? qsTr("Thinking")
        : voice.muted ? qsTr("Muted") : qsTr("Listening")
}
