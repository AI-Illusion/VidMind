"""Only report ready once the local GPU model is usable."""
import json
import os
import sys
from urllib.request import urlopen


def ready(data):
    return (data.get("status") == "ok" and data.get("cudaAvailable") is True
            and data.get("asrModel") == os.environ.get("LOCAL_ASR_MODEL_NAME", "qwen3-asr-0.6b"))


if __name__ == "__main__":
    with urlopen("http://127.0.0.1:18000/health", timeout=4) as response:
        sys.exit(0 if ready(json.load(response)) else 1)
