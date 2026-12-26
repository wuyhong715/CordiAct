# User-space compatibility fixture only. Native runner, no VM, no Android privileges.
FROM debian:trixie-slim@sha256:faa19aad47c2bab02ff384beff2e98af8a452d6a089015a639b502e123d48979
RUN apt-get -o Acquire::Retries=3 update && \
    apt-get -o Acquire::Retries=3 install --no-install-recommends -y \
      ca-certificates python3 xvfb xterm icewm x11-apps x11-utils fonts-dejavu-core fonts-wqy-microhei \
      libx11-xcb1 libxi6 libxcursor1 libxrandr2 xauth xdotool && \
    rm -rf /var/lib/apt/lists/* && \
    useradd -m -u 1000 -s /bin/bash cordi && \
    install -d -o cordi -g cordi -m 0700 /run/user/1000 /home/cordi/Share
# Debian 13's libxdo3 pulls in libxkbcommon0 exclusively for the test driver.
# Keep it available to xdotool, outside the application's loader search path.
RUN mkdir -p /opt/xdotool/lib && \
    mv /usr/lib/aarch64-linux-gnu/libxkbcommon.so.0* /opt/xdotool/lib/ && \
    printf '%s\n' '#!/bin/sh' 'exec env LD_LIBRARY_PATH=/opt/xdotool/lib /usr/bin/xdotool "$@"' \
      > /usr/local/bin/xdotool && chmod 755 /usr/local/bin/xdotool
USER cordi
ENV HOME=/home/cordi LANG=C.UTF-8 XDG_RUNTIME_DIR=/run/user/1000 PYTHONDONTWRITEBYTECODE=1
WORKDIR /home/cordi
ENTRYPOINT ["bash", "/suite/tests/guest.sh"]
