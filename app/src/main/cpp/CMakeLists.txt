cmake_minimum_required(VERSION 3.22)
project(prism_camera C)

add_library(prism_camera SHARED camera_frame.c)
target_compile_options(prism_camera PRIVATE -O2 -Wall -Wextra -Werror)

add_library(prism_shadows SHARED floor_shadow.c floor_radiance.c floor_shadow_jni.c)
target_compile_options(prism_shadows PRIVATE -O3 -Wall -Wextra -Werror)
target_link_libraries(prism_shadows PRIVATE m)
