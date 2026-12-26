"""Device-free checks for the battery frame-rate producer and native protocol."""
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]


class BatteryFpsTests(unittest.TestCase):
    def test_native_frame_rate_protocol(self):
        compiler = shutil.which('g++')
        if not compiler:
            self.skipTest('g++ is required for the native battery protocol')
        with tempfile.TemporaryDirectory(prefix='pgrazor-battery-fps-') as directory:
            binary = Path(directory) / 'battery_config_test'
            compiled = subprocess.run([
                compiler, '-std=c++17', '-Wall', '-Wextra',
                str(ROOT / 'native/battery_config_test.cpp'), '-o', str(binary)],
                capture_output=True, text=True, timeout=45)
            self.assertEqual(compiled.returncode, 0, compiled.stdout + compiled.stderr)
            tested = subprocess.run([str(binary)], capture_output=True, text=True, timeout=15)
            self.assertEqual(tested.returncode, 0, tested.stdout + tested.stderr)
            self.assertIn('00/20/45/60 FPS', tested.stdout)

    def test_settings_and_backup_share_all_frame_rate_choices(self):
        control = (ROOT / 'src/dev/pgrazor/Control.java').read_text(encoding='utf-8')
        panel = (ROOT / 'src/dev/pgrazor/SettingsPanel.java').read_text(encoding='utf-8')
        backup = (ROOT / 'src/dev/pgrazor/SettingsBackupRules.java').read_text(encoding='utf-8')
        search = (ROOT / 'src/dev/pgrazor/SettingsSearch.java').read_text(encoding='utf-8')
        self.assertIn('BATTERY_FPS_TARGETS={0,20,45,60}', control)
        self.assertIn('Control.cycleBatteryFpsTarget()', panel)
        self.assertIn('n==0||n==20||n==45||n==60', backup)
        self.assertIn('"0".equals(savedFps)||"20".equals(savedFps)||"45".equals(savedFps)||"60".equals(savedFps)', control)
        self.assertIn('put(DESCRIPTIONS, "Frame rate"', search)
        self.assertIn('put(SYNONYMS, "Frame rate"', search)


if __name__ == '__main__':
    unittest.main()
