"""Offline step 24 guards; exercise the actual no-copy patch command in a temporary checkout."""
import hashlib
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

    def test_upstream_sources(self):
        # SHA-256 of the unmodified Kotlin sources at JetBrains/intellij-community e7be2e98.
        hashes = {
            'api/customization/LspInheritanceMarkersCustomizer.kt':
                '1517f6e0a1f67924b52e5cd224f3a4598192df74b7e07e9cf7eb13e16bd7f0d0',
            'impl/features/highlightingCommon/LspPullHighlightingCache.kt':
                '5ec736b943e7883db11315f2206c7a4480353b0a386047cde8a6f5d92c30bf98',
            'impl/features/highlightingCommon/LspPullResult.kt':
                '8bb9e578c8341481a05a0f6724277de5899405f54b693984399fa6163b2be8e2',
            'impl/features/lineMarkers/LspInheritanceLineMarkerProvider.kt':
                'd747f87b28ad95a86aa060c7cd302599d5e003e26924baee5f55205cd5e1b1df',
            'impl/features/lineMarkers/LspInheritanceMarkersCache.kt':
                '8ed3ae3c2d6c0f99b5701cbef2efb38a646383043afd13b8725ded39312e9f33',
            'impl/features/lineMarkers/LspInheritanceMarkersRequests.kt':
                '98cb1e37ec8e4ee49d498b808570ca1d5e810bed111eeae09fbd2f715e51dff1',
        }
        for relative, expected in hashes.items():
            with self.subTest(source=relative):
                source = (self.root / SOURCE / relative).read_text(encoding='utf-8')
                source = source.replace('com.intellij.platform.dartlsp', 'com.intellij.platform.lsp')
                source = source.replace('LspServerManagerImpl', 'LspClientManagerImpl').replace('LspServerImpl', 'LspClientImpl')
                source = source.replace('getServersWithThisFileOpen', 'getClientsWithThisFileOpen')
                source = source.replace('dart.lsp.inheritance.markers.', 'lsp.inheritance.markers.')
                source = source.replace('LspPullHighlightingCache', 'LspHighlightingCache')
                if relative.endswith('/LspInheritanceMarkersCache.kt'):
                    # Both capabilities are member functions in the snapshot, not extensions.
                    anchor = 'import com.intellij.platform.lsp.impl.features.navigation.isGotoImplementationEnabledFor\n'
                    source = source.replace(anchor, anchor + 'import com.intellij.platform.lsp.impl.supportsDocumentSymbol\n'
                                                         'import com.intellij.platform.lsp.impl.supportsTypeHierarchy\n')
                self.assertEqual(expected, hashlib.sha256(source.encode()).hexdigest())

    def test_upstream_registry_lifecycle(self):
        # Check the entire registration and lifecycle block, not the unrelated diagnostics code.
        path = self.root / SOURCE / 'impl/features/highlightingCommon/LspHighlightingCacheRegistry.kt'
        source = path.read_text(encoding='utf-8').split('internal class LspHighlightingCacheRegistry', 1)[1]
        lifecycle = source.split('  /**\n   * The quick fixes', 1)[0]
        lifecycle = lifecycle.replace('LspServerImpl', 'LspClientImpl').replace('lspServer', 'lspClient')
        lifecycle = lifecycle.replace('LspCache>', 'LspHighlightingCache<*>>')
        self.assertEqual('afac20b3b97e6b2683cfdc28c2c415f94d40f96717411cb54eca56b4131785ba',
                         hashlib.sha256(lifecycle.encode()).hexdigest())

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
        path = self.root / SOURCE / 'impl/features/highlightingCommon/LspPullHighlightingCache.kt'
        crlf = path.read_text(encoding='utf-8').replace('\n', '\r\n').encode()
        path.write_bytes(crlf)
        self.patch(True)
        self.assertEqual(crlf, path.read_bytes())


if __name__ == '__main__':
    unittest.main()
