import unittest
from unittest.mock import patch

from healthcheck import ready


class HealthTest(unittest.TestCase):
    @patch.dict("os.environ", {"LOCAL_ASR_MODEL_NAME": "qwen3-asr-0.6b"})
    def test_requires_ready_gpu_and_expected_model(self):
        response = dict(status="ok", cudaAvailable=True, asrModel="qwen3-asr-0.6b")
        self.assertTrue(ready(response))
        for mismatch in [dict(status="loading"), dict(status="degraded"),
                         dict(cudaAvailable=False), dict(asrModel="other")]:
            self.assertFalse(ready({**response, **mismatch}))
