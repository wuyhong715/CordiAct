# User-space compatibility fixture only. Native runner, no VM, no Android privileges.
FROM debian:trixie-slim@sha256:faa19aad47c2bab02ff384beff2e98af8a452d6a089015a639b502e123d48979
RUN apt-get -o Acquire::Retries=3 update && \
    apt-get -o Acquire::Retries=3 install --no-install-recommends -y \
      ca-certificates python3 xvfb xterm icewm x11-apps fonts-dejavu-core fonts-wqy-microhei \
      libxkbcommon-x11-0 libx11-xcb1 libxi6 libxcursor1 libxrandr2 xauth xdotool && \
    rm -rf /var/lib/apt/lists/* && \
    useradd -m -u 1000 -s /bin/bash cordi && \
    install -d -o cordi -g cordi -m 0700 /run/user/1000 /home/cordi/Share
USER cordi
ENV HOME=/home/cordi LANG=C.UTF-8 XDG_RUNTIME_DIR=/run/user/1000 PYTHONDONTWRITEBYTECODE=1
WORKDIR /home/cordi
ENTRYPOINT ["bash", "/suite/tests/guest.sh"]
