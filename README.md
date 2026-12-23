# CodeAssist NDK (C/C++) plugin

A plugin for [CodeAssist](https://github.com/tyron12233/CodeAssist), shipped as its own Android app. Install it
next to CodeAssist and the IDE picks it up (Plugins > Get plugins lists the released builds).

It compiles against the CodeAssist plugin SPI, which [JitPack](https://jitpack.io/#tyron12233/CodeAssist) builds from
a CodeAssist release tag (`codeassistSpi` in `gradle/libs.versions.toml`).

## Build

```
./gradlew assembleDebug
```

The toolchain the plugin carries is built or fetched by the scripts in `tools/` (see the README there). Without it
the APK still builds and installs, and reports that it has no toolchain for the device.

## Native settings

A module's native build is the `[ndk]` table of its `module.toml`. Every key has a default, so an empty table builds
`src/main/cpp` into `libnative-lib.so` for arm64-v8a. Paths are relative to the module.

| Key | What it is |
| --- | --- |
| `sourceDirs` | folders of C and C++ sources, `["src/main/cpp"]` |
| `libraryName` | the name `System.loadLibrary` takes |
| `abis` | any of `arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64` |
| `minSdk` | the oldest Android the code runs on, 21 to 26 |
| `cppStandard`, `cStandard` | `c++17`, `c17` |
| `stl` | `c++_static`, `c++_shared` or `none` |
| `optimization` | `-O2` |
| `compilerFlags`, `linkerFlags` | extra flags, as clang takes them |
| `includeDirs` | more folders to find headers in |
| `linkLibraries` | system libraries: `["log", "android"]` |
| `prebuiltLibraries` | `.so` and `.a` files you have: `["libs/{abi}/libpng.so"]`; a `.so` is packaged too |
| `nativeActivity` | builds the NativeActivity glue in |
| `cmake` | a `CMakeLists.txt` that says what to build instead |
| `cmakeArguments` | `["-DWITH_AUDIO=OFF"]` |

### CMake projects

```toml
[ndk]
cmake = "src/main/cpp/CMakeLists.txt"
```

New projects start with such a script. A module without the `cmake` setting is built from the `[ndk]` table alone, also
when "Add C++ to Module" made it.

The plugin reads the script itself; there is no CMake or ninja on the device. Every shared library the script declares
is built and packaged, with the static, object and interface libraries they link. The settings `abis`, `minSdk`,
`stl`, `optimization` and `compilerFlags` still apply, and the script decides the rest.

It covers variables, functions, conditions and loops, `add_subdirectory`, the `target_*` commands, imported libraries,
`configure_file`, generator expressions, and the compiler checks (`check_symbol_exists` and its like). Two things
are skipped with a line in the build log, since they rarely matter to a library: `add_custom_target` and
`file(GENERATE)`. Anything else it does not do fails the build at its line: `add_custom_command`, `execute_process`,
`try_compile`, downloads (`FetchContent` needs `-DFETCHCONTENT_SOURCE_DIR_<NAME>=`), and `find_package` for anything but
`Threads`, `ZLIB` and packages found through `<Name>_DIR`.

## Release

Publishing a GitHub release tagged `v<version>` runs the release workflow in `.github/workflows`, which builds a
signed APK per ABI and attaches it to that release.

History before the move lives in the CodeAssist repository under `samples/ndk-plugin`.
