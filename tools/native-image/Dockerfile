FROM ghcr.io/graalvm/native-image-community:25 AS graal
FROM fedora:45
RUN dnf -y -q install mpv-libs gcc glibc-devel zlib-devel libstdc++-devel \
      libX11 libXext libXi libXrender libXtst libXrandr fontconfig freetype dejavu-sans-fonts google-noto-sans-fonts \
      mesa-dri-drivers mesa-libGL libglvnd-glx dbus-daemon python3-dbus python3-gobject-base \
    && dnf clean all
COPY --from=graal /usr/lib64/graalvm/graalvm-community-java25 /opt/graalvm
ENV JAVA_HOME=/opt/graalvm PATH=/opt/graalvm/bin:$PATH
