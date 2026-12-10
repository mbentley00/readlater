# node:22-slim (Debian/glibc) so better-sqlite3's prebuilt binary is used —
# alpine/musl would compile it from source.
FROM node:22-slim
WORKDIR /app
# ffmpeg (with libopus) compresses synthesized article audio to Opus.
RUN apt-get update && apt-get install -y --no-install-recommends ffmpeg \
    && rm -rf /var/lib/apt/lists/*
COPY package.json package-lock.json ./
RUN npm ci --omit=dev
COPY server.js web.js db.js llm.js pdf.js epub.js mobi.js tts.js transcribe.js extract.js inbound.js skip.js email.js reparse.js quality.js feeds.js youtube.js sleep.js topics.js photo.js ttsstream.js ./
ENV READLATER_DATA_DIR=/data \
    PORT=8090
EXPOSE 8090
CMD ["node", "server.js"]
