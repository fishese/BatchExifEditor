cmake_minimum_required(VERSION 3.22.1)
project(pme_mtime LANGUAGES C)

add_library(pme_mtime SHARED jpeg_modification_time.c jpeg_mtime_capability.c)
target_compile_definitions(pme_mtime PRIVATE _FILE_OFFSET_BITS=64)
target_compile_options(pme_mtime PRIVATE -Wall -Wextra -Werror)
target_link_options(pme_mtime PRIVATE
    "-Wl,-z,max-page-size=16384"
    "-Wl,-z,common-page-size=16384"
)
