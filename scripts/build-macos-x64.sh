#!/usr/bin/env bash
set -euo pipefail

jdk=$1
arm=desktop/build/compose/binaries/main-release/app/legado.app/Contents
out=$PWD/desktop/build/macos-x64
contents=$out/legado.app/Contents
app=$contents/app
runtime=$contents/runtime/Contents

mkdir -p "$contents/MacOS" "$runtime/MacOS"
rsync -a --exclude='_CodeSignature' --exclude='MacOS/' --exclude='/runtime/Contents/Home/' \
    --exclude='libskiko-macos-arm64.dylib*' --exclude='liblegado_quickjs.dylib' "$arm/" "$contents/"

# 从同一份应用读取模块列表；交叉 jlink 不运行目标 JVM 生成 CDS。
modules=$(awk -F'"' '/^MODULES=/ { gsub(/ /, ",", $2); print $2 }' "$arm/runtime/Contents/Home/release")
jlink --module-path "$jdk/jmods" --add-modules "$modules" --output "$runtime/Home" \
    --strip-java-debug-attributes --no-header-files --no-man-pages --compress=zip-6
cp "$runtime/Home/lib/libjli.dylib" "$runtime/MacOS/"
jmod extract --dir "$out/jpackage" "$jdk/jmods/jdk.jpackage.jmod"
install -m755 "$out/jpackage/classes/jdk/jpackage/internal/resources/jpackageapplauncher" "$contents/MacOS/legado"

llvm=$(llvm-config --bindir)
cmake -G Ninja -S modules/quickjs-android-native/src/main/cpp -B "$out/quickjs" \
    -DCMAKE_TOOLCHAIN_FILE="$PWD/compat/quickjs/toolchains/zig-macos.cmake" \
    -DCMAKE_SYSTEM_PROCESSOR=x86_64 -DCMAKE_BUILD_TYPE=Release -DJDK_INCLUDE_DIR="$jdk/include" \
    -DCMAKE_AR="$llvm/llvm-ar" -DCMAKE_RANLIB="$llvm/llvm-ranlib" \
    -DCMAKE_LIBRARY_OUTPUT_DIRECTORY="$app/resources"
cmake --build "$out/quickjs" --target legado_quickjs --parallel 2

# 只替换 Intel 副本中的原生资源，沿用 jpackage 的类路径与 ProGuard 处理后的类。
replace_jni() {
    local jar=$1 old=$2 entry=$3
    file "$entry" | grep -F 'Mach-O 64-bit x86_64'
    zip -qd "$jar" "$old"
    zip -q "$jar" "$entry"
    unzip -p "$jar" "$entry" | cmp - "$entry"
}
cd "$out/natives"
cp libskiko-macos-x64.dylib{,.sha256} "$app/"
replace_jni "$app"/jna-[0-9]*.jar 'com/sun/jna/darwin-aarch64/*' com/sun/jna/darwin-x86-64/libjnidispatch.jnilib
replace_jni "$app"/sqlite-bundled-jvm-*.jar 'natives/osx_arm64/*' natives/osx_x64/libsqliteJni.dylib
