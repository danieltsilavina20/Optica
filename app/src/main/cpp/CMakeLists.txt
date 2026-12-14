cmake_minimum_required(VERSION 3.22.1)
project("optica_native" LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

include_directories(${CMAKE_CURRENT_SOURCE_DIR}/include)

find_library(LOG_LIB log)
find_library(JNIGRAPHICS_LIB jnigraphics)
find_library(ANDROID_LIB android)

# 1. Core NEON memory/LUT/threading/pyramid foundation
add_library(optica_core SHARED
    src/optica_core.cpp
)
target_link_libraries(optica_core PRIVATE
    ${LOG_LIB}
    ${JNIGRAPHICS_LIB}
)

# 2. Edge-directed deconvolution, chromatic aberration suppression & local tone mapping
add_library(optica_detail SHARED
    src/optica_detail.cpp
)
target_link_libraries(optica_detail PRIVATE
    optica_core
    ${LOG_LIB}
    ${JNIGRAPHICS_LIB}
)

# 3. Optical DSLR Portrait & Bokeh engine (zero foreground bleed / zero halo)
add_library(optica_bokeh SHARED
    src/optica_bokeh.cpp
)
target_link_libraries(optica_bokeh PRIVATE
    optica_core
    ${LOG_LIB}
    ${JNIGRAPHICS_LIB}
)

# 4. Multi-Frame Super-Resolution (MFSR) for crisp 108 MP output
add_library(optica_mfsr SHARED
    src/optica_mfsr.cpp
)
target_link_libraries(optica_mfsr PRIVATE
    optica_core
    optica_detail
    ${LOG_LIB}
    ${JNIGRAPHICS_LIB}
)

# 5. Computational Night Burst engine (pyramidal tile alignment + Wiener merge + shadow denoise)
add_library(optica_night SHARED
    src/optica_night.cpp
)
target_link_libraries(optica_night PRIVATE
    optica_core
    optica_detail
    ${LOG_LIB}
    ${JNIGRAPHICS_LIB}
)

# 6. Continuous Zoom Optical Flow & Photometric Bridge
add_library(optica_flow SHARED
    src/optica_flow.cpp
)
target_link_libraries(optica_flow PRIVATE
    optica_core
    ${LOG_LIB}
    ${JNIGRAPHICS_LIB}
)
