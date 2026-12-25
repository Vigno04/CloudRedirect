cmake_minimum_required(VERSION 3.20)
project(CloudRedirectUI VERSION 4.1.6 LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_AUTOMOC ON)
set(CMAKE_AUTORCC ON)

# ── Read version from Version.props ─────────────────────────────────────
if(NOT CR_RELEASE_VERSION)
    # Check parent dir first (normal layout), then source dir (flatpak sandbox)
    foreach(_vp "${CMAKE_CURRENT_SOURCE_DIR}/../Version.props" "${CMAKE_CURRENT_SOURCE_DIR}/Version.props")
        if(EXISTS "${_vp}")
            file(READ "${_vp}" VERSION_PROPS_CONTENT)
            string(REGEX MATCH "<ReleaseVersion>([^<]+)</ReleaseVersion>" _ "${VERSION_PROPS_CONTENT}")
            set(CR_RELEASE_VERSION "${CMAKE_MATCH_1}")
            string(REGEX MATCH "<ReleasePrerelease>([^<]*)</ReleasePrerelease>" _ "${VERSION_PROPS_CONTENT}")
            set(CR_PRERELEASE "${CMAKE_MATCH_1}")
            break()
        endif()
    endforeach()
endif()

if(NOT CR_RELEASE_VERSION)
    set(CR_RELEASE_VERSION "0.0.0")
endif()

# ── Generate version string ─────────────────────────────────────────────
if(CR_VERSION_OVERRIDE)
    set(CR_VERSION "${CR_RELEASE_VERSION}${CR_PRERELEASE}+${CR_VERSION_OVERRIDE}")
else()
    execute_process(
        COMMAND git rev-parse --short=7 HEAD
        WORKING_DIRECTORY ${CMAKE_CURRENT_SOURCE_DIR}
        OUTPUT_VARIABLE GIT_SHA
        OUTPUT_STRIP_TRAILING_WHITESPACE
        ERROR_QUIET
        RESULT_VARIABLE GIT_RESULT
    )
    if(GIT_RESULT EQUAL 0)
        set(CR_VERSION "${CR_RELEASE_VERSION}${CR_PRERELEASE}+${GIT_SHA}")
    else()
        set(CR_VERSION "${CR_RELEASE_VERSION}${CR_PRERELEASE}")
    endif()
endif()
message(STATUS "CloudRedirect UI version: ${CR_VERSION}")

find_package(Qt6 REQUIRED COMPONENTS Core Quick QuickControls2 Network)

qt_add_executable(cloud-redirect-ui
    src/main.cpp
    src/backend.cpp
    src/deployer.cpp
    src/oauthservice.cpp
    src/i18n.cpp
)

if(EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/../flatpak/icons/256x256/apps/cloudredirect.png")
    set(CR_ICON_FILE "${CMAKE_CURRENT_SOURCE_DIR}/../flatpak/icons/256x256/apps/cloudredirect.png")
    set(CR_ICON_BASE "${CMAKE_CURRENT_SOURCE_DIR}/../flatpak/icons/256x256/apps")
else()
    set(CR_ICON_FILE "${CMAKE_CURRENT_SOURCE_DIR}/icons/cloudredirect.png")
    set(CR_ICON_BASE "${CMAKE_CURRENT_SOURCE_DIR}/icons")
endif()

qt_add_resources(cloud-redirect-ui "appicon"
    PREFIX /icons
    BASE "${CR_ICON_BASE}"
    FILES "${CR_ICON_FILE}"
)

if(EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/../i18n/en.json")
    set(CR_I18N_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../i18n")
else()
    set(CR_I18N_DIR "${CMAKE_CURRENT_SOURCE_DIR}/i18n")
endif()

qt_add_resources(cloud-redirect-ui "i18n"
    PREFIX /i18n
    BASE "${CR_I18N_DIR}"
    FILES
        "${CR_I18N_DIR}/en.json"
        "${CR_I18N_DIR}/es.json"
        "${CR_I18N_DIR}/it.json"
        "${CR_I18N_DIR}/pt-BR.json"
        "${CR_I18N_DIR}/zh-CN.json"
)

qt_add_qml_module(cloud-redirect-ui
    URI CloudRedirect
    VERSION 1.0
    RESOURCE_PREFIX /
    QML_FILES
        qml/Main.qml
        qml/pages/SetupPage.qml
        qml/pages/DashboardPage.qml
        qml/pages/ActivityPage.qml
        qml/pages/AppsPage.qml
        qml/pages/BackupsPage.qml
        qml/pages/CloudProviderPage.qml
        qml/pages/MigrationPage.qml
        qml/pages/V4CloudPage.qml
)

target_include_directories(cloud-redirect-ui PRIVATE src)

target_compile_definitions(cloud-redirect-ui PRIVATE
    CR_VERSION="${CR_VERSION}"
)

target_link_libraries(cloud-redirect-ui PRIVATE
    Qt6::Quick
    Qt6::QuickControls2
    Qt6::Network
)

install(TARGETS cloud-redirect-ui DESTINATION bin)
