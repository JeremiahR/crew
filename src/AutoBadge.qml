import QtQuick
import QtQuick.Controls

// An agent that runs without asking permission: everything it does, it does
// without a prompt. Plain to see wherever the agent is, in red.
Rectangle {
    id: badge

    // In the top bar: says what it means, not only "auto".
    property bool large: false

    implicitWidth: label.implicitWidth + (large ? 16 : 10)
    implicitHeight: large ? 22 : 16
    radius: win.smallRadius
    color: Qt.alpha(win.danger, large ? 0.16 : 0.13)
    border.width: 1
    border.color: Qt.alpha(win.danger, 0.55)

    Text {
        id: label
        anchors.centerIn: parent
        text: badge.large ? qsTr("Auto: runs without asking") : qsTr("auto")
        color: win.danger
        font.pixelSize: badge.large ? 12 : 10
        font.weight: Font.DemiBold
    }

    HoverHandler { id: hover }
    ToolTip.visible: hover.hovered
    ToolTip.delay: 400
    ToolTip.text: qsTr("Skips permission prompts: it runs commands, edits files and more without asking first.")
}
