# Native build for the OpenVPN methods (Proton OpenVPN).
#
# Embeds the official OpenVPN 3 C++ core (third_party/openvpn3, fetched and
# SHA256-pinned by scripts/fetch-openvpn-deps.sh) together with mbedTLS (TLS),
# asio (I/O) and fmt (string formatting), and exposes them to Kotlin through
# the JNI bridge in openvpn_bridge.cpp.
#
# Only the three translation units the client actually needs are compiled:
#   - openvpn_bridge.cpp        (Aimobix JNI glue, original code)
#   - client/ovpncli.cpp        (OpenVPN3 public client API)
#   - openvpn/crypto/data_epoch.cpp (epoch crypto helpers referenced by headers)
cmake_minimum_required(VERSION 3.22.1)
project(aimobix_openvpn LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# app/src/main/cpp -> repository root is four levels up.
set(DEPS "${CMAKE_CURRENT_LIST_DIR}/../../../../third_party")
set(CORE "${DEPS}/openvpn3")

if(NOT EXISTS "${CORE}/client/ovpncli.cpp")
    message(FATAL_ERROR
        "OpenVPN3 sources not found at ${CORE}. "
        "Run scripts/fetch-openvpn-deps.sh before building (CI does this automatically).")
endif()

# ---- fmt (MIT) -------------------------------------------------------------
set(FMT_TEST OFF CACHE BOOL "" FORCE)
set(FMT_DOC OFF CACHE BOOL "" FORCE)
set(FMT_INSTALL OFF CACHE BOOL "" FORCE)
add_subdirectory("${DEPS}/fmt" fmt EXCLUDE_FROM_ALL)

# ---- mbedTLS (Apache-2.0): TLS for the OpenVPN control channel -------------
set(ENABLE_TESTING OFF CACHE BOOL "" FORCE)
set(ENABLE_PROGRAMS OFF CACHE BOOL "" FORCE)
set(ENABLE_WARNINGS_AS_ERRORS OFF CACHE BOOL "" FORCE)
add_subdirectory("${DEPS}/mbedtls" mbedtls EXCLUDE_FROM_ALL)

# ---- libaimobix_openvpn.so -------------------------------------------------
add_library(aimobix_openvpn SHARED
    openvpn_bridge.cpp
    "${CORE}/client/ovpncli.cpp"
    "${CORE}/openvpn/crypto/data_epoch.cpp")

target_include_directories(aimobix_openvpn PRIVATE
    "${CORE}"
    "${DEPS}/asio/asio/include")

target_compile_definitions(aimobix_openvpn PRIVATE
    USE_ASIO
    ASIO_STANDALONE
    USE_MBEDTLS
    OPENVPN_CORE_API_VISIBILITY_HIDDEN)

target_compile_options(aimobix_openvpn PRIVATE
    -O2
    -fvisibility=hidden
    -ffunction-sections
    -fdata-sections
    -Wno-unused-parameter)

target_link_options(aimobix_openvpn PRIVATE
    -Wl,--gc-sections
    -Wl,-z,max-page-size=16384)

target_link_libraries(aimobix_openvpn PRIVATE
    mbedtls
    mbedx509
    mbedcrypto
    fmt::fmt
    log)
