#!/bin/sh
set -eu
# Docker Desktop can start existing containers in parallel, without Compose's health gate.
if [ -n "${ASR_READY_URL:-}" ]; then
  echo "Waiting for the local ASR model"
  /opt/tools/bin/python - "$ASR_READY_URL" <<'PY'
import json, sys, time, urllib.request
deadline = time.monotonic() + 150
while time.monotonic() < deadline:
    try:
        with urllib.request.urlopen(sys.argv[1], timeout=3) as response:
            status = json.load(response)
        if status.get("status") == "ok" and status.get("cudaAvailable") is True:
            break
    except (OSError, ValueError):
        pass
    time.sleep(2)
else:
    sys.exit("ASR unavailable after 150 seconds. Check docker compose logs asr.")
PY
fi
# Keep the same MinIO signing host as the browser and the existing broker address.
for port in 20909 20911; do
  socat TCP4-LISTEN:$port,bind=127.0.0.1,reuseaddr,fork TCP4:rmqbroker:$port &
done
socat TCP4-LISTEN:${MINIO_API_PORT:-9000},bind=127.0.0.1,reuseaddr,fork TCP4:minio:9000 &
exec /opt/java/openjdk/bin/java -Djava.net.preferIPv4Stack=true -Xmx512m -XX:ActiveProcessorCount=4 -jar /app/server.jar
