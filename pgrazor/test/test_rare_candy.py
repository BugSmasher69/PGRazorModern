"""Device-free tests for the Rare Candy farm feature: file structure, integration wiring,
and the data model/parser exercised on the JVM with Android's org.json implementation.
"""
import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest

from test_control_java import java_tools

ROOT = Path(__file__).resolve().parents[1]


class RareCandyStructureTests(unittest.TestCase):
    """Verify the new files exist and Control.java / SettingsPanel.java wire them in."""

    def test_new_files_exist(self):
        expected = [
            'src/dev/pgrazor/RareCandy.java',
            'src/dev/pgrazor/RareCandyData.java',
            'src/dev/pgrazor/RareCandyClient.java',
            'src/dev/pgrazor/RareCandyDialog.java',
            'src/dev/pgrazor/RareCandyPreferences.java',
            'test/RareCandyDataTest.java',
        ]
        for name in expected:
            path = ROOT / name
            self.assertTrue(path.exists(), f'Missing file: {name}')

    def test_control_reads_rare_candy_preferences(self):
        control = (ROOT / 'src/dev/pgrazor/Control.java').read_text(encoding='utf-8')
        self.assertIn('RareCandy.read(new Properties())', control,
            'Control must warm up RareCandy preferences on first load')
        self.assertIn('RareCandy.read(p)', control,
            'Control must read RareCandy preferences from settings')

    def test_control_writes_rare_candy_preferences(self):
        control = (ROOT / 'src/dev/pgrazor/Control.java').read_text(encoding='utf-8')
        self.assertIn('RareCandy.write(p)', control,
            'Control must persist RareCandy preferences')

    def test_settings_panel_has_rare_candy_row(self):
        panel = (ROOT / 'src/dev/pgrazor/SettingsPanel.java').read_text(encoding='utf-8')
        self.assertIn('RareCandyDialog.show(activity)', panel,
            'SettingsPanel must launch RareCandyDialog from the Automation page')
        self.assertIn('"Rare Candy"', panel,
            'SettingsPanel must label the Rare Candy row')

    def test_rare_candy_in_automation_section(self):
        """The Rare Candy row must be in the buildAutomationPage method, not elsewhere."""
        panel = (ROOT / 'src/dev/pgrazor/SettingsPanel.java').read_text(encoding='utf-8')
        lines = panel.splitlines()
        # Find the buildAutomationPage method and check Rare Candy is between it and the next method
        start = None
        for i, line in enumerate(lines):
            if 'private void buildAutomationPage' in line:
                start = i
                break
        self.assertIsNotNone(start, 'buildAutomationPage not found')
        # Find the end of the method (next private void build*)
        end = None
        for i in range(start + 1, len(lines)):
            if lines[i].strip().startswith('private void build'):
                end = i
                break
        self.assertIsNotNone(end, 'Could not find end of buildAutomationPage')
        method_body = '\n'.join(lines[start:end])
        self.assertIn('RareCandyDialog', method_body,
            'Rare Candy row is not inside buildAutomationPage()')

    def test_preferences_file_has_required_api(self):
        prefs = (ROOT / 'src/dev/pgrazor/RareCandyPreferences.java').read_text(encoding='utf-8')
        for method in ['enabled()', 'setEnabled(boolean', 'read(Properties', 'write(Properties']:
            self.assertIn(method, prefs, f'RareCandyPreferences missing: {method}')

    def test_facade_has_required_api(self):
        facade = (ROOT / 'src/dev/pgrazor/RareCandy.java').read_text(encoding='utf-8')
        for method in ['read(Properties', 'write(Properties', 'enabled()', 'setEnabled(boolean', 'saveSettings']:
            self.assertIn(method, facade, f'RareCandy facade missing: {method}')

    def test_client_uses_https(self):
        client = (ROOT / 'src/dev/pgrazor/RareCandyClient.java').read_text(encoding='utf-8')
        self.assertIn('https://nycpokemap.com', client, 'Client must use HTTPS')
        self.assertIn('quests.php', client, 'Client must target quests.php endpoint')
        self.assertIn('2,0,1301', client, 'Client must filter for Rare Candy (item 1301)')

    def test_data_model_has_distance(self):
        data = (ROOT / 'src/dev/pgrazor/RareCandyData.java').read_text(encoding='utf-8')
        self.assertIn('distanceKm', data, 'Data model must have distanceKm()')
        self.assertIn('formatDistance', data, 'Data model must have formatDistance()')
        self.assertIn('MAX_ENTRIES', data, 'Data model must cap entries')


class RareCandyJavaParserTests(unittest.TestCase):
    """Compile and run the Java data model test on the JVM with Android's org.json."""

    def test_rare_candy_data_parser(self):
        sdk = Path(os.environ.get('ANDROID_HOME',
            str(Path(os.environ.get('LOCALAPPDATA', str(Path.home()))) / 'Android/Sdk')))
        candidates = sorted((sdk / 'sources').glob('android-*/org/json'), reverse=True)
        if not candidates:
            self.skipTest('Install Android SDK sources to run the Android JSON parser on the JVM')
        compiler, runtime = java_tools()
        with tempfile.TemporaryDirectory(prefix='pgrazor-rarecandy-test-') as directory:
            work = Path(directory)
            sources = []
            # Copy Android's org.json sources, stripping Android-specific annotations
            for original in candidates[0].glob('*.java'):
                text = original.read_text(encoding='utf-8')
                text = re.sub(r'^import (?:static )?(?:android\.|libcore\.).*;\s*$', '', text, flags=re.M)
                text = re.sub(r'@(?:UnsupportedAppUsage|SystemApi|NonNull|Nullable)(?:\([^)]*\))?\s*', '', text)
                target = work / original.name
                target.write_text(text, encoding='utf-8')
                sources.append(target)
            # Include the data model and the CooldownState dependency (for distance())
            sources += [
                ROOT / 'src/dev/pgrazor/CooldownState.java',
                ROOT / 'src/dev/pgrazor/RareCandyData.java',
                ROOT / 'test/RareCandyDataTest.java',
            ]
            result = subprocess.run(
                [str(compiler), '-encoding', 'UTF-8', '-d', str(work), *map(str, sources)],
                capture_output=True, text=True, timeout=30)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            result = subprocess.run(
                [str(runtime), '-cp', str(work), 'RareCandyDataTest'],
                capture_output=True, text=True, timeout=30)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertIn('PASS: RareCandyData', result.stdout)
