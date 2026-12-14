import QtQuick
import Qt.labs.platform as Platform

// Native macOS application menu bar (loaded only on macOS).
// Shortcuts stay in Main.qml so Qt never sees ambiguous shortcut overloads.
Platform.MenuBar {
    Platform.Menu {
        title: qsTr("Crew")
        Platform.MenuItem {
            text: qsTr("About Crew")
            role: Platform.MenuItem.AboutRole
            onTriggered: win.openSettingsTab("updates")
        }
        Platform.MenuItem {
            text: qsTr("Check for Updates…")
            role: Platform.MenuItem.ApplicationSpecificRole
            onTriggered: {
                win.openSettingsTab("updates")
                updater.check(true)
            }
        }
        Platform.MenuItem {
            text: qsTr("Settings…")
            role: Platform.MenuItem.PreferencesRole
            onTriggered: win.openSettings()
        }
        Platform.MenuItem {
            text: qsTr("Quit Crew")
            role: Platform.MenuItem.QuitRole
            onTriggered: win.quit()
        }
    }

    Platform.Menu {
        title: qsTr("File")
        Platform.MenuItem {
            text: qsTr("New agent…")
            onTriggered: win.newSession()
        }
        Platform.MenuItem {
            text: qsTr("Close the agent")
            enabled: !!win.session
            onTriggered: win.closeCurrent()
        }
    }

    Platform.Menu {
        title: qsTr("Edit")
        Platform.MenuItem {
            text: qsTr("Copy")
            onTriggered: terminal.copy()
        }
        Platform.MenuItem {
            text: qsTr("Paste")
            onTriggered: terminal.paste()
        }
        Platform.MenuSeparator {}
        Platform.MenuItem {
            text: qsTr("Find an agent")
            onTriggered: win.searchAgents()
        }
    }

    Platform.Menu {
        title: qsTr("View")
        Platform.MenuItem {
            text: qsTr("Find an agent, or do anything")
            onTriggered: win.openCommandPalette()
        }
        Platform.MenuItem {
            text: qsTr("Supervisor")
            onTriggered: win.transcriptOpen ? win.closeSupervisor() : win.openSupervisor()
        }
        Platform.MenuItem {
            text: win.showSidebar ? qsTr("Hide the sidebar") : qsTr("Show the sidebar")
            enabled: !win.horizontalTabs
            onTriggered: win.toggleSidebar()
        }
        Platform.MenuSeparator {}
        Platform.MenuItem {
            text: qsTr("Larger text")
            onTriggered: backend.fontSize = backend.fontSize + 1
        }
        Platform.MenuItem {
            text: qsTr("Smaller text")
            onTriggered: backend.fontSize = backend.fontSize - 1
        }
        Platform.MenuItem {
            text: qsTr("Usual text size")
            onTriggered: backend.fontSize = 14
        }
    }

    Platform.Menu {
        title: qsTr("Help")
        Platform.MenuItem {
            text: qsTr("Keyboard shortcuts")
            onTriggered: win.helpVisible = true
        }
        Platform.MenuItem {
            text: qsTr("Check for Updates…")
            onTriggered: {
                win.openSettingsTab("updates")
                updater.check(true)
            }
        }
    }
}
