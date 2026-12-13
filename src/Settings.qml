import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// The few things to choose: how the voice sounds and what it speaks, whether
// you can talk over it, the Gemini key, and the size of the text. Each takes
// at once and is remembered.
Rectangle {
    id: settings
    objectName: "settings"
    color: win.scrim

    property string keyMessage: ""
    property bool keyFailed: false

    function open() {
        keyField.text = ""
        keyMessage = ""
        keyFailed = false
        visible = true
        sheet.forceActiveFocus()
    }

    function saveKey() {
        const problem = voice.saveKey(keyField.text)
        keyFailed = problem.length > 0
        keyMessage = keyFailed ? problem : qsTr("Saved.")
        if (!keyFailed)
            keyField.text = ""
    }

    MouseArea { anchors.fill: parent; onClicked: win.dismiss() }

    component Heading: Text {
        color: win.ink
        font.pixelSize: 15
        font.weight: Font.DemiBold
        Layout.topMargin: 22
    }
    component FieldLabel: Text {
        color: win.dim
        font.pixelSize: 12
        Layout.topMargin: 12
        Layout.bottomMargin: 6
    }
    component Hint: Text {
        Layout.fillWidth: true
        Layout.topMargin: 6
        color: win.faint
        font.pixelSize: 12
        wrapMode: Text.Wrap
        onLinkActivated: link => Qt.openUrlExternally(link)
        HoverHandler { cursorShape: parent.hoveredLink ? Qt.PointingHandCursor : Qt.ArrowCursor }
    }

    Menu {
        id: languageMenu
        objectName: "languageMenu"
        padding: 4
        implicitWidth: 260
        background: Rectangle {
            implicitWidth: 260
            radius: Math.min(8, theme.radius)
            color: win.raised
            border.color: win.line
        }

        Repeater {
            model: [{ code: "", name: qsTr("Automatic: %1").arg(voice.languageName(voice.automaticLanguage)) }]
                   .concat(voice.languages)
            delegate: MenuItem {
                id: choice
                required property var modelData
                readonly property bool chosen: modelData.code === voice.language
                objectName: "language:" + modelData.code
                text: modelData.name
                implicitHeight: 30
                leftPadding: 10
                rightPadding: 10
                contentItem: Text {
                    text: choice.text
                    color: choice.chosen ? theme.accent : win.ink
                    font.pixelSize: 13
                    font.weight: choice.chosen ? Font.DemiBold : Font.Normal
                    verticalAlignment: Text.AlignVCenter
                    elide: Text.ElideRight
                }
                background: Rectangle {
                    radius: win.smallRadius
                    color: choice.highlighted ? Qt.alpha(theme.accent, 0.14) : "transparent"
                }
                onTriggered: voice.language = modelData.code
            }
        }
    }

    Rectangle {
        id: sheet
        anchors.centerIn: parent
        width: Math.min(640, parent.width - 48)
        height: Math.min(content.implicitHeight + 48, parent.height - 48)
        radius: theme.radius
        color: win.raised
        border.color: win.line
        clip: true
        focus: true
        Keys.onEscapePressed: win.dismiss()

        // Clicks on the sheet stay on it.
        MouseArea { anchors.fill: parent }

        Flickable {
            anchors.fill: parent
            contentHeight: content.implicitHeight + 48
            boundsBehavior: Flickable.StopAtBounds
            ScrollBar.vertical: ScrollBar {}

            ColumnLayout {
                id: content
                x: 28
                y: 24
                width: sheet.width - 56
                spacing: 0

                RowLayout {
                    Layout.fillWidth: true
                    Text {
                        Layout.fillWidth: true
                        text: qsTr("Settings")
                        color: win.ink
                        font.pixelSize: 18
                        font.weight: Font.DemiBold
                    }
                    FlatButton {
                        objectName: "settingsDone"
                        label: qsTr("Done")
                        onClicked: win.dismiss()
                    }
                }

                Heading { text: qsTr("Voice") }

                FieldLabel { text: qsTr("Speaks as") }
                Flow {
                    Layout.fillWidth: true
                    spacing: 6
                    Repeater {
                        model: voice.voices
                        delegate: FlatButton {
                            required property string modelData
                            objectName: "voice:" + modelData
                            label: voice.previewing === modelData ? "♪ " + modelData : modelData
                            checked: voice.voiceName === modelData
                            // Choosing one plays its sample; the chosen one
                            // plays it again.
                            onClicked: voice.voiceName === modelData ? voice.preview(modelData)
                                                                     : voice.voiceName = modelData
                        }
                    }
                }
                Hint { text: qsTr("Choosing one plays a sample. In a conversation, the new voice says hello instead.") }

                FieldLabel { text: qsTr("Language and accent") }
                FlatButton {
                    id: languageButton
                    objectName: "languageButton"
                    label: (voice.language.length ? voice.languageName(voice.language)
                                                  : qsTr("Automatic: %1").arg(voice.languageName(voice.automaticLanguage)))
                           + "  ▾"
                    onClicked: languageMenu.popup(languageButton, 0, languageButton.height + 4)
                }
                Hint {
                    text: qsTr("It speaks this, with its accent, and listens for it. Automatic follows the computer's first language.")
                }

                FieldLabel { text: qsTr("Talking over it") }
                Flow {
                    Layout.fillWidth: true
                    spacing: 6
                    FlatButton {
                        objectName: "bargeInOff"
                        label: qsTr("Wait until it's done")
                        checked: !voice.bargeIn
                        onClicked: voice.bargeIn = false
                    }
                    FlatButton {
                        objectName: "bargeInOn"
                        label: qsTr("Let me interrupt")
                        checked: voice.bargeIn
                        onClicked: voice.bargeIn = true
                    }
                }
                Hint { text: qsTr("Interrupting needs headphones: through speakers it hears itself and stops.") }

                Heading { text: qsTr("Gemini key") }
                Hint {
                    objectName: "keyStatus"
                    Layout.topMargin: 10
                    color: win.dim
                    textFormat: Text.StyledText
                    linkColor: theme.accent
                    text: voice.keySource === "environment"
                          ? qsTr("Comes from GEMINI_API_KEY in the environment, which wins over one saved here.")
                          : voice.keySource === "file"
                          ? qsTr("Saved in %1. Paste another to replace it.").arg(voice.keyFile)
                          : qsTr("None yet. Voice needs one: get it free at <a href=\"%1\">Google AI Studio</a>.")
                                .arg("https://aistudio.google.com/apikey")
                }
                RowLayout {
                    Layout.fillWidth: true
                    Layout.topMargin: 10
                    spacing: 8

                    Rectangle {
                        Layout.fillWidth: true
                        Layout.preferredHeight: 32
                        radius: win.smallRadius
                        color: win.bg
                        border.color: keyField.activeFocus ? theme.accent : win.line

                        TextInput {
                            id: keyField
                            objectName: "keyField"
                            anchors.fill: parent
                            anchors.leftMargin: 10
                            anchors.rightMargin: 10
                            verticalAlignment: TextInput.AlignVCenter
                            color: win.ink
                            selectionColor: theme.accent
                            selectedTextColor: theme.accentForeground
                            font.pixelSize: 13
                            font.family: theme.fixedFamily
                            echoMode: TextInput.Password
                            clip: true
                            selectByMouse: true
                            onTextEdited: settings.keyMessage = ""
                            Keys.onReturnPressed: settings.saveKey()
                            Keys.onEnterPressed: settings.saveKey()
                            Keys.onEscapePressed: win.dismiss()

                            Text {
                                visible: !keyField.text.length
                                anchors.verticalCenter: parent.verticalCenter
                                text: qsTr("Paste a key")
                                color: win.faint
                                font: keyField.font
                            }
                        }
                    }
                    FlatButton {
                        objectName: "saveKey"
                        label: qsTr("Save")
                        primary: keyField.text.length > 0
                        enabled: keyField.text.length > 0
                        onClicked: settings.saveKey()
                    }
                }
                Hint {
                    objectName: "keyMessage"
                    visible: settings.keyMessage.length > 0
                    text: settings.keyMessage
                    color: settings.keyFailed ? win.amber : win.dim
                }

                Heading { text: qsTr("Text") }
                RowLayout {
                    Layout.topMargin: 10
                    spacing: 6
                    Text {
                        Layout.preferredWidth: 150
                        text: qsTr("Terminal text size")
                        color: win.dim
                        font.pixelSize: 13
                    }
                    FlatButton {
                        objectName: "smaller"
                        label: "−"
                        description: qsTr("Smaller text")
                        implicitWidth: 32
                        enabled: backend.fontSize > 9
                        onClicked: backend.fontSize = backend.fontSize - 1
                    }
                    Text {
                        objectName: "fontSize"
                        Layout.preferredWidth: 36
                        horizontalAlignment: Text.AlignHCenter
                        text: backend.fontSize
                        color: win.ink
                        font.pixelSize: 13
                        font.family: theme.fixedFamily
                    }
                    FlatButton {
                        objectName: "larger"
                        label: "+"
                        description: qsTr("Larger text")
                        implicitWidth: 32
                        enabled: backend.fontSize < 32
                        onClicked: backend.fontSize = backend.fontSize + 1
                    }
                    FlatButton {
                        Layout.leftMargin: 6
                        label: qsTr("Usual size")
                        visible: backend.fontSize !== 14
                        onClicked: backend.fontSize = 14
                    }
                }
                Hint {
                    text: qsTr("Also %1 and %2.").arg(win.keyLabel("Ctrl+=")).arg(win.keyLabel("Ctrl+-"))
                }
            }
        }
    }
}
