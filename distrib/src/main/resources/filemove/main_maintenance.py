#!/usr/bin/python3
# SPDX-License-Identifier: EPL-2.0

import contextlib
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import sys
import tempfile
import uuid


UNIT = 'kura.service'
SYSTEM = Path('/run/systemd/system')
STORE = Path('/opt/eclipse/kura-deployment-main-gate')
RECEIPT = STORE / 'transition.json'
SWITCH = STORE / 'assertion.json'
ARCHIVE_PUBLICATION = Path('/opt/eclipse/kura/packages/.dpa.properties.publication')
MASK = SYSTEM / UNIT
GENERATOR_DIRECTORY = Path('/etc/systemd/system-generators')
GENERATOR = GENERATOR_DIRECTORY / 'kura-deployment-main-transition'
GENERATED_MASK = Path('/run/systemd/generator.early') / UNIT
GENERATED_ASSERTION = GENERATED_MASK.with_name(UNIT + '.d') / '90-kura-deployment-maintenance.conf'
ASSERTION = b'[Unit]\nAssertPathExists=!/\n'
ROOT_ACTIONS = {'replace', 'remove', 'deconfigure'}
PROPERTIES = {'LoadState', 'ActiveState', 'MainPID', 'ControlPID', 'Job'}
OPEN_DIR = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW


class Refused(Exception):
    pass


def require(condition, message):
    if not condition:
        raise Refused(message)


def sync(path):
    fd = os.open(path, OPEN_DIR)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def root_directory(path):
    for entry in (*reversed(path.parents), path):
        inode = entry.lstat()
        require(stat.S_ISDIR(inode.st_mode) and inode.st_uid == 0 and not inode.st_mode & 0o022,
                'untrusted Deployment maintenance directory')


def systemctl(*args):
    return subprocess.run(('/usr/bin/systemctl', '--system', '--no-ask-password', *args),
                          check=True, capture_output=True, timeout=10,
                          env={'PATH': '/usr/bin:/bin', 'LC_ALL': 'C'}).stdout.decode('ascii')


def main_state():
    result = systemctl('show', '--all', '--property=' + ','.join(sorted(PROPERTIES)), UNIT)
    rows = dict(line.split('=', 1) for line in result.splitlines())
    require(rows.keys() == PROPERTIES, 'cannot establish the installed Main state')
    require(rows['ActiveState'] in ('inactive', 'failed') and rows['MainPID'] == rows['ControlPID'] == '0'
            and not rows['Job'], 'the installed Main must be inactive before changing Deployment code')
    return rows['LoadState']


def check_archive_publication():
    # An unpublished registry replacement depends on the installed Deployment
    # bundle to settle it at Main startup. Retain the original files on refusal.
    try:
        ARCHIVE_PUBLICATION.lstat()
    except FileNotFoundError:
        return
    raise Refused('Finish the original deployment package publication before changing Deployment')


def identity():
    root = Path('/').stat()
    machine = Path('/etc/machine-id')
    root_directory(machine.parent)
    with os.fdopen(os.open(machine, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), 'rb') as stream:
        metadata = os.fstat(stream.fileno())
        require(stat.S_ISREG(metadata.st_mode) and metadata.st_uid == 0 and not metadata.st_mode & 0o022,
                'untrusted local machine identity')
        material = stream.read(128)
        require(re.fullmatch(rb'[0-9a-f]{32}\n?', material), 'invalid local machine identity')
    return f'{root.st_dev}:{root.st_ino}:{hashlib.sha256(material).hexdigest()}'


def current_boot():
    value = Path('/proc/sys/kernel/random/boot_id').read_text().strip()
    require(str(uuid.UUID(value)) == value, 'invalid kernel boot identity')
    return value


@contextlib.contextmanager
def locked_store():
    root_directory(STORE.parent)
    try:
        STORE.mkdir(mode=0o700)
    except FileExistsError:
        pass
    root_directory(STORE)
    require(stat.S_IMODE(STORE.stat().st_mode) == 0o700, 'unsafe Deployment maintenance directory permissions')
    sync(STORE.parent)
    fd = os.open(STORE / '.lock', os.O_CREAT | os.O_NOFOLLOW | os.O_RDWR | os.O_NONBLOCK, 0o600)
    try:
        inode = os.fstat(fd)
        require(stat.S_ISREG(inode.st_mode) and inode.st_uid == 0 and stat.S_IMODE(inode.st_mode) == 0o600
                and inode.st_nlink == 1, 'untrusted Deployment package lock')
        fcntl.flock(fd, fcntl.LOCK_EX)
        yield
    finally:
        os.close(fd)


def read_record(path):
    try:
        fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    except FileNotFoundError:
        return None
    with os.fdopen(fd, 'rb') as stream:
        inode = os.fstat(stream.fileno())
        require(stat.S_ISREG(inode.st_mode) and inode.st_uid == 0 and stat.S_IMODE(inode.st_mode) == 0o600
                and inode.st_nlink == 1, 'untrusted Deployment Main transition record')
        raw = stream.read(4097)
    require(len(raw) <= 4096, 'oversized Deployment Main transition record')
    row = json.loads(raw)
    require(isinstance(row, dict), 'invalid Deployment Main transition record')
    return row


def read_state():
    row = read_record(RECEIPT)
    if row is None:
        return None
    require(isinstance(row, dict) and row.get('root') == identity() and row.get('action') in ROOT_ACTIONS
            and re.fullmatch(r'\.kura-deployment-[0-9a-f]{32}', row.get('anchor', ''))
            and type(row.get('device')) is int and type(row.get('inode')) is int,
            'Deployment Main transition does not match its original Root')
    if row.get('schema') == 1:
        require(row.keys() == {'schema', 'root', 'boot', 'action', 'anchor', 'device', 'inode'}
                and row['boot'] == current_boot(), 'legacy Deployment Main transition requires its original boot')
    else:
        require(row.get('schema') in (2, 3) and type(row['schema']) is int and row.keys() ==
                {'schema', 'root', 'action', 'anchor', 'device', 'inode', 'sha256'}
                and re.fullmatch(r'[0-9a-f]{64}', row['sha256']), 'invalid Deployment Main generator binding')
    return row


def persist(destination, row):
    temporary = STORE / ('.pending-' + uuid.uuid4().hex)
    try:
        fd = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
        with os.fdopen(fd, 'w') as output:
            os.fchmod(output.fileno(), 0o600)
            json.dump(row, output, sort_keys=True)
            output.write('\n')
            output.flush()
            os.fsync(output.fileno())
        require(not os.path.lexists(destination), 'original Deployment transition already exists')
        os.replace(temporary, destination)
        sync(STORE)
    finally:
        temporary.unlink(missing_ok=True)


def owned_symlink(path, row):
    try:
        inode = path.lstat()
    except FileNotFoundError:
        return False
    return (stat.S_ISLNK(inode.st_mode) and inode.st_uid == 0 and os.readlink(path) == '/dev/null'
            and (inode.st_dev, inode.st_ino) == (row['device'], row['inode']))


def generator_content(anchor, schema=2):
    # This is deliberately independent of /opt and of the installed package at boot.
    header = f'#!/bin/sh\n# Deployment Main transition {anchor}\n[ "$#" -eq 3 ] || exit 1\n'
    if schema == 2:
        return (header + 'exec /usr/bin/ln -s -- /dev/null "$2/kura.service"\n').encode('ascii')
    # This assertion prevents every start without obscuring the administrator's
    # enablement or mask. Do not depend on a marker on a late-mounted volume.
    directory = f'"$2/{UNIT}.d"'
    destination = f'{directory}/{GENERATED_ASSERTION.name}'
    return (header + f'umask 022\n/usr/bin/mkdir -p -- {directory} || exit 1\n'
            f"set -C\nprintf '%s' '{ASSERTION.decode('ascii')}' > {destination}\n").encode('ascii')


def original_generator(path, row):
    try:
        fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    except FileNotFoundError:
        return False
    with os.fdopen(fd, 'rb') as stream:
        inode = os.fstat(stream.fileno())
        content = generator_content(row['anchor'], row['schema'])
        return (stat.S_ISREG(inode.st_mode) and inode.st_uid == inode.st_gid == 0
                and stat.S_IMODE(inode.st_mode) == 0o755 and 1 <= inode.st_nlink <= 2
                and (inode.st_dev, inode.st_ino) == (row['device'], row['inode'])
                and stream.read(512) == content and hashlib.sha256(content).hexdigest() == row['sha256'])


def write_assertion_generator(anchor, action):
    content = generator_content(anchor.name, 3)
    with tempfile.TemporaryDirectory(prefix='.kura-assertion-', dir=GENERATOR_DIRECTORY) as directory:
        staged = Path(directory) / 'generator'
        with staged.open('xb') as stream:
            os.fchmod(stream.fileno(), 0o755)
            stream.write(content)
            stream.flush()
            os.fsync(stream.fileno())
        require(not os.path.lexists(anchor), 'original Deployment Main assertion already exists')
        os.rename(staged, anchor)
        sync(GENERATOR_DIRECTORY)
    inode = anchor.lstat()
    return dict(schema=3, root=identity(), action=action, anchor=anchor.name, device=inode.st_dev,
                inode=inode.st_ino, sha256=hashlib.sha256(content).hexdigest())


def create_generator_intent(action):
    root_directory(GENERATOR_DIRECTORY.parent)
    GENERATOR_DIRECTORY.mkdir(mode=0o755, exist_ok=True)
    root_directory(GENERATOR_DIRECTORY)
    sync(GENERATOR_DIRECTORY.parent)
    require(not any(os.path.lexists(path) for path in (GENERATOR, GENERATED_MASK, GENERATED_ASSERTION, SWITCH)),
            'preserve the independent Main generator or early unit')
    anchor = GENERATOR_DIRECTORY / ('.kura-deployment-' + uuid.uuid4().hex)
    row = write_assertion_generator(anchor, action)
    persist(RECEIPT, row)
    return row


def check_assertion():
    root_directory(GENERATED_ASSERTION.parent)
    fd = os.open(GENERATED_ASSERTION, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, 'rb') as stream:
        inode = os.fstat(stream.fileno())
        require(stat.S_ISREG(inode.st_mode) and inode.st_uid == inode.st_gid == 0
                and inode.st_nlink == 1 and stat.S_IMODE(inode.st_mode) == 0o644
                and stream.read(len(ASSERTION) + 1) == ASSERTION,
                'the deployed Main generator did not produce the expected assertion')
    require(not os.path.lexists(GENERATED_MASK), 'preserve the independent Main early mask')
    if main_state() == 'loaded':
        load = systemctl('show', '--all', '--property=DropInPaths,NeedDaemonReload', UNIT)
        fields = dict(line.split('=', 1) for line in load.splitlines())
        require(str(GENERATED_ASSERTION) in fields.get('DropInPaths', '').split()
                and fields.get('NeedDaemonReload') == 'no', 'the Deployment Main assertion is not loaded')
        result = subprocess.run(('/usr/bin/busctl', '--system', '--json=short', 'get-property',
                                 'org.freedesktop.systemd1', '/org/freedesktop/systemd1/unit/kura_2eservice',
                                 'org.freedesktop.systemd1.Unit', 'Asserts'),
                                check=True, capture_output=True, timeout=10,
                                env={'PATH': '/usr/bin:/bin', 'LC_ALL': 'C'})
        value = json.loads(result.stdout)
        require(value.get('type') == 'a(sbbsi)' and any(
            item[:4] == ['AssertPathExists', False, True, '/'] for item in value['data']),
            'the effective Main assertion was replaced')


def read_switch(row):
    replacement = read_record(SWITCH)
    if replacement is not None:
        require(row['schema'] == 2 and isinstance(replacement, dict) and replacement.keys() ==
                {'schema', 'root', 'action', 'anchor', 'device', 'inode', 'sha256', 'original'},
                'invalid Deployment Main assertion handoff')
        require(type(replacement['schema']) is int and replacement['schema'] == 3
                and replacement['root'] == row['root']
                and replacement['action'] == row['action'] and replacement['original'] == row
                and replacement['anchor'] == row['anchor'] + '-assert'
                and type(replacement['device']) is int and type(replacement['inode']) is int
                and re.fullmatch(r'[0-9a-f]{64}', replacement['sha256']),
                'Deployment Main assertion belongs to a different original transition')
    return replacement


def assertion_handoff(row):
    original = GENERATOR_DIRECTORY / row['anchor']
    require(original_generator(original, row), 'the original Deployment Main generator anchor differs')
    replacement = read_switch(row)
    anchor = original.with_name(original.name + '-assert')
    if replacement is None:
        require(not os.path.lexists(GENERATOR) or original_generator(GENERATOR, row),
                'preserve the independent Main generator')
        # This name is reserved by the original random anchor. An interruption
        # before the handoff record was stored can retain the unpublished file.
        if os.path.lexists(anchor):
            info = anchor.lstat()
            candidate = dict(schema=3, root=row['root'], action=row['action'], anchor=anchor.name,
                             device=info.st_dev, inode=info.st_ino,
                             sha256=hashlib.sha256(generator_content(anchor.name, 3)).hexdigest())
            require(original_generator(anchor, candidate) and info.st_nlink == 1,
                    'different unpublished Deployment Main assertion')
        else:
            candidate = write_assertion_generator(anchor, row['action'])
        replacement = dict(candidate, original=row)
        persist(SWITCH, replacement)
    return replacement


def activate_generator(row):
    root_directory(GENERATOR_DIRECTORY)
    target = assertion_handoff(row) if row['schema'] == 2 else row
    anchor = GENERATOR_DIRECTORY / target['anchor']
    require(original_generator(anchor, target), 'the original Deployment Main assertion anchor differs')
    if not original_generator(GENERATOR, target):
        if not os.path.lexists(GENERATOR):
            os.link(anchor, GENERATOR, follow_symlinks=False)
        else:
            require(row['schema'] == 2 and original_generator(GENERATOR, row),
                    'preserve the independent Main generator')
            staged = anchor.with_name(anchor.name + '.pending')
            if not os.path.lexists(staged):
                os.link(anchor, staged, follow_symlinks=False)
            require(original_generator(staged, target), 'different staged Deployment Main assertion')
            os.replace(staged, GENERATOR)
        sync(GENERATOR_DIRECTORY)
    require(original_generator(GENERATOR, target), 'preserve the independent Main generator')
    systemctl('daemon-reload')
    check_assertion()


def activate_legacy(row):
    anchor = SYSTEM / row['anchor']
    require(owned_symlink(anchor, row), 'the original Deployment Main mask anchor differs')
    if not os.path.lexists(MASK):
        os.link(anchor, MASK, follow_symlinks=False)
        sync(SYSTEM)
    require(owned_symlink(MASK, row), 'preserve the independent runtime Main unit path')
    systemctl('daemon-reload')
    require(main_state() == 'masked', 'the installed Main legacy mask is not effective for this layout')


def begin(action):
    require(action in ROOT_ACTIONS, 'invalid Deployment maintenance action')
    check_archive_publication()
    if not SYSTEM.is_dir():
        return
    initial = main_state()
    if initial == 'not-found' and not os.path.lexists(RECEIPT):
        if action != 'replace':
            return
        # Core can be unpacked without a vendor unit. Arm the generator before
        # Core publishes that unit so it is fenced when it first becomes loadable.
        parent = STORE.parent
        root_directory(parent.parent)
        previous_umask = os.umask(0o022)
        try:
            parent.mkdir(mode=0o755, exist_ok=True)
        finally:
            os.umask(previous_umask)
    root_directory(SYSTEM)
    with locked_store():
        row = read_state()
        main_state()
        check_archive_publication()
        if row is None:
            row = create_generator_intent(action)
        else:
            require(row['action'] == action or (row['action'], action) in (
                ('replace', 'remove'), ('deconfigure', 'replace')),
                    'a different original Deployment Main transition is pending')
        if row['schema'] == 1:
            activate_legacy(row)
        else:
            activate_generator(row)


def release(expected):
    if not os.path.lexists(RECEIPT):
        return
    require(SYSTEM.is_dir(), 'cannot release the original Deployment Main gate without systemd')
    root_directory(SYSTEM)
    with locked_store():
        row = read_state()
        if row is None or row['action'] not in expected:
            return
        if row['schema'] == 1:
            directory, entry, owned = SYSTEM, MASK, owned_symlink
        else:
            directory, entry, owned = GENERATOR_DIRECTORY, GENERATOR, original_generator
            root_directory(directory)
        switched = read_switch(row)
        bindings = [row] if switched is None else [row, switched]
        anchors = [(directory / item['anchor'], item) for item in bindings]
        if switched is not None:
            anchors.append((directory / (switched['anchor'] + '.pending'), switched))
        for anchor, item in anchors:
            if os.path.lexists(anchor):
                require(owned(anchor, item), 'the original Deployment Main gate anchor differs')
        ours = any(owned(entry, item) for item in bindings)
        if row['schema'] in (2, 3) and os.path.lexists(entry):
            require(ours, 'the original Deployment Main generator differs; preserve the transition')
        if ours:
            entry.unlink()
            sync(directory)
        # A separate administrator mask, generator or linked unit is never removed.
        systemctl('daemon-reload')
        for anchor, _ in anchors:
            anchor.unlink(missing_ok=True)
        sync(directory)
        if switched is not None:
            SWITCH.unlink()
            sync(STORE)
        RECEIPT.unlink()
        sync(STORE)


if __name__ == '__main__':
    try:
        require(os.geteuid() == 0, 'Deployment package Main maintenance requires local Root')
        command, *arguments = sys.argv[1:]
        if command == 'check' and not arguments:
            check_archive_publication()
            if SYSTEM.is_dir():
                main_state()
        elif command == 'check-archive-publication' and not arguments:
            check_archive_publication()
        elif command == 'begin' and len(arguments) == 1:
            begin(arguments[0])
        elif command == 'release' and arguments and set(arguments) <= ROOT_ACTIONS:
            release(set(arguments))
        else:
            raise Refused('invalid Deployment Main maintenance command')
    except (OSError, ValueError, Refused, subprocess.SubprocessError) as error:
        print(f'Deployment Main maintenance: {error}', file=sys.stderr)
        sys.exit(1)
