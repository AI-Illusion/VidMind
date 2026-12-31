import unittest
from types import SimpleNamespace
from unittest.mock import Mock, patch

import numpy as np
import server


class SpeechTest(unittest.TestCase):
    def test_silence_does_not_collapse_elapsed_time(self):
        model = Mock()
        model.transcribe.return_value = [SimpleNamespace(text="第二段", language="Chinese")]
        samples = np.concatenate([np.zeros(30 * 16000), np.ones(4 * 16000)])
        with patch.object(server, "asr_model", model), patch.object(
            server, "_decode_audio_to_16k_mono", return_value=samples
        ), patch.object(server, "ASR_CHUNK_SECONDS", 30):
            text, language, pieces = server._transcribe_sync(b"fixture")
        self.assertEqual((text, language), ("第二段", "Chinese"))
        self.assertEqual(pieces, [{"startMs": 30000, "endMs": 34000, "text": text}])
        model.transcribe.assert_called_once()
