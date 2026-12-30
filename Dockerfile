# ==========================================
# Этап 1: Сборка нативного iperf3
# ==========================================
FROM debian:bookworm-slim AS iperf-builder

RUN apt-get update && apt-get install -y \
    wget \
    unzip \
    build-essential \
    file \
    ca-certificates \
    && rm -rf /var/lib/apt/lists/*

ENV NDK_VERSION=r25c
RUN wget -q https://dl.google.com/android/repository/android-ndk-${NDK_VERSION}-linux.zip && \
    unzip -q android-ndk-${NDK_VERSION}-linux.zip && \
    mv android-ndk-${NDK_VERSION} /ndk && \
    rm android-ndk-${NDK_VERSION}-linux.zip

ENV TOOLCHAIN=/ndk/toolchains/llvm/prebuilt/linux-x86_64
ENV PATH=$TOOLCHAIN/bin:$PATH

WORKDIR /build
RUN wget -q https://downloads.es.net/pub/iperf/iperf-3.17.1.tar.gz && \
    tar -xzf iperf-3.17.1.tar.gz && \
    rm iperf-3.17.1.tar.gz

WORKDIR /build/iperf-3.17.1
COPY build_iperf.sh .
RUN chmod +x build_iperf.sh && ./build_iperf.sh

# ==========================================
# Этап 2: Сборка и Подпись Android APK
# ==========================================
FROM eclipse-temurin:17-jdk-jammy AS apk-builder

RUN apt-get update && apt-get install -y wget unzip && rm -rf /var/lib/apt/lists/*

# Копируем keystore и keystore.properties
COPY app/keystore.jks /project/app/keystore.jks
COPY keystore.properties /project/keystore.properties

ENV ANDROID_SDK_ROOT=/opt/android-sdk
RUN mkdir -p ${ANDROID_SDK_ROOT}/cmdline-tools && \
    wget -q https://dl.google.com/android/repository/commandlinetools-linux-9477386_latest.zip -O /tmp/tools.zip && \
    unzip -q /tmp/tools.zip -d ${ANDROID_SDK_ROOT}/cmdline-tools && \
    mv ${ANDROID_SDK_ROOT}/cmdline-tools/cmdline-tools ${ANDROID_SDK_ROOT}/cmdline-tools/latest && \
    rm /tmp/tools.zip

ENV PATH=${PATH}:${ANDROID_SDK_ROOT}/cmdline-tools/latest/bin:${ANDROID_SDK_ROOT}/platform-tools

RUN yes | sdkmanager --licenses > /dev/null
RUN sdkmanager "platform-tools" "platforms;android-34" "build-tools;34.0.0"

WORKDIR /project

# Копируем собранные бинарники как нативные библиотеки (jniLibs)
COPY --from=iperf-builder /output/jniLibs/ ./app/src/main/jniLibs/

# Копируем исходный код приложения
COPY . .

# Копируем gradle-wrapper.jar
COPY gradle/wrapper/gradle-wrapper.jar ./gradle/wrapper/gradle-wrapper.jar

# Сборка APK
RUN chmod +x ./gradlew
RUN ./gradlew assembleRelease --no-daemon

# Проверяем, что APK создан
RUN ls -la /project/app/build/outputs/apk/release/

# ==========================================
# Этап 3: Финальный образ
# ==========================================
FROM alpine:latest
WORKDIR /dist
COPY --from=apk-builder /project/app/build/outputs/apk/release/app-release.apk ./iperf-tv.apk
CMD ["echo", "Build complete. APK is in /dist/iperf-tv.apk"]
