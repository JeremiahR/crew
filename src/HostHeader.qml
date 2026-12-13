import QtQuick
import QtQuick.Controls

// A computer's name above its agents in the sidebar. When it can't be
// reached, a red mark stands before the name: hovering it says why, and a
// click opens the computer's page in place of the terminal, to try again or
// remove it. A hollow ring is the window still trying.
Item {
    id: header

    property var host

    readonly property bool trying: !!host && (host.status === "installing"
        || (host.status === "connecting" && !host.error.length))
    readonly property bool failed: !!host && !host.connected && !trying
    readonly property string why: !host ? ""
        : host.status === "installing" ? host.progress
        : trying ? qsTr("Connecting to %1…").arg(host.name)
        : host.error.length ? host.error : qsTr("Can't reach %1.").arg(host.name)

    objectName: host ? "hostHeader:" + host.key : ""
    height: 30

    Rectangle {
        anchors.fill: parent
        anchors.leftMargin: 8
        anchors.rightMargin: 8
        anchors.topMargin: 4
        radius: win.smallRadius
        color: win.hostPage === header.host && !!header.host ? Qt.alpha(theme.accent, 0.14)
             : area.containsMouse && !header.host.connected ? win.raised : "transparent"
    }

    // Can't be reached: a red disc with an exclamation mark.
    Rectangle {
        id: mark
        objectName: header.host ? "hostMark:" + header.host.key : ""
        x: 16
        anchors.verticalCenter: label.verticalCenter
        width: 12; height: 12; radius: 6
        visible: header.failed
        color: win.danger
        Text {
            anchors.centerIn: parent
            text: "!"
            color: "white"
            font.pixelSize: 9
            font.weight: Font.Black
        }
    }
    // Trying: a hollow ring, as an agent that isn't running has.
    Rectangle {
        x: 19
        anchors.verticalCenter: label.verticalCenter
        width: 6; height: 6; radius: 3
        visible: header.trying
        color: "transparent"
        border.width: 1
        border.color: win.faint
    }

    Text {
        id: label
        x: 34
        width: parent.width - 50
        anchors.bottom: parent.bottom
        anchors.bottomMargin: 6
        text: header.host ? header.host.name : ""
        color: header.failed ? win.ink : win.dim
        font.pixelSize: 12
        font.weight: Font.DemiBold
        elide: Text.ElideRight
    }

    MouseArea {
        id: area
        anchors.fill: parent
        hoverEnabled: true
        enabled: !!header.host && !header.host.connected
        cursorShape: enabled ? Qt.PointingHandCursor : Qt.ArrowCursor
        onClicked: win.showHost(header.host)
    }

    ToolTip {
        objectName: header.host ? "hostTip:" + header.host.key : ""
        visible: area.containsMouse && !!header.host && !header.host.connected
        delay: 300
        x: mark.x
        y: header.height + 2
        width: Math.min(implicitWidth, header.width - 24)
        padding: 8
        contentItem: Text {
            text: header.why
            color: win.ink
            font.pixelSize: 12
            wrapMode: Text.Wrap
        }
        background: Rectangle {
            radius: win.smallRadius
            color: win.raised
            border.color: win.line
        }
    }
}
