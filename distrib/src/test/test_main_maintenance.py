# SPDX-License-Identifier: EPL-2.0
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import types
import unittest
from unittest.mock import patch


SOURCE = (Path(__file__).resolve().parents[1] / 'main/resources/filemove/main_maintenance.py')
spec = importlib.util.spec_from_file_location('deployment_main_maintenance', SOURCE)
gate = importlib.util.module_from_spec(spec)
spec.loader.exec_module(gate)
broker_spec = importlib.util.spec_from_file_location('deployment_filemove', SOURCE.with_name('broker.py'))
broker = importlib.util.module_from_spec(broker_spec)
broker_spec.loader.exec_module(broker)


@unittest.skipUnless(os.geteuid() == 0, 'requires Root-owned maintainer state')
class MainMaintenanceTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory(dir='/var/lib')
        self.addCleanup(directory.cleanup)
        base = Path(directory.name)
        store = base / 'state'
        system = base / 'system'
        generator = base / 'generators'
        self.early = base / 'early'
        assertion = self.early / (gate.UNIT + '.d') / gate.GENERATED_ASSERTION.name
        for path in (system, self.early):
            path.mkdir()
        values = dict(STORE=store, RECEIPT=store / 'transition.json', SWITCH=store / 'assertion.json',
                      ARCHIVE_PUBLICATION=base / '.dpa.properties.publication',
                      SYSTEM=system, MASK=system / gate.UNIT, GENERATOR_DIRECTORY=generator,
                      GENERATOR=generator / 'transition', GENERATED_MASK=self.early / gate.UNIT,
                      GENERATED_ASSERTION=assertion)
        self.fake_root = '149:499:' + 'a' * 64
        patcher = patch.multiple(gate, **values)
        patcher.start()
        self.addCleanup(patcher.stop)
        for name, value in (
            ('identity', self.fake_root),
            ('main_state', 'loaded'),
        ):
            patcher = patch.object(gate, name, return_value=value)
            patcher.start()
            self.addCleanup(patcher.stop)

    def reload(self):
        shutil.rmtree(self.early)
        self.early.mkdir()
        if gate.GENERATOR.exists():
            subprocess.run(['/bin/sh', str(gate.GENERATOR), str(self.early), str(self.early), str(self.early)], check=True)

    def manager(self, *args):
        if args == ('daemon-reload',):
            self.reload()
            return ''
        self.assertEqual(('show', '--all', '--property=DropInPaths,NeedDaemonReload', gate.UNIT), args)
        return f'DropInPaths={gate.GENERATED_ASSERTION}\nNeedDaemonReload=no\n'

    def busctl(self, *args, **kwargs):
        return types.SimpleNamespace(stdout=json.dumps({'type': 'a(sbbsi)',
            'data': [['AssertPathExists', False, True, '/', 0]]}).encode())

    def legacy(self):
        gate.GENERATOR_DIRECTORY.mkdir()
        anchor = gate.GENERATOR_DIRECTORY / ('.kura-deployment-' + 'b' * 32)
        content = gate.generator_content(anchor.name)
        anchor.write_bytes(content)
        anchor.chmod(0o755)
        inode = anchor.stat()
        original = dict(schema=2, root=self.fake_root, action='replace', anchor=anchor.name,
                        device=inode.st_dev, inode=inode.st_ino, sha256=hashlib.sha256(content).hexdigest())
        os.link(anchor, gate.GENERATOR)
        self.reload()
        with gate.locked_store():
            gate.persist(gate.RECEIPT, original)
        return original

    def test_fresh_transition_consumes_only_its_own_assertion(self):
        real_run = subprocess.run
        with patch.object(gate, 'systemctl', side_effect=self.manager), patch.object(gate.subprocess, 'run',
                side_effect=lambda args, **kwargs: self.busctl() if args[0] == '/usr/bin/busctl' else real_run(args, **kwargs)):
            gate.begin('replace')
            row = gate.read_state()
            self.assertEqual(3, row['schema'])
            self.assertEqual(gate.ASSERTION, gate.GENERATED_ASSERTION.read_bytes())
            self.assertTrue(gate.original_generator(gate.GENERATOR, row))
            gate.release({'remove'})
            self.assertTrue(gate.GENERATED_ASSERTION.exists())
            gate.release({'replace'})
            self.assertFalse(gate.GENERATOR.exists())
            self.assertFalse(gate.GENERATED_ASSERTION.exists())

    def test_pending_archive_publication_refuses_before_creating_transition(self):
        marker = gate.ARCHIVE_PUBLICATION
        marker.write_bytes(b'phase=returned\n')
        original = marker.lstat()
        for action in ('remove', 'replace', 'deconfigure'):
            with self.subTest(action=action):
                with self.assertRaisesRegex(gate.Refused, 'original deployment package publication'):
                    gate.begin(action)
                self.assertFalse(gate.STORE.exists())
                self.assertFalse(gate.GENERATOR.exists())
                self.assertEqual(original.st_ino, marker.lstat().st_ino)
                self.assertEqual(b'phase=returned\n', marker.read_bytes())
        marker.unlink()
        marker.symlink_to('missing-original')
        with self.assertRaisesRegex(gate.Refused, 'original deployment package publication'):
            gate.check_archive_publication()

    def test_deconfigure_keeps_the_original_main_assertion_during_replacement(self):
        real_run = subprocess.run
        with patch.object(gate, 'systemctl', side_effect=self.manager), patch.object(
                gate.subprocess, 'run', side_effect=lambda args, **kwargs: self.busctl()
                if args[0] == '/usr/bin/busctl' else real_run(args, **kwargs)):
            gate.begin('deconfigure')
            original = gate.RECEIPT.read_bytes()
            inode = gate.GENERATOR.stat().st_ino
            gate.ARCHIVE_PUBLICATION.write_text('phase=returned\n')
            with self.assertRaisesRegex(gate.Refused, 'original deployment package publication'):
                gate.begin('replace')
            gate.ARCHIVE_PUBLICATION.unlink()
            gate.begin('replace')
            self.assertEqual(original, gate.RECEIPT.read_bytes())
            self.assertEqual(inode, gate.GENERATOR.stat().st_ino)
            self.assertEqual(gate.ASSERTION, gate.GENERATED_ASSERTION.read_bytes())
            gate.release({'replace', 'deconfigure'})
            self.assertFalse(gate.RECEIPT.exists())
            self.assertFalse(gate.GENERATED_ASSERTION.exists())

    def test_remove_main_assertion_never_admits_replacement(self):
        real_run = subprocess.run
        with patch.object(gate, 'systemctl', side_effect=self.manager), patch.object(
                gate.subprocess, 'run', side_effect=lambda args, **kwargs: self.busctl()
                if args[0] == '/usr/bin/busctl' else real_run(args, **kwargs)):
            gate.begin('remove')
            original = gate.RECEIPT.read_bytes()
            with self.assertRaisesRegex(gate.Refused, 'different original Deployment Main transition'):
                gate.begin('replace')
            self.assertEqual(original, gate.RECEIPT.read_bytes())

    def test_replace_fences_main_before_the_vendor_unit_exists(self):
        parent = gate.STORE.parent / 'new-install'
        store = parent / 'state'
        with patch.multiple(gate, STORE=store, RECEIPT=store / 'transition.json',
                            SWITCH=store / 'assertion.json'), patch.object(
                                gate, 'main_state', return_value='not-found') as main:
            gate.begin('remove')
            self.assertFalse(parent.exists())
            real_run = subprocess.run
            with patch.object(gate, 'systemctl', side_effect=self.manager), patch.object(
                    gate.subprocess, 'run',
                    side_effect=lambda args, **kwargs: self.busctl()
                    if args[0] == '/usr/bin/busctl' else real_run(args, **kwargs)):
                gate.begin('replace')
                self.assertEqual(0o755, parent.stat().st_mode & 0o777)
                original = gate.read_state()
                self.assertEqual(gate.ASSERTION, gate.GENERATED_ASSERTION.read_bytes())
                main.return_value = 'loaded'
                gate.begin('replace')
                self.assertEqual(original, gate.read_state())
                gate.release({'replace'})
                self.assertFalse(gate.RECEIPT.exists())
                self.assertFalse(gate.GENERATED_ASSERTION.exists())

    def test_migration_interruption_keeps_original_and_reloads_same_switch(self):
        original = self.legacy()
        before = gate.RECEIPT.read_bytes()
        # Interrupt after publication of the new active generator, before PID 1
        # has reloaded. The old effective mask still exists at this point.
        with patch.object(gate, 'systemctl', side_effect=InterruptedError('reload')):
            with self.assertRaises(InterruptedError):
                gate.begin('replace')
        handoff = gate.read_switch(original)
        inode = gate.GENERATOR.stat().st_ino
        self.assertTrue(gate.GENERATED_MASK.is_symlink())
        self.assertTrue(gate.original_generator(gate.GENERATOR, handoff))
        self.assertTrue(gate.original_generator(gate.GENERATOR_DIRECTORY / original['anchor'], original))
        real_run = subprocess.run
        with patch.object(gate, 'systemctl', side_effect=self.manager), patch.object(gate.subprocess, 'run',
                side_effect=lambda args, **kwargs: self.busctl() if args[0] == '/usr/bin/busctl' else real_run(args, **kwargs)):
            gate.begin('replace')
            self.assertFalse(gate.GENERATED_MASK.is_symlink())
            self.assertEqual(before, gate.RECEIPT.read_bytes())
            self.assertEqual(inode, gate.GENERATOR.stat().st_ino)
            self.assertEqual(handoff, gate.read_switch(original))
            gate.release({'replace'})
            self.assertFalse(gate.RECEIPT.exists())
            self.assertFalse(gate.SWITCH.exists())

    def test_switch_rejects_a_foreign_generator_before_changing_original(self):
        original = self.legacy()
        gate.GENERATOR.unlink()
        gate.GENERATOR.write_bytes(gate.generator_content(original['anchor']))
        inode = gate.GENERATOR.stat().st_ino
        with self.assertRaisesRegex(gate.Refused, 'independent Main generator'):
            gate.begin('replace')
        self.assertEqual(inode, gate.GENERATOR.stat().st_ino)
        self.assertEqual(original, gate.read_state())
        self.assertFalse(gate.SWITCH.exists())

    def test_loaded_dropin_without_effective_assertion_is_rejected(self):
        gate.GENERATED_ASSERTION.parent.mkdir()
        gate.GENERATED_ASSERTION.write_bytes(gate.ASSERTION)
        value = types.SimpleNamespace(stdout=b'{"type":"a(sbbsi)","data":[]}')
        with patch.object(gate, 'systemctl', side_effect=self.manager), patch.object(gate.subprocess, 'run', return_value=value):
            with self.assertRaisesRegex(gate.Refused, 'effective Main assertion'):
                gate.check_assertion()


@unittest.skipUnless(os.geteuid() == 0, 'requires Root-owned maintainer state')
class FileMovePackageMaintenanceTest(unittest.TestCase):
    def test_upgrade_preserves_deconfigure_and_refuses_remove(self):
        with tempfile.TemporaryDirectory(dir='/var/lib') as directory:
            journal = Path(directory)
            (journal / broker.LOCK).touch(mode=0o600)
            fence = journal / broker.FENCE
            with patch.multiple(broker, JOURNAL=journal, MANAGER=journal / 'no-manager'), patch.object(
                    broker, 'root_identity', return_value='original-root') as identity:
                broker.begin_maintenance('deconfigure')
                original = fence.read_bytes()
                inode = fence.stat().st_ino
                identity.return_value = 'different-root'
                with self.assertRaisesRegex(broker.Refused, 'FileMove maintenance pairing differs'):
                    broker.begin_maintenance('upgrade')
                identity.return_value = 'original-root'
                broker.begin_maintenance('upgrade')
                self.assertEqual(original, fence.read_bytes())
                self.assertEqual(inode, fence.stat().st_ino)
                broker.finish_maintenance()
                self.assertFalse(fence.exists())
                broker.begin_maintenance('remove')
                original = fence.read_bytes()
                with self.assertRaisesRegex(broker.Refused, 'different original FileMove package action'):
                    broker.begin_maintenance('upgrade')
                self.assertEqual(original, fence.read_bytes())


if __name__ == '__main__':
    unittest.main()
