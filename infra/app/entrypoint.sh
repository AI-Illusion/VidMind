#!/bin/sh
set -eu
# Keep the same MinIO signing host as the browser and the existing broker address.
for port in 10909 10911; do
  socat TCP4-LISTEN:$port,bind=127.0.0.1,reuseaddr,fork TCP4:rmqbroker:$port &
done
socat TCP4-LISTEN:${MINIO_API_PORT:-9000},bind=127.0.0.1,reuseaddr,fork TCP4:minio:9000 &
exec /opt/java/openjdk/bin/java -Djava.net.preferIPv4Stack=true -Xmx512m -XX:ActiveProcessorCount=4 -jar /app/server.jar
