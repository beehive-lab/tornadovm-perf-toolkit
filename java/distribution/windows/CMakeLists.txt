# SPDX-License-Identifier: Apache-2.0
# The Start menu launcher of the Windows installer (java/webview/build.sh builds it with the window's library).
cmake_minimum_required(VERSION 3.16)
project(tornado_perf_launcher C RC)
add_executable(launcher WIN32 launcher.c launcher.rc)
target_link_libraries(launcher PRIVATE shell32 shlwapi user32)
if(MSVC)
  set_property(TARGET launcher PROPERTY MSVC_RUNTIME_LIBRARY "MultiThreaded")
  target_compile_options(launcher PRIVATE /W4 /WX)
  target_compile_definitions(launcher PRIVATE _CRT_SECURE_NO_WARNINGS)
endif()
