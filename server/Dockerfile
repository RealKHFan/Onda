# Onda Server: Python + Proton's official Drive CLI, with a password store (pass) for each user's Proton sign-in;
# ffmpeg measures loudness, fpcalc (Chromaprint) fingerprints songs for AcoustID.
FROM debian:trixie-slim
ARG TARGETARCH
ARG PROTON_DRIVE_VERSION=0.9.0
RUN apt-get update \
 && apt-get install -y --no-install-recommends python3 python3-mutagen python3-cryptography pass ffmpeg libchromaprint-tools \
      ca-certificates curl \
 && case "$TARGETARCH" in \
      amd64) arch=linux-x64; sum=3533025ba69ae112b64e3e01fbcc1ad0688136a4043f6cf6a72886967d85fdcd9ec235479c2e113171614be5225bfba93427509a05ca5aa6071d924fa7e91ca8 ;; \
      arm64) arch=linux-arm64; sum=c8d5a6b174e57f06d05cb5483400b9963faf58e743b6b33706bb73ecff718047ffce6b439994255b94b5b226b90d2e91bef7418ec96c1c3f5d8bf39b6cd01321 ;; \
      *) echo "Onda Server runs on amd64 and arm64 only" >&2; exit 1 ;; \
    esac \
 && curl -fsSL -o /usr/local/bin/proton-drive "https://proton.me/download/drive/cli/$PROTON_DRIVE_VERSION/$arch/proton-drive" \
 && echo "$sum  /usr/local/bin/proton-drive" | sha512sum -c - \
 && chmod 755 /usr/local/bin/proton-drive \
 && apt-get purge -y curl && apt-get autoremove -y && rm -rf /var/lib/apt/lists/* \
 && useradd --system --uid 1000 --home-dir /data --shell /usr/sbin/nologin onda
COPY onda_server /app/onda_server
COPY entrypoint.sh /app/entrypoint.sh
WORKDIR /app
ENV ONDA_DATA=/data ONDA_CACHE=/cache ONDA_PORT=4747 PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1
EXPOSE 4747
VOLUME ["/data", "/cache"]
HEALTHCHECK --interval=1m --timeout=10s CMD python3 -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:4747/api/status', timeout=5)"
ENTRYPOINT ["/app/entrypoint.sh"]
