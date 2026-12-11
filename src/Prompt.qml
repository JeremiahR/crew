import QtQuick
import QtQuick.Layouts

// A question over the whole window, with at most two answers.
Rectangle {
    id: prompt

    property string heading
    property string body
    property string actionLabel
    property string dismissLabel
    signal acted()
    signal dismissed()

    anchors.fill: parent
    color: win.scrim

    // Enter answers yes; Escape, handled by the window, answers no.
    onVisibleChanged: if (visible) forceActiveFocus()
    Keys.onReturnPressed: acted()
    Keys.onEnterPressed: acted()

    // Clicks stop here rather than reaching the page underneath.
    MouseArea { anchors.fill: parent; hoverEnabled: true }

    Rectangle {
        anchors.centerIn: parent
        width: Math.min(460, parent.width - 48)
        height: column.implicitHeight + 48
        radius: theme.radius
        color: win.raised
        border.color: win.line

        ColumnLayout {
            id: column
            anchors.fill: parent
            anchors.margins: 24
            spacing: 12

            Text {
                Layout.fillWidth: true
                text: prompt.heading
                color: win.ink
                font.pixelSize: 17
                font.weight: Font.DemiBold
                wrapMode: Text.Wrap
            }
            Text {
                Layout.fillWidth: true
                visible: text.length > 0
                text: prompt.body
                color: win.dim
                font.pixelSize: 14
                wrapMode: Text.Wrap
            }
            RowLayout {
                Layout.topMargin: 8
                Layout.alignment: Qt.AlignRight
                spacing: 8
                FlatButton {
                    visible: prompt.dismissLabel.length > 0
                    label: prompt.dismissLabel
                    onClicked: prompt.dismissed()
                }
                FlatButton {
                    visible: prompt.actionLabel.length > 0
                    label: prompt.actionLabel
                    primary: true
                    onClicked: prompt.acted()
                }
            }
        }
    }
}
