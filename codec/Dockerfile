# EaseBeam external codec pack builder (io.easebeam.codec)
# Builds LGPL-2.1 FFmpeg 4.4.5 shared libraries + libeasebeam_codec.so + codecpack APKs.
#
# Usage (run from repository root):
#   docker build -t easebeam-codec-builder -f codec/Dockerfile codec/
#   # Linux / macOS / Git Bash:
#   docker run --rm -v "$PWD:/workspace" easebeam-codec-builder
#   # PowerShell:
#   docker run --rm -v "${PWD}:/workspace" easebeam-codec-builder
#
# Optional overrides:
#   -e ABIS=armeabi-v7a          (default: "armeabi-v7a x86")
#   -e JOBS=8                    (default: host nproc)
#   --user "$(id -u):$(id -g)" -e HOME=/tmp -e GRADLE_USER_HOME=/tmp/.gradle
#                                (optional non-root run so output files match host UID)
#
# Outputs (written directly into the mounted workspace, gitignored):
#   codec/out/<abi>/{libavutil,libswresample,libavcodec,libavformat,libeasebeam_codec}.so
#   codec/pack/build/outputs/apk/debug/codecpack-debug.apk
#   codec/pack/build/outputs/apk/release/codecpack-release-unsigned.apk
#
# Note: This image contains build tools only — no FFmpeg binaries or signing keys.
# Users build from upstream FFmpeg source (verified via sha256 in codec/ffmpeg/build.sh).

FROM eclipse-temurin:17-jdk-jammy

ARG CMDLINE_TOOLS_REV=11076708
# Verified against Google's official repository2-3.xml (publishes SHA-1 only, no SHA-256)
ARG CMDLINE_TOOLS_SIZE=153607504
ARG CMDLINE_TOOLS_SHA1=d313adb7aedccf6cf0cfca51ec180f0059f5f8f8
ARG ANDROID_COMPILE_SDK=34
ARG ANDROID_BUILD_TOOLS=34.0.0
ARG ANDROID_NDK_VERSION=27.0.12077973

ENV DEBIAN_FRONTEND=noninteractive \
    ANDROID_HOME=/opt/android-sdk \
    ANDROID_SDK_ROOT=/opt/android-sdk \
    ANDROID_NDK_ROOT=/opt/android-sdk/ndk/${ANDROID_NDK_VERSION}
ENV PATH="${ANDROID_HOME}/cmdline-tools/latest/bin:${ANDROID_HOME}/platform-tools:${ANDROID_HOME}/build-tools/${ANDROID_BUILD_TOOLS}:${PATH}"

RUN apt-get update && apt-get install -y --no-install-recommends \
        bash \
        ca-certificates \
        coreutils \
        curl \
        make \
        patch \
        unzip \
        xz-utils \
    && rm -rf /var/lib/apt/lists/*

RUN mkdir -p "${ANDROID_HOME}/cmdline-tools" \
    && curl -fL "https://dl.google.com/android/repository/commandlinetools-linux-${CMDLINE_TOOLS_REV}_latest.zip" -o /tmp/cmdline-tools.zip \
    && [ "$(wc -c < /tmp/cmdline-tools.zip)" -eq "${CMDLINE_TOOLS_SIZE}" ] \
    && echo "${CMDLINE_TOOLS_SHA1}  /tmp/cmdline-tools.zip" | sha1sum -c - \
    && unzip -q /tmp/cmdline-tools.zip -d /tmp/cmdline-tools \
    && mv /tmp/cmdline-tools/cmdline-tools "${ANDROID_HOME}/cmdline-tools/latest" \
    && rm -rf /tmp/cmdline-tools /tmp/cmdline-tools.zip \
    && (yes || true) | sdkmanager --licenses > /dev/null \
    && sdkmanager \
        "platform-tools" \
        "platforms;android-${ANDROID_COMPILE_SDK}" \
        "build-tools;${ANDROID_BUILD_TOOLS}" \
        "ndk;${ANDROID_NDK_VERSION}"

WORKDIR /workspace

CMD ["bash", "-c", "set -euo pipefail; restore_local_props() { if [ -f .local.properties.docker-bak ]; then mv .local.properties.docker-bak local.properties; fi; }; if [ -f .local.properties.docker-bak ] && [ -f local.properties ]; then echo 'ERROR: both local.properties and .local.properties.docker-bak exist; refusing to overwrite backup' >&2; exit 1; fi; if [ -f .local.properties.docker-bak ] && [ ! -f local.properties ]; then restore_local_props; fi; if [ -f local.properties ]; then mv local.properties .local.properties.docker-bak; trap restore_local_props EXIT; trap 'restore_local_props; exit 130' INT; trap 'restore_local_props; exit 143' TERM; fi; bash ./codec/ffmpeg/build.sh && bash ./gradlew --no-daemon :codecpack:assembleDebug :codecpack:assembleRelease"]
