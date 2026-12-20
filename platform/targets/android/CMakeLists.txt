# SPDX-FileCopyrightText: Copyright 2020-2026 OpenRTX Contributors
#
# SPDX-License-Identifier: GPL-3.0-or-later

#
# Native part of the OpenRTX Android application, built by Gradle through
# externalNativeBuild. The source list mirrors openrtx_src and ui_src_default
# in meson.build: keep the two in sync.
#
cmake_minimum_required(VERSION 3.22.1)
project(openrtx_android C CXX)

set(OPENRTX_ROOT ${CMAKE_CURRENT_LIST_DIR}/../../..)

#
# codec2 comes from the meson subproject when it has been downloaded, otherwise
# from the same revision pinned in subprojects/codec2.wrap.
#
if (EXISTS ${OPENRTX_ROOT}/subprojects/codec2/src/codec2.c)
    set(CODEC2_DIR ${OPENRTX_ROOT}/subprojects/codec2)
else()
    include(FetchContent)
    FetchContent_Declare(codec2
        GIT_REPOSITORY https://github.com/drowe67/codec2-dev
        GIT_TAG        a298f3789d7ef9e829049ebe14da8845d97ba8c1
        SOURCE_SUBDIR  none)
    FetchContent_MakeAvailable(codec2)
    set(CODEC2_DIR ${codec2_SOURCE_DIR})
endif()

add_library(codec2 STATIC
    ${CODEC2_DIR}/src/dump.c
    ${CODEC2_DIR}/src/lpc.c
    ${CODEC2_DIR}/src/nlp.c
    ${CODEC2_DIR}/src/phase.c
    ${CODEC2_DIR}/src/quantise.c
    ${CODEC2_DIR}/src/postfilter.c
    ${CODEC2_DIR}/src/codec2.c
    ${CODEC2_DIR}/src/codec2_fft.c
    ${CODEC2_DIR}/src/lsp.c
    ${CODEC2_DIR}/src/sine.c
    ${CODEC2_DIR}/src/interp.c
    ${CODEC2_DIR}/src/kiss_fft.c
    ${CODEC2_DIR}/src/kiss_fftr.c
    ${CODEC2_DIR}/src/newamp1.c
    ${CODEC2_DIR}/src/codebook.c
    ${CODEC2_DIR}/src/codebookd.c
    ${CODEC2_DIR}/src/pack.c
    ${CODEC2_DIR}/src/codebooknewamp1.c
    ${CODEC2_DIR}/src/codebooknewamp1_energy.c
)

target_include_directories(codec2 PUBLIC
    ${OPENRTX_ROOT}/subprojects/packagefiles/codec2
    ${CODEC2_DIR}/src
)

target_compile_definitions(codec2 PRIVATE
    CODEC2_MODE_EN_DEFAULT=0
    CODEC2_MODE_3200_EN=1
    CODEC2_MODE_1600_EN=1
    FREEDV_MODE_EN_DEFAULT=0
)

# Exported symbols are gc roots of a shared library: hide codec2's, so the
# disabled modes, which use sources not built here, get collected.
target_compile_options(codec2 PRIVATE -w -fvisibility=hidden)

add_library(openrtx SHARED
    ${OPENRTX_ROOT}/openrtx/src/core/state.c
    ${OPENRTX_ROOT}/openrtx/src/core/threads.c
    ${OPENRTX_ROOT}/openrtx/src/core/battery.c
    ${OPENRTX_ROOT}/openrtx/src/core/graphics.c
    ${OPENRTX_ROOT}/openrtx/src/core/input.c
    ${OPENRTX_ROOT}/openrtx/src/core/utils.c
    ${OPENRTX_ROOT}/openrtx/src/core/queue.c
    ${OPENRTX_ROOT}/openrtx/src/core/chan.c
    ${OPENRTX_ROOT}/openrtx/src/core/gps.c
    ${OPENRTX_ROOT}/openrtx/src/core/dsp.cpp
    ${OPENRTX_ROOT}/openrtx/src/core/cps.c
    ${OPENRTX_ROOT}/openrtx/src/core/crc.c
    ${OPENRTX_ROOT}/openrtx/src/core/datetime.c
    ${OPENRTX_ROOT}/openrtx/src/core/openrtx.c
    ${OPENRTX_ROOT}/openrtx/src/core/audio_codec.c
    ${OPENRTX_ROOT}/openrtx/src/core/audio_stream.c
    ${OPENRTX_ROOT}/openrtx/src/core/audio_path.cpp
    ${OPENRTX_ROOT}/openrtx/src/core/data_conversion.c
    ${OPENRTX_ROOT}/openrtx/src/core/memory_profiling.cpp
    ${OPENRTX_ROOT}/openrtx/src/core/voicePrompts.c
    ${OPENRTX_ROOT}/openrtx/src/core/voicePromptUtils.c
    ${OPENRTX_ROOT}/openrtx/src/core/nvmem_access.c
    ${OPENRTX_ROOT}/openrtx/src/core/messages.c
    ${OPENRTX_ROOT}/openrtx/src/core/data_slicer.c
    ${OPENRTX_ROOT}/openrtx/src/core/vfo.c
    ${OPENRTX_ROOT}/openrtx/src/core/settings.c
    ${OPENRTX_ROOT}/openrtx/src/rtx/rtx.cpp
    ${OPENRTX_ROOT}/openrtx/src/rtx/OpMode_FM.cpp
    ${OPENRTX_ROOT}/openrtx/src/rtx/OpMode_M17.cpp
    ${OPENRTX_ROOT}/openrtx/src/protocols/M17/DSP.cpp
    ${OPENRTX_ROOT}/openrtx/src/protocols/M17/Golay.cpp
    ${OPENRTX_ROOT}/openrtx/src/protocols/M17/MetaText.cpp
    ${OPENRTX_ROOT}/openrtx/src/protocols/M17/Callsign.cpp
    ${OPENRTX_ROOT}/openrtx/src/protocols/M17/Modulator.cpp
    ${OPENRTX_ROOT}/openrtx/src/protocols/M17/Demodulator.cpp
    ${OPENRTX_ROOT}/openrtx/src/protocols/M17/FrameEncoder.cpp
    ${OPENRTX_ROOT}/openrtx/src/protocols/M17/FrameDecoder.cpp
    ${OPENRTX_ROOT}/openrtx/src/protocols/M17/LinkSetupFrame.cpp
    ${OPENRTX_ROOT}/openrtx/src/protocols/M17/PacketDeframer.cpp
    ${OPENRTX_ROOT}/openrtx/src/protocols/M17/PacketFramer.cpp
    ${OPENRTX_ROOT}/openrtx/src/protocols/M17/SmsPacket.cpp
    ${OPENRTX_ROOT}/openrtx/src/protocols/M17/MessageSource.cpp

    ${OPENRTX_ROOT}/openrtx/src/ui/default/ui.c
    ${OPENRTX_ROOT}/openrtx/src/ui/default/ui_main.c
    ${OPENRTX_ROOT}/openrtx/src/ui/default/ui_menu.c
    ${OPENRTX_ROOT}/openrtx/src/ui/default/ui_messages.c
    ${OPENRTX_ROOT}/openrtx/src/ui/default/ui_strings.c

    ${OPENRTX_ROOT}/lib/minmea/minmea.c
    ${OPENRTX_ROOT}/lib/QRCode/qrcode.c

    ${OPENRTX_ROOT}/platform/targets/android/platform.c
    ${OPENRTX_ROOT}/platform/targets/android/jni_bridge.c
    ${OPENRTX_ROOT}/platform/drivers/display/display_android.c
    ${OPENRTX_ROOT}/platform/drivers/keyboard/keyboard_android.c
    ${OPENRTX_ROOT}/platform/drivers/baseband/radio_android.c
    ${OPENRTX_ROOT}/platform/drivers/audio/audio_android.c
    ${OPENRTX_ROOT}/platform/drivers/audio/audio_host.c
    ${OPENRTX_ROOT}/platform/drivers/NVM/nvmem_linux.c
    ${OPENRTX_ROOT}/platform/drivers/NVM/posix_file.c
    ${OPENRTX_ROOT}/platform/drivers/CPS/cps_io_libc.c
    ${OPENRTX_ROOT}/platform/mcu/x86_64/drivers/delays.c
    ${OPENRTX_ROOT}/platform/mcu/x86_64/drivers/rng.cpp
)

target_include_directories(openrtx PRIVATE
    ${OPENRTX_ROOT}/openrtx/include
    ${OPENRTX_ROOT}/platform
    ${OPENRTX_ROOT}/platform/targets/android
    ${OPENRTX_ROOT}/platform/drivers/audio
    ${OPENRTX_ROOT}/lib/minmea/include
    ${OPENRTX_ROOT}/lib/QRCode/include
    ${OPENRTX_ROOT}/lib/qdec/include
)

execute_process(COMMAND git describe --tags --dirty --always
                WORKING_DIRECTORY ${OPENRTX_ROOT}
                OUTPUT_VARIABLE GIT_VER_ID
                ERROR_QUIET
                OUTPUT_STRIP_TRAILING_WHITESPACE)

target_compile_definitions(openrtx PRIVATE
    PLATFORM_ANDROID
    VP_USE_FILESYSTEM
    FONT_UBUNTU_REGULAR
    GIT_VERSION="${GIT_VER_ID}"
    CONFIG_SCREEN_WIDTH=160
    CONFIG_SCREEN_HEIGHT=128
    CONFIG_PIX_FMT_RGB565
    CONFIG_RTC
    sniprintf=snprintf
    vsniprintf=vsnprintf
)

set_target_properties(openrtx PROPERTIES
    C_STANDARD 99
    C_EXTENSIONS ON
    CXX_STANDARD 14
    CXX_EXTENSIONS OFF
)

target_compile_options(openrtx PRIVATE
    -ffunction-sections
    -fdata-sections
    -Wall
    -Werror=return-type
    $<$<COMPILE_LANGUAGE:CXX>:-fno-exceptions -fno-rtti -D__NO_EXCEPTIONS>
)

target_link_options(openrtx PRIVATE -Wl,--gc-sections)

target_link_libraries(openrtx PRIVATE codec2 log m)
