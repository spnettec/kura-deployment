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
import uuid


UNIT = 'kura.service'
SYSTEM = Path('/run/systemd/system')
STORE = Path('/opt/eclipse/kura-deployment-main-gate')
RECEIPT = STORE / 'transition.json'
MASK = SYSTEM / UNIT
GENERATOR_DIRECTORY = Path('/etc/systemd/system-generators')
GENERATOR = GENERATOR_DIRECTORY / 'kura-deployment-main-transition'
GENERATED_MASK = Path('/run/systemd/generator.early') / UNIT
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


def read_state():
    try:
        fd = os.open(RECEIPT, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    except FileNotFoundError:
        return None
    with os.fdopen(fd, 'rb') as stream:
        inode = os.fstat(stream.fileno())
        require(stat.S_ISREG(inode.st_mode) and inode.st_uid == 0 and stat.S_IMODE(inode.st_mode) == 0o600
                and inode.st_nlink == 1, 'untrusted Deployment Main transition record')
        raw = stream.read(2049)
    require(len(raw) <= 2048, 'oversized Deployment Main transition record')
    row = json.loads(raw)
    require(isinstance(row, dict) and row.get('root') == identity() and row.get('action') in ROOT_ACTIONS
            and re.fullmatch(r'\.kura-deployment-[0-9a-f]{32}', row.get('anchor', ''))
            and type(row.get('device')) is int and type(row.get('inode')) is int,
            'Deployment Main transition does not match its original Root')
    if row.get('schema') == 1:
        require(row.keys() == {'schema', 'root', 'boot', 'action', 'anchor', 'device', 'inode'}
                and row['boot'] == current_boot(), 'legacy Deployment Main transition requires its original boot')
    else:
        require(row.get('schema') == 2 and row.keys() ==
                {'schema', 'root', 'action', 'anchor', 'device', 'inode', 'sha256'}
                and re.fullmatch(r'[0-9a-f]{64}', row['sha256']), 'invalid Deployment Main generator binding')
    return row


def persist(row):
    temporary = STORE / ('.pending-' + uuid.uuid4().hex)
    try:
        fd = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
        with os.fdopen(fd, 'w') as output:
            os.fchmod(output.fileno(), 0o600)
            json.dump(row, output, sort_keys=True)
            output.write('\n')
            output.flush()
            os.fsync(output.fileno())
        require(not os.path.lexists(RECEIPT), 'original Deployment transition already exists')
        os.replace(temporary, RECEIPT)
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


def generator_content(anchor):
    # This is deliberately independent of /opt and of the installed package at boot.
    return (f'#!/bin/sh\n# Deployment Main transition {anchor}\n'
            '[ "$#" -eq 3 ] || exit 1\n'
            'exec /usr/bin/ln -s -- /dev/null "$2/kura.service"\n').encode('ascii')


def original_generator(path, row):
    try:
        fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    except FileNotFoundError:
        return False
    with os.fdopen(fd, 'rb') as stream:
        inode = os.fstat(stream.fileno())
        return (stat.S_ISREG(inode.st_mode) and inode.st_uid == inode.st_gid == 0
                and stat.S_IMODE(inode.st_mode) == 0o755 and 1 <= inode.st_nlink <= 2
                and (inode.st_dev, inode.st_ino) == (row['device'], row['inode'])
                and stream.read(512) == generator_content(row['anchor'])
                and hashlib.sha256(generator_content(row['anchor'])).hexdigest() == row['sha256'])


def create_generator_intent(action):
    root_directory(GENERATOR_DIRECTORY.parent)
    try:
        GENERATOR_DIRECTORY.mkdir(mode=0o755)
    except FileExistsError:
        pass
    root_directory(GENERATOR_DIRECTORY)
    sync(GENERATOR_DIRECTORY.parent)
    require(not os.path.lexists(GENERATOR) and not os.path.lexists(GENERATED_MASK),
            'preserve the independent Main generator or early unit')
    anchor = GENERATOR_DIRECTORY / ('.kura-deployment-' + uuid.uuid4().hex)
    content = generator_content(anchor.name)
    fd = os.open(anchor, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o700)
    with os.fdopen(fd, 'wb') as stream:
        os.fchmod(stream.fileno(), 0o755)
        stream.write(content)
        stream.flush()
        os.fsync(stream.fileno())
        inode = os.fstat(stream.fileno())
    sync(GENERATOR_DIRECTORY)
    row = dict(schema=2, root=identity(), action=action, anchor=anchor.name, device=inode.st_dev,
               inode=inode.st_ino, sha256=hashlib.sha256(content).hexdigest())
    persist(row)
    return row


def activate_generator(row):
    root_directory(GENERATOR_DIRECTORY)
    anchor = GENERATOR_DIRECTORY / row['anchor']
    require(original_generator(anchor, row), 'the original Deployment Main generator anchor differs')
    if not os.path.lexists(GENERATOR):
        os.link(anchor, GENERATOR, follow_symlinks=False)
        sync(GENERATOR_DIRECTORY)
    require(original_generator(GENERATOR, row), 'preserve the independent Main generator')
    systemctl('daemon-reload')
    require(GENERATED_MASK.is_symlink() and GENERATED_MASK.lstat().st_uid == 0
            and os.readlink(GENERATED_MASK) == '/dev/null' and main_state() == 'masked',
            'the deployed Main generator did not produce an effective early mask')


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
    if not SYSTEM.is_dir():
        return
    initial = main_state()
    if initial == 'not-found' and not os.path.lexists(RECEIPT):
        return
    root_directory(SYSTEM)
    with locked_store():
        row = read_state()
        main_state()
        if row is None:
            row = create_generator_intent(action)
        else:
            require(row['action'] == action or (row['action'] == 'replace' and action == 'remove'),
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
        anchor = directory / row['anchor']
        if os.path.lexists(anchor):
            require(owned(anchor, row), 'the original Deployment Main gate anchor differs')
        if row['schema'] == 2 and os.path.lexists(entry):
            require(owned(entry, row), 'the original Deployment Main generator differs; preserve the transition')
        if owned(entry, row):
            entry.unlink()
            sync(directory)
        # A separate administrator mask, generator or linked unit is never removed.
        systemctl('daemon-reload')
        if os.path.lexists(anchor):
            anchor.unlink()
            sync(directory)
        RECEIPT.unlink()
        sync(STORE)


if __name__ == '__main__':
    try:
        require(os.geteuid() == 0, 'Deployment package Main maintenance requires local Root')
        command, *arguments = sys.argv[1:]
        if command == 'check' and not arguments:
            if SYSTEM.is_dir():
                main_state()
        elif command == 'begin' and len(arguments) == 1:
            begin(arguments[0])
        elif command == 'release' and arguments and set(arguments) <= ROOT_ACTIONS:
            release(set(arguments))
        else:
            raise Refused('invalid Deployment Main maintenance command')
    except (OSError, ValueError, Refused, subprocess.SubprocessError) as error:
        print(f'Deployment Main maintenance: {error}', file=sys.stderr)
        sys.exit(1)
