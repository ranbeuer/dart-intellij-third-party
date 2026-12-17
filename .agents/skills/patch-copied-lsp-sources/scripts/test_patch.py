import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[4]
SCRIPT = Path(__file__).with_name('patch.py').resolve().relative_to(ROOT)
PLATFORM = Path('third_party/thirdPartySrc/platform-lsp')
SOURCE = PLATFORM / 'src/com/intellij/platform/dartlsp'
REQUESTS = Path('impl/features/lineMarkers/LspInheritanceMarkersRequests.kt')


class MarkerGuardTest(unittest.TestCase):
    def setUp(self):
        scratch = tempfile.TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        self.root = Path(scratch.name).resolve()
        (self.root / SCRIPT.parent).mkdir(parents=True)
        shutil.copyfile(ROOT / SCRIPT, self.root / SCRIPT)
        shutil.copytree(ROOT / PLATFORM, self.root / PLATFORM)
        self.source = self.root / SOURCE
        self.markers = [self.source / 'api/customization/LspInheritanceMarkersCustomizer.kt',
                        *self.source.glob('impl/features/lineMarkers/*.kt')]

    def run_patch(self, error=None):
        result = subprocess.run([sys.executable, str(SCRIPT)], cwd=self.root, capture_output=True, text=True)
        self.assertEqual(result.returncode, 1 if error else 0, result.stderr)
        expected = f'Applying JetBrains LSP patches and renames in: {self.root}\n'
        self.assertEqual(result.stdout, expected if error else expected + 'Patch applied successfully!\n')
        if error:
            self.assertEqual(result.stderr.splitlines()[-1], f'RuntimeError: {error}')
        else:
            self.assertEqual(result.stderr, '')

    def snapshot(self):
        return {path: path.read_bytes() for path in self.markers if path.exists()}

    def test_current_templates_keep_their_line_endings(self):
        for newline in (b'\n', b'\r\n'):
            with self.subTest(newline=newline):
                for path in self.markers:
                    path.write_bytes(path.read_text(encoding='utf-8').encode('utf-8').replace(b'\n', newline))
                before = self.snapshot()
                self.run_patch()
                self.assertEqual(self.snapshot(), before)
                self.run_patch()
                self.assertEqual(self.snapshot(), before)

    def test_edit_rejected_before_reconstructing_missing_customizer(self):
        self.markers[0].unlink()
        requests = self.source / REQUESTS
        requests.write_bytes(requests.read_bytes() + b'// local edit\r\n')
        before = self.snapshot()
        self.run_patch(f'IJPL-255205: unexpected contents in {REQUESTS.as_posix()}; review step #19 before refreshing')
        self.assertEqual(self.snapshot(), before)


if __name__ == '__main__':
    unittest.main()
