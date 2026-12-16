import QtQuick
import QtQuick.Controls
import QtQuick.Layouts

// Renders Markdown blocks (paragraphs, headings, nested lists, fenced code
// blocks with Copy, blockquotes, tables, rules) or inline-only Markdown with
// safe clickable links and theme-matched inline code pills.
Item {
    id: root
    objectName: "markdownView"

    property string text: ""
    property int fontSize: 13
    property color textColor: win.ink
    property bool inlineOnly: false
    property int maxLines: 0

    readonly property string codeBgHex: Qt.tint(win.raised, Qt.alpha(win.ink, 0.12)).toString()
    readonly property string codeFgHex: win.ink.toString()
    readonly property string accentHex: theme.accent.toString()
    readonly property string monoFamily: theme.fixedFamily

    readonly property var blocks: inlineOnly
        ? []
        : backend.markdownBlocks(text, accentHex, codeBgHex, codeFgHex, monoFamily)
    readonly property string inlineHtml: inlineOnly
        ? backend.markdownInline(text, accentHex, codeBgHex, codeFgHex, monoFamily)
        : ""

    implicitHeight: inlineOnly ? inlineText.implicitHeight : blockColumn.implicitHeight

    // Selectable rich text with clickable safe links and hover cursor feedback.
    component RichTextEdit: TextEdit {
        readOnly: true
        selectByMouse: true
        textFormat: TextEdit.RichText
        wrapMode: TextEdit.Wrap
        color: root.textColor
        selectionColor: theme.accent
        selectedTextColor: theme.accentForeground
        font.pixelSize: root.fontSize
        onLinkActivated: (link) => backend.openLink(link)
    }

    // Inline-only mode (for compact event details and bounded summaries).
    Text {
        id: inlineText
        visible: root.inlineOnly
        width: parent.width
        textFormat: Text.RichText
        text: root.inlineHtml
        color: root.textColor
        font.pixelSize: root.fontSize
        wrapMode: Text.Wrap
        maximumLineCount: root.maxLines > 0 ? root.maxLines : 1000
        elide: root.maxLines > 0 ? Text.ElideRight : Text.ElideNone
        onLinkActivated: (link) => backend.openLink(link)
    }

    // Full block-level Markdown mode.
    Column {
        id: blockColumn
        visible: !root.inlineOnly
        width: parent.width
        spacing: 8

        Repeater {
            model: root.blocks
            delegate: Loader {
                id: blockLoader
                required property var modelData
                width: blockColumn.width
                sourceComponent: modelData.type === "heading" ? headingComp
                    : modelData.type === "list" ? listComp
                    : modelData.type === "code" ? codeComp
                    : modelData.type === "blockquote" ? quoteComp
                    : modelData.type === "table" ? tableComp
                    : modelData.type === "hr" ? hrComp
                    : paraComp

                Component {
                    id: paraComp
                    RichTextEdit {
                        width: blockLoader.width
                        text: blockLoader.modelData.html
                    }
                }

                Component {
                    id: headingComp
                    RichTextEdit {
                        width: blockLoader.width
                        text: blockLoader.modelData.html
                        font.pixelSize: blockLoader.modelData.level === 1 ? root.fontSize + 4
                                      : blockLoader.modelData.level === 2 ? root.fontSize + 2
                                      : root.fontSize + 1
                        font.weight: Font.DemiBold
                        topPadding: 2
                    }
                }

                Component {
                    id: listComp
                    Column {
                        width: blockLoader.width
                        spacing: 4
                        Repeater {
                            model: blockLoader.modelData.items
                            delegate: Item {
                                required property var modelData
                                readonly property int gutterX: modelData.indent * 16
                                readonly property int markerW: modelData.ordered ? 22 : 12
                                width: parent.width
                                height: Math.max(markerText.implicitHeight, itemText.implicitHeight)
                                Text {
                                    id: markerText
                                    x: parent.gutterX
                                    width: parent.markerW
                                    horizontalAlignment: parent.modelData.ordered ? Text.AlignRight : Text.AlignHCenter
                                    text: parent.modelData.marker
                                    textFormat: Text.PlainText
                                    color: parent.modelData.ordered ? win.dim : (parent.modelData.indent === 0 ? theme.accent : win.faint)
                                    font.pixelSize: parent.modelData.ordered ? Math.max(11, root.fontSize - 1) : root.fontSize
                                    font.weight: parent.modelData.ordered ? Font.Medium : Font.Normal
                                    topPadding: parent.modelData.ordered ? 1 : 0
                                }
                                RichTextEdit {
                                    id: itemText
                                    x: parent.gutterX + parent.markerW + 6
                                    width: Math.max(40, parent.width - x)
                                    text: parent.modelData.html
                                }
                            }
                        }
                    }
                }

                Component {
                    id: codeComp
                    Rectangle {
                        id: codeBox
                        objectName: "markdownCodeBlock"
                        width: blockLoader.width
                        height: codeCol.implicitHeight
                        radius: win.smallRadius + 2
                        color: win.bg
                        border.width: 1
                        border.color: win.line
                        clip: true

                        property bool copied: false
                        Timer {
                            id: copyReset
                            interval: 1500
                            onTriggered: codeBox.copied = false
                        }

                        Column {
                            id: codeCol
                            width: parent.width
                            spacing: 0

                            Rectangle {
                                width: parent.width
                                height: 26
                                color: Qt.alpha(win.ink, 0.04)
                                RowLayout {
                                    anchors.fill: parent
                                    anchors.leftMargin: 10
                                    anchors.rightMargin: 6
                                    spacing: 6
                                    Text {
                                        Layout.fillWidth: true
                                        text: blockLoader.modelData.lang.length > 0 ? blockLoader.modelData.lang : qsTr("code")
                                        textFormat: Text.PlainText
                                        color: win.faint
                                        font.pixelSize: 11
                                        font.family: root.monoFamily
                                        elide: Text.ElideRight
                                    }
                                    Rectangle {
                                        objectName: "markdownCopyCode"
                                        implicitWidth: copyLabel.implicitWidth + 12
                                        implicitHeight: 20
                                        radius: win.smallRadius
                                        color: copyArea.containsMouse ? Qt.alpha(win.ink, 0.10) : "transparent"
                                        Text {
                                            id: copyLabel
                                            anchors.centerIn: parent
                                            text: codeBox.copied ? qsTr("Copied") : qsTr("Copy")
                                            color: codeBox.copied ? theme.colors.green : win.dim
                                            font.pixelSize: 11
                                        }
                                        MouseArea {
                                            id: copyArea
                                            anchors.fill: parent
                                            hoverEnabled: true
                                            cursorShape: Qt.PointingHandCursor
                                            onClicked: {
                                                backend.copyToClipboard(blockLoader.modelData.code)
                                                codeBox.copied = true
                                                copyReset.restart()
                                            }
                                        }
                                    }
                                }
                                Rectangle {
                                    anchors.bottom: parent.bottom
                                    width: parent.width
                                    height: 1
                                    color: win.line
                                }
                            }

                            Flickable {
                                width: parent.width
                                height: Math.max(20, codeEdit.implicitHeight) + 16
                                contentWidth: Math.max(width, codeEdit.implicitWidth + 20)
                                contentHeight: height
                                clip: true
                                flickableDirection: Flickable.HorizontalFlick
                                boundsBehavior: Flickable.StopAtBounds
                                ScrollBar.horizontal: ScrollBar {
                                    policy: parent.contentWidth > parent.width ? ScrollBar.AsNeeded : ScrollBar.AlwaysOff
                                }
                                TextEdit {
                                    id: codeEdit
                                    x: 10
                                    y: 8
                                    readOnly: true
                                    selectByMouse: true
                                    textFormat: TextEdit.PlainText
                                    wrapMode: TextEdit.NoWrap
                                    text: blockLoader.modelData.code
                                    color: win.ink
                                    selectionColor: theme.accent
                                    selectedTextColor: theme.accentForeground
                                    font.family: root.monoFamily
                                    font.pixelSize: Math.max(11, root.fontSize - 1)
                                }
                            }
                        }
                    }
                }

                Component {
                    id: quoteComp
                    Rectangle {
                        width: blockLoader.width
                        height: quoteText.implicitHeight + 12
                        radius: win.smallRadius
                        color: Qt.alpha(win.ink, 0.03)
                        Rectangle {
                            x: 0
                            y: 2
                            width: 3
                            height: parent.height - 4
                            radius: 1.5
                            color: Qt.alpha(theme.accent, 0.65)
                        }
                        RichTextEdit {
                            id: quoteText
                            x: 12
                            y: 6
                            width: parent.width - 18
                            text: blockLoader.modelData.html
                            color: win.dim
                        }
                    }
                }

                Component {
                    id: tableComp
                    Rectangle {
                        width: blockLoader.width
                        height: tableCol.implicitHeight
                        radius: win.smallRadius
                        color: win.bg
                        border.width: 1
                        border.color: win.line
                        clip: true

                        Column {
                            id: tableCol
                            width: parent.width
                            spacing: 0

                            Rectangle {
                                width: parent.width
                                height: headerRow.implicitHeight + 12
                                color: Qt.alpha(win.ink, 0.05)
                                RowLayout {
                                    id: headerRow
                                    x: 8
                                    y: 6
                                    width: parent.width - 16
                                    spacing: 8
                                    Repeater {
                                        model: blockLoader.modelData.headers
                                        delegate: RichTextEdit {
                                            required property string modelData
                                            Layout.fillWidth: true
                                            text: modelData
                                            font.pixelSize: Math.max(11, root.fontSize - 1)
                                            font.weight: Font.DemiBold
                                        }
                                    }
                                }
                                Rectangle {
                                    anchors.bottom: parent.bottom
                                    width: parent.width
                                    height: 1
                                    color: win.line
                                }
                            }

                            Repeater {
                                model: blockLoader.modelData.rows
                                delegate: Item {
                                    required property var modelData
                                    required property int index
                                    width: tableCol.width
                                    height: bodyRow.implicitHeight + 10
                                    RowLayout {
                                        id: bodyRow
                                        x: 8
                                        y: 5
                                        width: parent.width - 16
                                        spacing: 8
                                        Repeater {
                                            model: modelData
                                            delegate: RichTextEdit {
                                                required property string modelData
                                                Layout.fillWidth: true
                                                text: modelData
                                                font.pixelSize: Math.max(11, root.fontSize - 1)
                                            }
                                        }
                                    }
                                    Rectangle {
                                        visible: index + 1 < blockLoader.modelData.rows.length
                                        anchors.bottom: parent.bottom
                                        width: parent.width
                                        height: 1
                                        color: Qt.alpha(win.line, 0.6)
                                    }
                                }
                            }
                        }
                    }
                }

                Component {
                    id: hrComp
                    Rectangle {
                        width: blockLoader.width
                        height: 1
                        color: win.line
                    }
                }
            }
        }
    }
}
