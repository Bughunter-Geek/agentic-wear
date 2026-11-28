import base64
import importlib.util
from pathlib import Path
from types import SimpleNamespace
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location('bark_worker', Path(__file__).parents[1] / 'bark_worker.py')
worker = importlib.util.module_from_spec(spec)
spec.loader.exec_module(worker)


class DecoderTest(unittest.TestCase):
    def test_bad_mime_or_payload_never_spawns_decoder(self):
        with patch.object(worker.subprocess, 'run') as run:
            for audio, mime in [('!!!!', 'audio/aac'), (None, 'audio/aac'), ('x', 'text/plain'),
                                (base64.b64encode(b'x' * 1023).decode(), 'audio/aac'),
                                ('A' * (((worker.MAX_AUDIO_BYTES + 2) // 3) * 4 + 1), 'audio/aac')]:
                with self.assertRaises((ValueError, TypeError)):
                    worker.decode_audio(audio, mime, '/ffmpeg')
            run.assert_not_called()

    def test_aac_and_mp4_decode_from_memory_with_pipe_only_protocol(self):
        for mime, demuxer in [('audio/aac', 'aac'), ('audio/mp4', 'mov')]:
            with self.subTest(mime=mime), patch.object(worker.subprocess, 'run', return_value=SimpleNamespace(returncode=0, stdout=b'\0' * 64000)) as run:
                out = worker.decode_audio(base64.b64encode(b'x' * 2048).decode(), mime, '/ffmpeg')
                self.assertEqual(len(out), 64000)
                command = run.call_args.args[0]
                self.assertEqual(command[command.index('-protocol_whitelist') + 1], 'pipe')
                self.assertEqual(command[command.index('-i') + 1], 'pipe:0')
                self.assertEqual(command[command.index('-f') + 1], demuxer)
                self.assertEqual(command[-1], 'pipe:1')
                self.assertEqual(run.call_args.kwargs['input'], b'x' * 2048)
                self.assertEqual(run.call_args.kwargs['timeout'], 30)

    def test_empty_failed_and_overlength_decodes_are_rejected(self):
        for code, data in [(1, b'\0' * 8), (0, b''), (0, b'\0' * (worker.MAX_SECONDS * 64000 + 4))]:
            with patch.object(worker.subprocess, 'run', return_value=SimpleNamespace(returncode=code, stdout=data)):
                with self.assertRaises(ValueError):
                    worker.decode_audio(base64.b64encode(b'x' * 2048).decode(), 'audio/aac', '/ffmpeg')


if __name__ == '__main__':
    unittest.main()
