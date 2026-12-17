FROM node:26-alpine

WORKDIR /app

COPY core ./core
COPY docs ./docs
COPY addons ./addons
COPY runners ./runners
COPY LICENSE README.md THIRD-PARTY-NOTICES.md ./

ENV JARVIS_DATA_DIR=/data \
    JARVIS_HOST=0.0.0.0 \
    JARVIS_PORT=8099

EXPOSE 8099
VOLUME ["/data"]

HEALTHCHECK --interval=30s --timeout=5s --start-period=20s --retries=3 \
  CMD wget -q -O /dev/null http://127.0.0.1:8099/api/health || exit 1

CMD ["node", "core/server.mjs", "--install-dir", "/app", "--data", "/data", "--host", "0.0.0.0", "--port", "8099"]
