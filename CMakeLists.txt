cmake_minimum_required(VERSION 3.21)
project(crew LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_AUTOMOC ON)
set(CMAKE_AUTORCC ON)
if(NOT CMAKE_BUILD_TYPE)
  set(CMAKE_BUILD_TYPE Release)
endif()

# A server that only runs agents for windows elsewhere needs just crewd:
# `cmake -DCREW_DAEMON_ONLY=ON` builds it with Qt's core and network modules
# and libvterm, and nothing graphical.
option(CREW_DAEMON_ONLY "Build only crewd, for a computer that runs agents for Crew windows elsewhere" OFF)

if(CREW_DAEMON_ONLY)
  find_package(Qt6 REQUIRED COMPONENTS Core Network)
else()
  find_package(Qt6 REQUIRED COMPONENTS Core Gui Network Qml Quick QuickControls2 DBus Test)
endif()
find_package(PkgConfig REQUIRED)
pkg_check_modules(VTERM REQUIRED IMPORTED_TARGET vterm)

# crewd's part: the terminals, and what it says to windows. The window
# shares the wire format.
set(crewd_sources
  src/daemon.cpp src/daemon.h
  src/terminal.cpp src/terminal.h
  src/wire.cpp src/wire.h)
add_library(crewd_core STATIC ${crewd_sources})
target_include_directories(crewd_core PUBLIC src)
target_link_libraries(crewd_core PUBLIC Qt6::Core Qt6::Network PkgConfig::VTERM)
# forkpty is in libutil on Linux, and in the C library on macOS.
if(NOT APPLE)
  target_link_libraries(crewd_core PUBLIC util)
endif()
target_compile_options(crewd_core PUBLIC -Wall -Wextra)

add_executable(crewd src/crewd.cpp)
target_link_libraries(crewd PRIVATE crewd_core)

include(GNUInstallDirs)
install(TARGETS crewd RUNTIME DESTINATION ${CMAKE_INSTALL_BINDIR})

if(CREW_DAEMON_ONLY)
  return()
endif()

# Everything else but the two mains is the window's, shared by the app and
# the tests, so each source compiles once and a new file in src/ needs no
# line here.
file(GLOB crew_sources CONFIGURE_DEPENDS src/*.cpp src/*.h)
foreach(source ${crewd_sources} src/main.cpp src/crewd.cpp)
  list(REMOVE_ITEM crew_sources ${CMAKE_SOURCE_DIR}/${source})
endforeach()
add_library(crew_core STATIC ${crew_sources})
target_link_libraries(crew_core PUBLIC
  crewd_core Qt6::Gui Qt6::Qml Qt6::Quick Qt6::QuickControls2 Qt6::DBus)

add_executable(crew src/main.cpp src/resources.qrc)
target_link_libraries(crew PRIVATE crew_core)

# The tests load the real Main.qml, so they carry the resources too, and run
# the real crewd for what goes through --stdio.
enable_testing()
add_executable(crew_tests tests/crew_tests.cpp src/resources.qrc)
target_link_libraries(crew_tests PRIVATE crew_core Qt6::Test)
target_compile_definitions(crew_tests PRIVATE CREWD_PROGRAM="$<TARGET_FILE:crewd>")
add_dependencies(crew_tests crewd)
add_test(NAME crew_tests COMMAND crew_tests)
set_tests_properties(crew_tests PROPERTIES ENVIRONMENT QT_QPA_PLATFORM=offscreen)

# `cmake --install build --prefix ~/.local` puts the app in the launcher
# before it is packaged; a package installs the same files under /usr.
install(TARGETS crew RUNTIME DESTINATION ${CMAKE_INSTALL_BINDIR})
install(FILES share/crew.desktop DESTINATION ${CMAKE_INSTALL_DATADIR}/applications)
install(FILES share/crew.svg DESTINATION ${CMAKE_INSTALL_DATADIR}/icons/hicolor/scalable/apps)
install(FILES LICENSE DESTINATION ${CMAKE_INSTALL_DATADIR}/licenses/crew)
