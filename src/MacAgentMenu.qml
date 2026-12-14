import QtQuick
import Qt.labs.platform as Platform

// Native macOS NSMenu context menu for an agent row or tab (loaded only on macOS Cocoa).
Platform.Menu {
    id: menu
    property int index: -1
    readonly property var session: backend.sessions[index] || null
    readonly property bool reachable: !!session && session.reachable

    signal renameRequested(int index)
    signal closed()

    function show(idx, targetItem) {
        menu.index = idx
        menu.open(targetItem)
    }

    onAboutToHide: menu.closed()

    Platform.MenuItem {
        text: qsTr("Rename")
        onTriggered: menu.renameRequested(menu.index)
    }
    Platform.MenuItem {
        text: menu.session && menu.session.running ? qsTr("Restart") : qsTr("Start again")
        enabled: menu.reachable && !!menu.session && menu.session.started
        onTriggered: backend.restart(menu.index)
    }
    Platform.MenuItem {
        text: qsTr("Copy folder path")
        enabled: !!menu.session
        onTriggered: backend.copy(menu.session.directory)
    }
    Platform.MenuSeparator {}
    Platform.MenuItem {
        text: qsTr("Close")
        enabled: menu.reachable
        onTriggered: win.closeAt(menu.index)
    }
}
