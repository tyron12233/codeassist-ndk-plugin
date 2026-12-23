package dev.codeassist.ndk.cmake

import java.nio.file.Files
import java.nio.file.Path

/** Small projects written the ways people write them. */
internal object CMakeFixtures {

    fun write(root: Path, files: Map<String, String>): Path {
        for ((name, text) in files) {
            val f = root.resolve(name)
            Files.createDirectories(f.parent)
            Files.write(f, text.trimIndent().replace("$$", "$").toByteArray())
        }
        return root
    }

    /** What CodeAssist's Gradle export writes for a module. */
    private fun exported(activity: Boolean) = """
        cmake_minimum_required(VERSION 3.22.1)
        project("demo" LANGUAGES C CXX)

        file(GLOB_RECURSE SOURCES CONFIGURE_DEPENDS
            "$${"$"}{CMAKE_CURRENT_SOURCE_DIR}/*.c"
            "$${"$"}{CMAKE_CURRENT_SOURCE_DIR}/*.cpp"
        )

        add_library(demo SHARED $${"$"}{SOURCES})

        target_compile_options(demo PRIVATE
            $<$<COMPILE_LANGUAGE:CXX>:-std=c++20>
            $<$<COMPILE_LANGUAGE:C>:-std=c17>
            $<$<NOT:$<CONFIG:Debug>>:-O2>
            "-DGREETING=\"hi there\""
        )
    """.trimIndent() + if (!activity) "\ntarget_link_libraries(demo log)\n" else "\n" + """
        add_library(native_app_glue STATIC $${"$"}{ANDROID_NDK}/sources/android/native_app_glue/android_native_app_glue.c)
        target_include_directories(demo PRIVATE $${"$"}{ANDROID_NDK}/sources/android/native_app_glue)
        set(CMAKE_SHARED_LINKER_FLAGS "$${"$"}{CMAKE_SHARED_LINKER_FLAGS} -u ANativeActivity_onCreate")
        target_link_libraries(demo native_app_glue android log)
    """.trimIndent()

    private const val CPP = "int f();\n"

    val ALL: Map<String, Map<String, String>> = mapOf(
        "exported" to mapOf("CMakeLists.txt" to exported(false), "a.cpp" to CPP, "sub/b.c" to CPP),
        "exported-activity" to mapOf("CMakeLists.txt" to exported(true), "a.cpp" to CPP),
        "studio-template" to mapOf(
            "CMakeLists.txt" to """
                # For more information about using CMake with Android Studio, read the documentation.
                cmake_minimum_required(VERSION 3.22.1)
                project("myapp")
                add_library($${"$"}{CMAKE_PROJECT_NAME} SHARED
                        # List C/C++ source files with relative paths to this CMakeLists.txt.
                        native-lib.cpp)
                find_library(log-lib log)
                target_link_libraries($${"$"}{CMAKE_PROJECT_NAME}
                        # List libraries link to the target library
                        android
                        $${"$"}{log-lib})
            """,
            "native-lib.cpp" to CPP,
        ),
        "imgui" to mapOf(
            "CMakeLists.txt" to """
                cmake_minimum_required(VERSION 3.10)
                project(game VERSION 1.4.2 LANGUAGES CXX C)
                set(CMAKE_CXX_STANDARD 20)
                set(CMAKE_CXX_STANDARD_REQUIRED ON)
                set(CMAKE_CXX_EXTENSIONS OFF)
                set(CMAKE_CXX_FLAGS "$${"$"}{CMAKE_CXX_FLAGS} -Wall -fno-rtti")
                set(IMGUI_DIR $${"$"}{CMAKE_CURRENT_SOURCE_DIR}/third_party/imgui)
                add_library(imgui STATIC
                    $${"$"}{IMGUI_DIR}/imgui.cpp $${"$"}{IMGUI_DIR}/backends/imgui_impl_opengl3.cpp)
                target_include_directories(imgui PUBLIC $${"$"}{IMGUI_DIR} $${"$"}{IMGUI_DIR}/backends)
                target_compile_definitions(imgui PUBLIC IMGUI_IMPL_OPENGL_ES3 PRIVATE IMGUI_INTERNAL=1)
                file(GLOB GAME src/*.cpp)
                list(FILTER GAME EXCLUDE REGEX ".*_test\\.cpp$")
                add_library(game SHARED $${"$"}{GAME})
                target_link_libraries(game PRIVATE imgui EGL GLESv3 android log)
                set_target_properties(game PROPERTIES OUTPUT_NAME "game-$${"$"}{PROJECT_VERSION_MAJOR}" CXX_VISIBILITY_PRESET hidden)
            """,
            "src/main.cpp" to CPP, "src/scene.cpp" to CPP, "src/scene_test.cpp" to CPP,
            "third_party/imgui/imgui.cpp" to CPP, "third_party/imgui/backends/imgui_impl_opengl3.cpp" to CPP,
        ),
        "nested" to mapOf(
            "CMakeLists.txt" to """
                cmake_minimum_required(VERSION 3.13)
                project(nested C CXX)
                option(WITH_EXTRA "extra code" ON)
                set(BUILD_SHARED_LIBS OFF)
                include(cmake/helpers.cmake)
                add_definitions(-DFROM_ROOT -DNAME=\"root\")
                add_subdirectory(core/lib)
                add_subdirectory(ui/lib)
                include_directories(common)
                add_library(app SHARED app.cpp $<TARGET_OBJECTS:objs> $${"$"}{CMAKE_CURRENT_BINARY_DIR}/gen.cpp)
                target_link_libraries(app core::core ui objs2)
                target_include_directories(app PRIVATE $${"$"}{CMAKE_CURRENT_BINARY_DIR} $${"$"}{CORE_DIRS})
                add_library(objs OBJECT objs.c)
                add_library(objs2 OBJECT objs2.c)
                target_include_directories(objs2 PUBLIC objs2inc)
                foreach(i RANGE 1 3)
                    math(EXPR n "($${"$"}{i} + 1) * 2")
                    list(APPEND NUMBERS $${"$"}{n})
                endforeach()
                string(REPLACE ";" "_" JOINED "$${"$"}{NUMBERS}")
                if(WITH_EXTRA AND "$${"$"}{CMAKE_SYSTEM_NAME}" STREQUAL "Android" AND NOT MSVC AND (ANDROID_ABI MATCHES "^arm(64)?"))
                    target_compile_definitions(app PRIVATE EXTRA=$${"$"}{JOINED} ARCH=$${"$"}{CMAKE_MATCH_1})
                elseif(TRUE)
                    message(FATAL_ERROR "wrong branch")
                endif()
                file(WRITE $${"$"}{CMAKE_CURRENT_BINARY_DIR}/gen.cpp "int gen = $${"$"}{n};\n")
                set(HAVE_THING 1)
                set(VERSION_TEXT "1.2")
                configure_file(config.h.in config.h)
            """,
            "config.h.in" to "#cmakedefine HAVE_THING\n#cmakedefine HAVE_OTHER\n#cmakedefine01 HAVE_THING\n#cmakedefine01 HAVE_OTHER\n#define V \"@VERSION_TEXT@\"\n#define W \"$${"$"}{VERSION_TEXT}\"\n",
            "cmake/helpers.cmake" to """
                function(make_lib name)
                    cmake_parse_arguments(L "QUIET" "KIND" "SRCS;DEFS" $${"$"}{ARGN})
                    add_library($${"$"}{name} $${"$"}{L_KIND} $${"$"}{L_SRCS})
                    target_compile_definitions($${"$"}{name} PRIVATE $${"$"}{L_DEFS})
                    set(LAST_LIB $${"$"}{name} PARENT_SCOPE)
                endfunction()
                macro(set_dirs var)
                    set($${"$"}{var} $${"$"}{ARGN})
                endmacro()
            """,
            "core/lib/CMakeLists.txt" to """
                make_lib(core KIND STATIC SRCS core.cpp DEFS CORE_BUILD LEVEL=2)
                add_library(core::core ALIAS $${"$"}{LAST_LIB})
                set(CORE_DIRS $${"$"}{CMAKE_CURRENT_SOURCE_DIR}/include CACHE INTERNAL "headers")
                target_include_directories(core PUBLIC $<BUILD_INTERFACE:$${"$"}{CMAKE_CURRENT_SOURCE_DIR}/include> $<INSTALL_INTERFACE:include>)
                target_compile_features(core PUBLIC cxx_std_20)
                set_source_files_properties(core.cpp PROPERTIES COMPILE_FLAGS "-Wno-unused -DONLY_HERE")
            """,
            "core/lib/core.cpp" to CPP,
            "ui/lib/CMakeLists.txt" to """
                set_dirs(DIRS a b)
                add_library(ui ui.cpp)
                target_include_directories(ui SYSTEM PUBLIC $${"$"}{DIRS})
                target_link_libraries(ui PUBLIC theme)
                target_compile_options(ui PRIVATE -Wextra "SHELL:-Xclang -fcolor-diagnostics")
                add_library(theme INTERFACE)
                target_include_directories(theme INTERFACE theme)
                target_compile_definitions(theme INTERFACE "THEME=$<IF:$<CONFIG:Debug>,dark,light>")
            """,
            "ui/lib/ui.cpp" to CPP, "app.cpp" to CPP, "objs.c" to CPP, "objs2.c" to CPP,
        ),
        "private-static-chain" to mapOf(
            "CMakeLists.txt" to """
                cmake_minimum_required(VERSION 3.22)
                project(chain CXX)
                add_library(inner STATIC inner.cpp)
                target_include_directories(inner PUBLIC inner)
                target_link_libraries(inner PRIVATE z)
                add_library(middle STATIC middle.cpp)
                target_link_libraries(middle PRIVATE inner)
                add_library(other SHARED other.cpp)
                target_link_libraries(other PRIVATE middle PUBLIC log)
                add_library(app SHARED app.cpp)
                target_link_libraries(app PRIVATE other debug GLESv2 optimized EGL)
                add_library(unused STATIC missing-on-purpose.cpp inner.cpp)
                set_target_properties(unused PROPERTIES EXCLUDE_FROM_ALL ON)
                add_executable(tool tool.cpp)
                target_link_libraries(tool middle)
            """.replace("missing-on-purpose.cpp ", ""),
            "inner.cpp" to CPP, "middle.cpp" to CPP, "other.cpp" to CPP, "app.cpp" to CPP, "tool.cpp" to CPP,
        ),
    )
}
