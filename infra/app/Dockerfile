FROM eclipse-temurin:21-jre AS runtime
RUN apt-get -o Acquire::Retries=3 update && apt-get install -y --no-install-recommends ffmpeg tesseract-ocr tesseract-ocr-chi-sim tesseract-ocr-eng socat python3-venv tini && python3 -m venv /opt/tools && /opt/tools/bin/pip install --no-cache-dir yt-dlp && rm -rf /var/lib/apt/lists/*
ENV PATH="/opt/tools/bin:${PATH}"

WORKDIR /app
COPY server/target/server-*.jar /app/server.jar
COPY infra/app/entrypoint.sh /app/entrypoint.sh
ENV HOME=/tmp
USER 10001:10001
ENTRYPOINT ["/usr/bin/tini","-g","--","/bin/sh","/app/entrypoint.sh"]
