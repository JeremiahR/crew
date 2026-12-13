import QtQuick

// What an agent is doing, at a glance, from Session.phase: amber with a ring
// that keeps widening waits for you, green breathing is at work, a solid
// accent finished while you were away, a small gray dot is idle, red went
// wrong or its computer can't be reached, and a hollow ring isn't running.
Item {
    id: dot

    property var session
    // "unreachable": its computer can't be reached, and the window has
    // stopped to wait before trying again. Solid red, as failed is.
    property string phase: !session ? "offline"
        : session.phase === "offline" && win.hostDown(session.host) ? "unreachable"
        : session.phase

    readonly property bool hollow: phase === "offline" || phase === "notStarted" || phase === "stopped"
    readonly property color tint: phase === "blocked" ? win.amber
        : phase === "working" ? theme.colors.green
        : phase === "unread" ? win.unread
        : phase === "failed" || phase === "unreachable" ? win.danger
        : win.faint

    width: 8
    height: 8

    // Waiting for you: a ring that keeps spreading out from the dot and fading.
    Rectangle {
        id: halo
        anchors.centerIn: parent
        width: parent.width
        height: parent.height
        radius: width / 2
        color: "transparent"
        border.width: 1.5
        border.color: dot.tint
        opacity: 0
        visible: dot.phase === "blocked"

        ParallelAnimation {
            running: halo.visible
            loops: Animation.Infinite
            NumberAnimation { target: halo; property: "scale"; from: 1; to: 2.6; duration: 1400; easing.type: Easing.OutCubic }
            NumberAnimation { target: halo; property: "opacity"; from: 0.7; to: 0; duration: 1400; easing.type: Easing.OutCubic }
        }
    }

    Rectangle {
        id: disc
        anchors.centerIn: parent
        // Idle is quieter: smaller as well as gray.
        width: dot.phase === "idle" ? 6 : parent.width
        height: width
        radius: width / 2
        color: dot.hollow ? "transparent" : dot.tint
        border.width: dot.hollow ? 1 : 0
        border.color: win.faint
        antialiasing: true

        // At work: a slow breath.
        SequentialAnimation on opacity {
            running: dot.phase === "working"
            loops: Animation.Infinite
            onRunningChanged: if (!running) disc.opacity = 1
            NumberAnimation { to: 0.45; duration: 800; easing.type: Easing.InOutSine }
            NumberAnimation { to: 1; duration: 800; easing.type: Easing.InOutSine }
        }
    }
}
