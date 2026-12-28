#!/bin/bash
set -e

ARCHS=("aarch64-linux-android" "armv7a-linux-androideabi" "x86_64-linux-android")
API_LEVEL=24
TOOLCHAIN=/ndk/toolchains/llvm/prebuilt/linux-x86_64

mkdir -p /output

for ARCH in "${ARCHS[@]}"; do
    echo "Building for $ARCH..."
    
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
    
    mkdir -p /output/$ARCH
    cp /tmp/iperf-$ARCH/bin/iperf3 /output/$ARCH/iperf3
done
