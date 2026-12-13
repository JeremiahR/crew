import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// The voice conversation, beside the terminal: what the person said, what
// the supervisor said, and a line for each thing it did.
Rectangle {
    id: panel
    objectName: "transcript"
    color: win.panel

    signal closed()

    Rectangle { width: 1; height: parent.height; color: win.line }

    // The voices to choose from; in a conversation, the new one says hello.
    Menu {
        id: voiceMenu
        objectName: "voiceMenu"
        padding: 4
        implicitWidth: 150
        background: Rectangle {
            implicitWidth: 150
            radius: Math.min(8, theme.radius)
            color: win.raised
            border.color: win.line
        }
        onClosed: win.focusTerminal()

        Repeater {
            model: voice.voices
            delegate: MenuItem {
                id: choice
                required property string modelData
                readonly property bool chosen: modelData === voice.voiceName
                text: modelData
                implicitHeight: 30
                leftPadding: 10
                rightPadding: 10
                contentItem: Text {
                    text: choice.text
                    color: choice.chosen ? theme.accent : win.ink
                    font.pixelSize: 13
                    font.weight: choice.chosen ? Font.DemiBold : Font.Normal
                    verticalAlignment: Text.AlignVCenter
                }
                background: Rectangle {
                    radius: win.smallRadius
                    color: choice.highlighted ? Qt.alpha(theme.accent, 0.14) : "transparent"
                }
                onTriggered: voice.voiceName = modelData
            }
        }
    }

    ColumnLayout {
        anchors.fill: parent
        anchors.leftMargin: 1
        spacing: 0

        RowLayout {
            Layout.fillWidth: true
            Layout.preferredHeight: 52
            Layout.leftMargin: 16
            Layout.rightMargin: 12
            spacing: 6

            Text {
                Layout.fillWidth: true
                text: qsTr("Voice")
                color: win.ink
                font.pixelSize: 14
                font.weight: Font.DemiBold
            }
            FlatButton {
                objectName: "voiceMute"
                visible: voice.on
                label: voice.muted ? qsTr("Unmute") : qsTr("Mute")
                checked: voice.muted
                onClicked: voice.muted = !voice.muted
            }
            FlatButton {
                objectName: "voiceBargeIn"
                label: qsTr("Headphones")
                checked: voice.bargeIn
                onClicked: voice.bargeIn = !voice.bargeIn
                HoverHandler { id: bargeHover }
                ToolTip.visible: bargeHover.hovered
                ToolTip.delay: 500
                ToolTip.text: qsTr("With headphones on, you can talk over the supervisor. On speakers it would hear itself, so leave this off.")
            }
            FlatButton {
                implicitWidth: 32
                label: "×"
                description: qsTr("Hide")
                onClicked: panel.closed()
            }
        }
        RowLayout {
            Layout.fillWidth: true
            Layout.leftMargin: 16
            Layout.rightMargin: 12
            Layout.bottomMargin: 10
            spacing: 6

            Text {
                Layout.fillWidth: true
                text: qsTr("Speaks as")
                color: win.dim
                font.pixelSize: 13
                elide: Text.ElideRight
            }
            FlatButton {
                id: voiceName
                objectName: "voiceName"
                label: voice.voiceName + " ▾"
                description: qsTr("Speaks as") + " " + voice.voiceName
                onClicked: voiceMenu.popup(voiceName, voiceName.width - voiceMenu.width, voiceName.height + 4)
            }
        }
        Rectangle { Layout.fillWidth: true; height: 1; color: win.line }

        // No key yet, or something else in the way.
        ColumnLayout {
            objectName: "voiceProblem"
            Layout.fillWidth: true
            Layout.margins: 16
            visible: voice.state === "error" || (voice.state === "connecting" && voice.error.length > 0)
            spacing: 8
            Text {
                Layout.fillWidth: true
                text: voice.error
                color: voice.state === "error" ? theme.colors.red : win.dim
                font.pixelSize: 13
                wrapMode: Text.Wrap
            }
            Text {
                Layout.fillWidth: true
                visible: !voice.hasKey
                text: qsTr("Get a key at aistudio.google.com/apikey, then press the microphone again. The key is yours, and the conversation goes to Google.")
                color: win.dim
                font.pixelSize: 13
                wrapMode: Text.Wrap
            }
        }

        Text {
            Layout.fillWidth: true
            Layout.margins: 16
            visible: list.count === 0 && voice.state !== "error"
            text: voice.on ? qsTr("Ask what everyone is doing, tell an agent what to do, or answer one that's waiting.")
                           : qsTr("Press the microphone to talk to your agents.")
            color: win.faint
            font.pixelSize: 13
            wrapMode: Text.Wrap
        }

        ListView {
            id: list
            objectName: "transcriptList"
            Layout.fillWidth: true
            Layout.fillHeight: true
            clip: true
            model: voice.transcript
            spacing: 10
            topMargin: 12
            bottomMargin: 12
            onCountChanged: Qt.callLater(positionViewAtEnd)
            ScrollBar.vertical: ScrollBar { policy: ScrollBar.AsNeeded }

            delegate: Item {
                id: entry
                required property var modelData
                readonly property string who: modelData.who
                width: list.width
                height: line.height

                Column {
                    id: line
                    x: 16
                    width: parent.width - 32
                    spacing: 2
                    Text {
                        visible: entry.who === "you" || entry.who === "crew"
                        text: entry.who === "you" ? qsTr("You") : qsTr("Crew")
                        color: entry.who === "crew" ? theme.accent : win.faint
                        font.pixelSize: 11
                        font.weight: Font.DemiBold
                    }
                    Text {
                        width: parent.width
                        text: entry.who === "action" ? "→ " + entry.modelData.text
                            : entry.who === "note" ? "· " + entry.modelData.text
                            : entry.modelData.text
                        color: entry.who === "you" ? win.ink
                             : entry.who === "crew" ? win.dim
                             : entry.who === "note" ? win.amber : win.faint
                        font.pixelSize: entry.who === "action" || entry.who === "note" ? 12 : 13
                        wrapMode: Text.Wrap
                    }
                }
            }
        }
    }
}
