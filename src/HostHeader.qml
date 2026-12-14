import QtQuick
import QtQuick.Controls

// A computer's name above its agents in the sidebar. One that isn't
// connected and lists no agents gets a row of its own under the name, as an
// agent has: a red dot once it can't be reached, why underneath, and a click
// opens its page in place of the terminal, to try again or remove it.
Column {
    id: header

    property var host

    readonly property bool down: win.hostDown(host)
    readonly property bool placeholder: !!host && !host.connected && host.sessionCount === 0

    objectName: host ? "hostHeader:" + host.key : ""

    Item {
        width: header.width
        height: 30

        Text {
            x: 34
            width: parent.width - 50
            anchors.bottom: parent.bottom
            anchors.bottomMargin: 6
            text: header.host ? header.host.name : ""
            color: win.dim
            font.pixelSize: 12
            font.weight: Font.DemiBold
            elide: Text.ElideRight
        }
    }

    Item {
        id: row
        objectName: header.host ? "hostRow:" + header.host.key : ""
        visible: header.placeholder
        width: header.width
        height: visible ? 52 : 0

        readonly property bool chosen: !!header.host && win.hostPage === header.host

        Rectangle {
            anchors.fill: parent
            anchors.leftMargin: 8
            anchors.rightMargin: 8
            anchors.topMargin: 1
            anchors.bottomMargin: 1
            radius: win.smallRadius
            color: row.chosen ? Qt.alpha(theme.accent, 0.14) : area.containsMouse ? win.raised : "transparent"
        }

        StatusDot {
            objectName: header.host ? "hostDot:" + header.host.key : ""
            x: 18
            y: 14
            phase: header.down ? "unreachable" : "offline"
        }

        Column {
            anchors.verticalCenter: parent.verticalCenter
            x: 34
            width: parent.width - 50
            spacing: 2

            Row {
                width: parent.width
                spacing: 6
                Text {
                    width: parent.width - kind.width - parent.spacing
                    text: header.down ? qsTr("Can't connect") : qsTr("Connecting…")
                    color: row.chosen ? theme.accent : win.ink
                    font.pixelSize: 14
                    elide: Text.ElideRight
                }
                // How ssh reaches it, where an agent's row says which agent.
                Text {
                    id: kind
                    anchors.baseline: parent.children[0].baseline
                    text: !header.host ? "" : header.host.address.length ? header.host.address : header.host.key
                    color: win.faint
                    font.pixelSize: 11
                    font.family: theme.fixedFamily
                }
            }
            Text {
                width: parent.width
                text: win.hostReason(header.host)
                color: win.faint
                font.pixelSize: 12
                elide: Text.ElideRight
            }
        }

        MouseArea {
            id: area
            anchors.fill: parent
            hoverEnabled: true
            cursorShape: Qt.PointingHandCursor
            onClicked: win.showHost(header.host)
        }

        TextMetrics {
            id: tipMetrics
            font.pixelSize: 12
            text: win.hostReason(header.host)
        }

        ToolTip {
            objectName: header.host ? "hostTip:" + header.host.key : ""
            visible: area.containsMouse
            delay: 400
            x: 34
            y: row.height
            width: Math.max(0, Math.min(Math.ceil(Math.max(tipMetrics.width, tipMetrics.advanceWidth)) + 16, row.width - 44))
            padding: 8
            contentItem: Text {
                text: tipMetrics.text
                color: win.ink
                font: tipMetrics.font
                wrapMode: Text.Wrap
            }
            background: Rectangle {
                radius: win.smallRadius
                color: win.raised
                border.color: win.line
            }
        }
    }
}
