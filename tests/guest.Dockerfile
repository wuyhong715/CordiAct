# Debian 13 userland, no external Codex or Node. Simulates a CordiHost guest
# that may be unable to create a nested user namespace.
FROM debian:trixie-slim@sha256:faa19aad47c2bab02ff384beff2e98af8a452d6a089015a639b502e123d48979
RUN apt-get -o Acquire::Retries=3 update && \
    apt-get -o Acquire::Retries=3 install --no-install-recommends -y \
      ca-certificates git python3 libssl3t64 libstdc++6 libatomic1 && \
    rm -rf /var/lib/apt/lists/* && \
    useradd -m -u 1000 -s /bin/bash cordi
USER cordi
ENV HOME=/home/cordi LANG=C.UTF-8 PYTHONDONTWRITEBYTECODE=1
WORKDIR /home/cordi
ENTRYPOINT ["bash", "/suite/tests/guest.sh"]
