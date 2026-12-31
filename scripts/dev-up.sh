#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

for command in docker curl java node; do
  command -v "$command" >/dev/null 2>&1 || {
    echo "Missing required command: $command" >&2
    exit 1
  }
done

if [[ ! -f .env ]]; then
  cp .env.example .env
  echo "Created .env. Set DEEPSEEK_API_KEY and replace the example passwords, then run this script again."
  exit 1
fi

set -a
# shellcheck disable=SC1091
source .env
set +a

for variable in \
  DB_PASSWORD MYSQL_ROOT_PASSWORD REDIS_PASSWORD MINIO_SECRET_KEY; do
  value="${!variable:-}"
  if [[ -z "$value" || "$value" == change-* ]]; then
    echo "Set a non-example value for $variable in .env" >&2
    exit 1
  fi
done

if [[ ! -d mysql/data/mysql && "${DB_USERNAME:-}" != "${MYSQL_APP_USER:-vidmind}" ]]; then
  echo "DB_USERNAME and MYSQL_APP_USER must match for a fresh database." >&2
  exit 1
fi

[[ -n "${LLM_API_KEY:-${DEEPSEEK_API_KEY:-${SILICONFLOW_API_KEY:-}}}" ]] || { echo "Set LLM_API_KEY or DEEPSEEK_API_KEY" >&2; exit 1; }

java_version="$(java -version 2>&1 | awk -F '"' '/version/ { print $2; exit }')"
java_major="${java_version%%.*}"
[[ "$java_major" == "1" ]] && java_major="$(cut -d. -f2 <<<"$java_version")"
node_major="$(node --version | sed 's/^v//' | cut -d. -f1)"
(( java_major >= 21 )) || { echo "JDK 21+ is required; found $java_version" >&2; exit 1; }
node_minor="$(node --version | cut -d. -f2)"
(( node_major > 22 || (node_major == 22 && node_minor >= 12) )) || { echo "Node.js 22.12+ is required; found $(node --version)" >&2; exit 1; }

for tool in ffmpeg ffprobe; do
  command -v "${FFMPEG_DIR:+$FFMPEG_DIR/}$tool" >/dev/null || { echo "Missing $tool" >&2; exit 1; }
done
"${YTDLP_PATH:-yt-dlp}" --version >/dev/null 2>&1 || echo "URL import unavailable. Check YTDLP_PATH." >&2
if [[ "${QDRANT_ENABLED:-true}" == true ]]; then
  [[ -n "${QDRANT_API_KEY:-}" && "$QDRANT_API_KEY" != change-* ]] || { echo "Set QDRANT_API_KEY" >&2; exit 1; }
  export COMPOSE_PROFILES=vector
fi
docker info >/dev/null
docker compose --env-file .env config --quiet

# This entry point prepares infrastructure for a host-side JVM, including stack-test.sh.
services=(mysql redis minio qdrant rmqbroker)
if [[ "${VIDMIND_MOCK_ASR:-0}" != 1 ]]; then services+=(asr); fi
docker compose --env-file .env up -d --wait --wait-timeout 240 "${services[@]}"
docker compose --env-file .env run --rm --no-deps rmq-topics

if [[ "${QDRANT_ENABLED:-true}" == true ]]; then
curl --fail --silent --show-error --retry 20 --retry-connrefused --retry-delay 1 \
  --header "api-key: ${QDRANT_API_KEY}" \
  http://127.0.0.1:6333/healthz >/dev/null
fi
curl --fail --silent --show-error --retry 20 --retry-connrefused --retry-delay 1 \
  "http://127.0.0.1:${MINIO_API_PORT:-9000}/minio/health/live" >/dev/null

docker compose --env-file .env ps
echo
echo "Infrastructure ready. Start the backend and frontend on the host."
