"""Offline step 24 guards; exercise the actual no-copy patch command in a temporary checkout."""
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


SCRIPT = Path(__file__).with_name('patch.py').resolve()
PLATFORM = Path('third_party/thirdPartySrc/platform-lsp')
SOURCE = PLATFORM / 'src/com/intellij/platform/dartlsp'


class MarkerBackportTest(unittest.TestCase):
    def setUp(self):
        scratch = tempfile.TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        self.root = Path(scratch.name)
        shutil.copytree(SCRIPT.parents[4] / PLATFORM, self.root / PLATFORM)

    def patch(self, success):
        result = subprocess.run([sys.executable, str(SCRIPT), '--repo-root', str(self.root)], capture_output=True, text=True)
        self.assertEqual(success, result.returncode == 0, result.stderr)
        if not success:
            self.assertIn('step 24', result.stderr)

    def test_reject_changed_marker_source(self):
        path = self.root / SOURCE / 'impl/features/lineMarkers/LspInheritanceMarkersCache.kt'
        with path.open('a', encoding='utf-8') as f:
            f.write('// unexpected upstream code\n')
        before = path.read_bytes()
        self.patch(False)
        self.assertEqual(before, path.read_bytes())

    def test_reject_changed_wiring(self):
        path = self.root / SOURCE / 'impl/documentSync/LspDocumentSyncManager.kt'
        path.write_text(path.read_text(encoding='utf-8').replace('schedulePull(file)', 'unknown(file)'), encoding='utf-8')
        self.patch(False)

    def test_crlf_reapplication(self):
        path = self.root / SOURCE / 'impl/features/highlightingCommon/LspHighlightingCache.kt'
        crlf = path.read_text(encoding='utf-8').replace('\n', '\r\n').encode()
        path.write_bytes(crlf)
        self.patch(True)
        self.assertEqual(crlf, path.read_bytes())


if __name__ == '__main__':
    unittest.main()
