import QtQuick

// What an agent is doing, at a glance: working pulses in the accent, done and
// waiting for you is a solid accent, idle is green, and stopped is hollow.
Item {
    id: dot

    property var session

    readonly property string phase: !session || !session.started ? "idle"
        : session.error.length || (!session.running && session.exitCode !== 0) ? "failed"
        : !session.running ? "stopped"
        : session.busy ? "busy"
        : session.attention ? "attention"
        : "ready"

    width: 8
    height: 8

    Rectangle {
        id: disc
        anchors.fill: parent
        radius: width / 2
        color: dot.phase === "busy" || dot.phase === "attention" ? theme.accent
             : dot.phase === "ready" ? theme.colors.green
             : dot.phase === "failed" ? theme.colors.red
             : "transparent"
        border.width: dot.phase === "idle" || dot.phase === "stopped" ? 1 : 0
        border.color: win.faint

        SequentialAnimation on opacity {
            running: dot.phase === "busy"
            loops: Animation.Infinite
            onRunningChanged: if (!running) disc.opacity = 1
            NumberAnimation { to: 0.25; duration: 600; easing.type: Easing.InOutQuad }
            NumberAnimation { to: 1; duration: 600; easing.type: Easing.InOutQuad }
        }
    }
}
