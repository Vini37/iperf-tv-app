#!/bin/bash
set -e

ARCHS=("aarch64-linux-android" "armv7a-linux-androideabi" "x86_64-linux-android")
API_LEVEL=24
TOOLCHAIN=/ndk/toolchains/llvm/prebuilt/linux-x86_64

mkdir -p /output/jniLibs

for ARCH in "${ARCHS[@]}"; do
    echo "Building for $ARCH..."

    case $ARCH in
        aarch64-linux-android)    JNI_ABI="arm64-v8a" ;;
        armv7a-linux-androideabi) JNI_ABI="armeabi-v7a" ;;
        x86_64-linux-android)     JNI_ABI="x86_64" ;;
    esac

    export CC=$TOOLCHAIN/bin/$ARCH$API_LEVEL-clang
    export CXX=$TOOLCHAIN/bin/$ARCH$API_LEVEL-clang++

    make clean || true

    ./configure \
        --host=$ARCH \
        --prefix=/tmp/iperf-$ARCH \
        --disable-shared \
        --enable-static \
        --without-openssl

    make -j$(nproc)
    make install

    mkdir -p /output/jniLibs/$JNI_ABI
    cp /tmp/iperf-$ARCH/bin/iperf3 /output/jniLibs/$JNI_ABI/libiperf3.so
done
