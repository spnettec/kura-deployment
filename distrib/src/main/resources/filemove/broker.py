#!/usr/bin/python3
# SPDX-License-Identifier: EPL-2.0

import contextlib
import hashlib
import json
import os
from pathlib import Path
import pwd
import re
import secrets
import select
import socket
import stat
import struct
import subprocess
import sys


DESTINATIONS = Path('/opt/eclipse/kura-deployment-files')
APPROVALS = Path('/opt/eclipse/kura-filemove-approvals')
JOURNAL = Path('/opt/eclipse/kura-filemove-state')
MAX_BYTES = 64 * 1024 * 1024
MAX_RECORD = 2048
PEER_PIDFD = getattr(socket, 'SO_PEERPIDFD', 77)
MAIN_UNIT = 'kura.service'
MAIN_CGROUP = '/system.slice/' + MAIN_UNIT
OPEN_DIR = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
OPEN_FILE = os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK
SYSTEMCTL = ('/usr/bin/systemctl', '--system', '--no-ask-password', 'show', '--all',
             '--property=MainPID,ControlGroup,InvocationID,ActiveState', MAIN_UNIT)
HEADER = re.compile(rb'PUBLISH1 (-?(?:0|[1-9][0-9]{0,18})) (COPY|MOVE) ([01]) '
                    rb'([A-Za-z0-9][A-Za-z0-9._-]{0,127}) ([0-9]{1,8})\n')


class Refused(Exception):
    pass


def require(condition, reason):
    if not condition:
        raise Refused(reason)


@contextlib.contextmanager
def descriptor(fd):
    try:
        yield fd
    finally:
        os.close(fd)


def safe_directory(inode):
    return stat.S_ISDIR(inode.st_mode) and inode.st_uid == inode.st_gid == 0 and not inode.st_mode & 0o022


def open_directory(path):
    fd = os.open('/', OPEN_DIR)
    try:
        require(safe_directory(os.fstat(fd)), 'invalid Root directory')
        for name in path.parts[1:]:
            child = os.open(name, OPEN_DIR, dir_fd=fd)
            os.close(fd)
            fd = child
            require(safe_directory(os.fstat(fd)), 'untrusted directory')
        return fd
    except BaseException:
        os.close(fd)
        raise


def safe_file(inode):
    return (stat.S_ISREG(inode.st_mode) and inode.st_uid == inode.st_gid == 0 and inode.st_nlink == 1
            and not inode.st_mode & 0o7022)


def read_record(directory, name):
    try:
        fd = os.open(name, OPEN_FILE, dir_fd=directory)
    except FileNotFoundError:
        return None
    with os.fdopen(fd, 'rb') as stream:
        require(safe_file(os.fstat(stream.fileno())), 'untrusted protected FileMove record')
        raw = stream.read(MAX_RECORD + 1)
        require(len(raw) <= MAX_RECORD, 'oversized protected FileMove record')
        return json.loads(raw)


def record_bytes(value):
    return json.dumps(value, sort_keys=True, separators=(',', ':')).encode() + b'\n'


def write_record(directory, name, value):
    with os.fdopen(os.open(name, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW,
                           0o600, dir_fd=directory), 'wb') as stream:
        stream.write(record_bytes(value))
        stream.flush()
        os.fsync(stream.fileno())
    os.fsync(directory)


def root_identity():
    with descriptor(open_directory(Path('/etc'))) as etc:
        with os.fdopen(os.open('machine-id', OPEN_FILE, dir_fd=etc), 'rb') as source:
            require(safe_file(os.fstat(source.fileno())), 'untrusted machine identity')
            identity = source.read(128)
            require(re.fullmatch(rb'[0-9a-f]{32}\n?', identity), 'invalid machine identity')
    root = os.stat('/')
    return f'{root.st_dev}:{root.st_ino}:{hashlib.sha256(identity).hexdigest()}'


def parse_header(line):
    match = HEADER.fullmatch(line)
    require(match is not None, 'invalid protected FileMove header')
    job, operation, overwrite, name, size = match.groups()
    job_number = int(job)
    require(str(job_number).encode() == job and -(2 ** 63) <= job_number < 2 ** 63 and int(size) <= MAX_BYTES,
            'invalid protected FileMove job or size')
    return dict(job=job.decode(), operation=operation.decode(), overwrite=overwrite == b'1',
                destination=name.decode(), size=int(size))


def approval_for(request):
    with descriptor(open_directory(APPROVALS)) as approvals:
        approval = read_record(approvals, request['job'] + '.json')
    require(isinstance(approval, dict), 'protected FileMove has no local approval')
    digest = approval.get('sha256')
    require(isinstance(digest, str) and re.fullmatch(r'[0-9a-f]{64}', digest), 'invalid reviewed file digest')
    require(approval == dict(request, schema=1, root=root_identity(), sha256=digest), 'approval binding differs')
    return approval


def manager_main():
    result = subprocess.run(SYSTEMCTL, capture_output=True, check=True, timeout=4,
                            env={'PATH': '/usr/bin:/bin', 'LC_ALL': 'C'})
    properties = dict(line.split('=', 1) for line in result.stdout.decode('ascii').splitlines())
    require(properties.keys() == {'MainPID', 'ControlGroup', 'InvocationID', 'ActiveState'}
            and properties['ActiveState'] == 'active' and properties['ControlGroup'] == MAIN_CGROUP
            and re.fullmatch(r'[0-9a-f]{32}', properties['InvocationID']), 'current Main is not active')
    return properties


def only_main(connection, pidfd, expected=None):
    pid, uid, gid = struct.unpack('3i', connection.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12))
    ready, _, _ = select.select([pidfd], [], [], 0)
    require(not ready and pid > 1, 'original Main exited')
    user = pwd.getpwnam('kurad')
    main = manager_main()
    require(main['MainPID'] == str(pid) and (uid, gid) == (user.pw_uid, user.pw_gid) and uid > 0
            and (expected is None or expected == main), 'caller is outside current Main')
    proc = Path('/proc') / str(pid)
    require((proc / 'cgroup').read_text().strip() == '0::' + MAIN_CGROUP, 'caller cgroup differs')
    with (proc / 'cmdline').open('rb') as arguments:
        require(Path(os.fsdecode(arguments.read(4096).split(b'\0', 1)[0])).name == 'java',
                'caller executable differs')
    require(manager_main() == main and not select.select([pidfd], [], [], 0)[0], 'Main changed during admission')
    return main


def outcome(journal, approval):
    job = approval['job']
    result = read_record(journal, job + '.result')
    claim = read_record(journal, job + '.claim')
    if result is not None:
        require(claim == approval and result == dict(approval, outcome='APPLIED'), 'invalid result binding')
        return 'ALREADY_APPLIED'
    if claim is not None:
        require(claim == approval, 'claim belongs to a different original operation')
        return 'UNKNOWN'
    return None


def check_destination(directory, name, overwrite):
    try:
        existing = os.stat(name, dir_fd=directory, follow_symlinks=False)
    except FileNotFoundError:
        return
    require(overwrite and safe_file(existing) and stat.S_IMODE(existing.st_mode) == 0o644,
            'existing protected destination cannot be replaced')


def receive_file(stream, directory, temporary, approval):
    digest = hashlib.sha256()
    fd = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600, dir_fd=directory)
    with os.fdopen(fd, 'wb') as output:
        left = approval['size']
        while left:
            chunk = stream.read(min(left, 65536))
            require(chunk, 'incomplete protected FileMove payload')
            digest.update(chunk)
            output.write(chunk)
            left -= len(chunk)
        require(not stream.read(1) and digest.hexdigest() == approval['sha256'], 'reviewed payload digest differs')
        os.fchmod(output.fileno(), 0o644)
        output.flush()
        os.fsync(output.fileno())


def respond(connection, status):
    connection.sendall(status.encode() + b'\n')


def process(connection, source):
    dispatch_claimed = False
    try:
        connection.settimeout(20)
        with descriptor(connection.getsockopt(socket.SOL_SOCKET, PEER_PIDFD)) as pidfd:
            main = only_main(connection, pidfd)
            approval = approval_for(parse_header(source.readline(256)))
            name = approval['destination']
            job = approval['job']
            with descriptor(open_directory(JOURNAL)) as journal, descriptor(open_directory(DESTINATIONS)) as files:
                prior = outcome(journal, approval)
                if prior:
                    respond(connection, prior)
                    return
                check_destination(files, name, approval['overwrite'])
                temporary = '.filemove-' + secrets.token_hex(16)
                try:
                    respond(connection, 'READY')
                    receive_file(source, files, temporary, approval)
                    only_main(connection, pidfd, main)
                    check_destination(files, name, approval['overwrite'])
                    dispatch_claimed = True
                    write_record(journal, job + '.claim', approval)
                    if approval['overwrite']:
                        os.replace(temporary, name, src_dir_fd=files, dst_dir_fd=files)
                    else:
                        os.link(temporary, name, src_dir_fd=files, dst_dir_fd=files, follow_symlinks=False)
                        os.unlink(temporary, dir_fd=files)
                    os.fsync(files)
                    write_record(journal, job + '.result', dict(approval, outcome='APPLIED'))
                finally:
                    with contextlib.suppress(FileNotFoundError):
                        os.unlink(temporary, dir_fd=files)
                respond(connection, 'APPLIED')
    except (OSError, Refused, subprocess.SubprocessError, ValueError, KeyError) as error:
        print(f'FileMove: {error}', file=sys.stderr, flush=True)
        with contextlib.suppress(OSError):
            respond(connection, 'UNKNOWN' if dispatch_claimed else 'DENIED')


def serve():
    require(os.geteuid() == 0 and os.environ.get('LISTEN_PID') == str(os.getpid())
            and os.environ.get('LISTEN_FDS') == '1' and os.environ.get('LISTEN_FDNAMES') == 'control',
            'FileMove requires its packaged systemd socket')
    with socket.socket(fileno=3) as listener:
        while True:
            connection, _ = listener.accept()
            with connection, connection.makefile('rb') as source:
                process(connection, source)


def prepare():
    require(os.getuid() == os.geteuid() == 0, 'FileMove packaging requires local Root')
    policies = ((DESTINATIONS, 0o755), (APPROVALS, 0o700), (JOURNAL, 0o700),
                (Path('/opt/eclipse/kura-filemove-socket'), 0o755))
    with descriptor(open_directory(Path('/opt/eclipse'))) as parent:
        for path, mode in policies:
            try:
                os.mkdir(path.name, mode, dir_fd=parent)
                created = True
            except FileExistsError:
                created = False
            with descriptor(os.open(path.name, OPEN_DIR, dir_fd=parent)) as current:
                require(safe_directory(os.fstat(current)), 'untrusted pre-existing FileMove directory')
                if created:
                    os.fchmod(current, mode)
                    os.fsync(current)
                require(stat.S_IMODE(os.fstat(current).st_mode) == mode, 'FileMove directory permissions differ')
        os.fsync(parent)


def admin(args):
    require(os.getuid() == os.geteuid() == 0, 'FileMove approval and readback require local Root')
    action, job = args[:2]
    if action == 'authorize' and len(args) == 7:
        mode, overwrite, target, size, digest = args[2:]
        request = parse_header(f'PUBLISH1 {job} {mode} {overwrite} {target} {size}\n'.encode('ascii'))
        require(re.fullmatch(r'[0-9a-f]{64}', digest), 'expected the reviewed SHA-256')
        with descriptor(open_directory(APPROVALS)) as approvals:
            write_record(approvals, job + '.json', dict(request, schema=1, root=root_identity(), sha256=digest))
        print('APPROVED')
    elif action == 'status' and len(args) == 2 and re.fullmatch(r'-?(0|[1-9][0-9]{0,18})', job):
        with descriptor(open_directory(APPROVALS)) as approvals, descriptor(open_directory(JOURNAL)) as journal:
            approval = read_record(approvals, job + '.json')
            require(isinstance(approval, dict) and approval.get('job') == job
                    and approval.get('root') == root_identity(), 'original local approval is absent')
            print(outcome(journal, approval) or 'NOT_DISPATCHED')
    else:
        raise Refused('expected authorize JOB COPY|MOVE OVERWRITE NAME SIZE SHA256 or status JOB')


if __name__ == '__main__':
    try:
        if sys.argv[1:] == ['serve']:
            serve()
        elif sys.argv[1:] == ['prepare']:
            prepare()
        elif len(sys.argv) > 2:
            admin(sys.argv[1:])
        else:
            raise Refused('expected serve, authorize, or status')
    except (OSError, Refused, ValueError) as error:
        print(f'FileMove: {error}', file=sys.stderr)
        sys.exit(1)
