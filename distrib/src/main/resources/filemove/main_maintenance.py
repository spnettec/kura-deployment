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
    require(isinstance(row, dict) and row.keys() == {'schema', 'root', 'boot', 'action', 'anchor', 'device', 'inode'}
            and row['schema'] == 1 and row['root'] == identity() and row['boot'] == current_boot()
            and row['action'] in ROOT_ACTIONS and re.fullmatch(r'\.kura-deployment-[0-9a-f]{32}', row['anchor'])
            and type(row['device']) is int and type(row['inode']) is int,
            'Deployment Main transition does not match its original Root or boot')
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
        if row is None:
            if main_state() == 'masked':
                return
            require(not os.path.lexists(MASK), 'preserve the existing runtime Main unit path')
            anchor = SYSTEM / ('.kura-deployment-' + uuid.uuid4().hex)
            anchor.symlink_to('/dev/null')
            sync(SYSTEM)
            inode = anchor.lstat()
            row = dict(schema=1, root=identity(), boot=current_boot(), action=action, anchor=anchor.name,
                       device=inode.st_dev, inode=inode.st_ino)
            persist(row)
        else:
            require(row['action'] == action or (row['action'] == 'replace' and action == 'remove'),
                    'a different original Deployment Main transition is pending')
            anchor = SYSTEM / row['anchor']
        require(owned_symlink(anchor, row), 'the original Deployment Main mask anchor differs')
        if not os.path.lexists(MASK):
            os.link(anchor, MASK, follow_symlinks=False)
            sync(SYSTEM)
        require(owned_symlink(MASK, row), 'preserve the independent runtime Main unit path')
        systemctl('daemon-reload')
        require(main_state() == 'masked', 'the installed Main mask is not effective for this layout')


def release(expected):
    if not os.path.lexists(RECEIPT):
        return
    require(SYSTEM.is_dir(), 'cannot release the original Deployment Main mask outside its boot')
    root_directory(SYSTEM)
    with locked_store():
        row = read_state()
        if row is None or row['action'] not in expected:
            return
        anchor = SYSTEM / row['anchor']
        if owned_symlink(MASK, row):
            MASK.unlink()
            sync(SYSTEM)
        # A separate local mask or link is never removed.
        systemctl('daemon-reload')
        if os.path.lexists(anchor):
            require(owned_symlink(anchor, row), 'the original Deployment Main mask anchor differs')
            anchor.unlink()
            sync(SYSTEM)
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
