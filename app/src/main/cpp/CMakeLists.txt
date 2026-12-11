cmake_minimum_required(VERSION 3.18)
project(discnative C)

# libdvdcss is fetched and configured by the CI workflow (see .github/workflows/build.yml).
set(DVDCSS_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/libdvdcss)
if(NOT EXISTS ${DVDCSS_DIR}/config.h)
    message(FATAL_ERROR "libdvdcss not prepared in ${DVDCSS_DIR}: run scripts/fetch_libdvdcss.sh")
endif()

file(GLOB DVDCSS_SRC ${DVDCSS_DIR}/src/*.c)

add_library(discnative SHARED jni_disc.c dvdglue.c ${DVDCSS_SRC})

target_include_directories(discnative PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${DVDCSS_DIR}
    ${DVDCSS_DIR}/src)

target_compile_definitions(discnative PRIVATE HAVE_CONFIG_H)
target_compile_options(discnative PRIVATE -fvisibility=hidden -O2)

set_source_files_properties(${DVDCSS_SRC} PROPERTIES
    COMPILE_OPTIONS "-include;${CMAKE_CURRENT_SOURCE_DIR}/dvdglue_pre.h;-w")

target_link_options(discnative PRIVATE -Wl,-Bsymbolic -Wl,--exclude-libs,ALL)
target_link_libraries(discnative log)
