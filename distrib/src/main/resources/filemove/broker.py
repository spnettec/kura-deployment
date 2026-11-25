#!/usr/bin/python3
# SPDX-License-Identifier: EPL-2.0

import contextlib
import ctypes
import fcntl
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
SOURCE_RECEIPTS = Path('/opt/eclipse/kura-filemove-source-receipts')
MAX_BYTES = 64 * 1024 * 1024
MAX_RECORD = 2048
PEER_PIDFD = getattr(socket, 'SO_PEERPIDFD', 77)
MAIN_UNIT = 'kura.service'
MAIN_CGROUP = '/system.slice/' + MAIN_UNIT
FILEMOVE_SOCKET = 'kura-filemove.socket'
FILEMOVE_SERVICE = 'kura-filemove.service'
MANAGER = Path('/run/systemd/system')
FENCE = '.maintenance.json'
LOCK = '.maintenance.lock'
OPEN_DIR = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
OPEN_FILE = os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK
SYSTEMCTL = ('/usr/bin/systemctl', '--system', '--no-ask-password', 'show', '--all',
             '--property=MainPID,ControlGroup,InvocationID,ActiveState', MAIN_UNIT)
HEADER = re.compile(rb'PUBLISH1 (-?(?:0|[1-9][0-9]{0,18})) (COPY|MOVE) ([01]) '
                    rb'([A-Za-z0-9][A-Za-z0-9._-]{0,127}) ([0-9]{1,8})\n')
MOVE_HEADER = re.compile(rb'MOVE2 (-?(?:0|[1-9][0-9]{0,18})) ([01]) '
                         rb'([A-Za-z0-9][A-Za-z0-9._-]{0,127}) ([0-9]{1,8}) ([0-9a-f]{64})\n')
SOURCE_DONE = re.compile(rb'SOURCE_DONE1 (-?(?:0|[1-9][0-9]{0,18})) ([0-9a-f]{64})\n')
JOB = re.compile(r'-?(0|[1-9][0-9]{0,18})')
TEMPORARY = re.compile(r'\.filemove-[0-9a-f]{32}')
RENAME_NOREPLACE = ctypes.CDLL(None, use_errno=True).renameat2
RENAME_NOREPLACE.argtypes = [ctypes.c_int, ctypes.c_char_p, ctypes.c_int, ctypes.c_char_p, ctypes.c_uint]
RENAME_NOREPLACE.restype = ctypes.c_int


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
        value = json.loads(raw)
        require(isinstance(value, dict), 'invalid protected FileMove record')
        return value


def record_bytes(value):
    return json.dumps(value, sort_keys=True, separators=(',', ':')).encode() + b'\n'


def write_record(directory, name, value):
    write_bytes(directory, name, record_bytes(value))


def write_bytes(directory, name, value, mode=0o600):
    temporary = '.record-' + secrets.token_hex(16)
    try:
        with os.fdopen(os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW,
                               0o600, dir_fd=directory), 'wb') as stream:
            os.fchmod(stream.fileno(), mode)
            stream.write(value)
            stream.flush()
            os.fsync(stream.fileno())
        if RENAME_NOREPLACE(directory, os.fsencode(temporary), directory, os.fsencode(name), 1) != 0:
            error = ctypes.get_errno()
            raise OSError(error, os.strerror(error), name)
        os.fsync(directory)
    finally:
        with contextlib.suppress(FileNotFoundError):
            os.unlink(temporary, dir_fd=directory)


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


def original_approval(job):
    require(JOB.fullmatch(job) and str(int(job)) == job and -(2 ** 63) <= int(job) < 2 ** 63,
            'invalid original job')
    with descriptor(open_directory(APPROVALS)) as approvals:
        original = read_record(approvals, job + '.json')
    require(original is not None and original.get('job') == job and original.get('root') == root_identity(),
            'original local approval is absent')
    return original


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
    if source_binding(journal, approval) is not None:
        return 'UNKNOWN'
    return None


def source_binding(journal, approval):
    original = read_record(journal, approval['job'] + '.source')
    if original is not None:
        proof = original.get('proof')
        require(approval['operation'] == 'MOVE' and isinstance(proof, str)
                and re.fullmatch('[0-9a-f]{64}', proof) and original == dict(approval, proof=proof),
                'original MOVE source binding differs')
    return original


def operation_outcome(journal, approval):
    result = outcome(journal, approval)
    if result == 'ALREADY_APPLIED':
        source = source_binding(journal, approval)
        if source is not None:
            done = read_record(journal, approval['job'] + '.source-done')
            if done is None:
                return 'DESTINATION_APPLIED_SOURCE_PENDING'
            require(done == source, 'MOVE completion differs from its original source')
    return result


def receipt_bytes(journal, source):
    publication = read_record(journal, source['job'] + '.publication')
    require(publication is not None and publication.get('approval') ==
            {key: value for key, value in source.items() if key != 'proof'},
            'original MOVE target inode record differs')
    return ('MOVE-TARGET1\n' + source['job'] + '\n' + source['proof'] + '\n' + source['sha256'] + '\n'
            + source['root'] + '\n' + source['destination'] + '\n'
            + str(publication['device']) + '\n' + str(publication['inode']) + '\n').encode('ascii')


def has_source_receipt(journal, source):
    with descriptor(open_directory(SOURCE_RECEIPTS)) as receipts:
        try:
            fd = os.open(source['job'] + '.receipt', OPEN_FILE, dir_fd=receipts)
        except FileNotFoundError:
            return False
        with os.fdopen(fd, 'rb') as stream:
            metadata = os.fstat(stream.fileno())
            require(safe_file(metadata) and stat.S_IMODE(metadata.st_mode) == 0o444
                    and stream.read(512) == receipt_bytes(journal, source), 'original MOVE destination receipt differs')
    return True


def resolve_source_receipt(journal, source):
    if source is not None and not has_source_receipt(journal, source):
        with descriptor(open_directory(SOURCE_RECEIPTS)) as receipts:
            write_bytes(receipts, source['job'] + '.receipt', receipt_bytes(journal, source), 0o444)


def record_source_done(journal, job, proof):
    approval = original_approval(job)
    source = source_binding(journal, approval)
    require(source is not None and source['proof'] == proof and outcome(journal, approval) == 'ALREADY_APPLIED'
            and has_source_receipt(journal, source), 'MOVE has no bound source and destination confirmation')
    existing = read_record(journal, job + '.source-done')
    if existing is None:
        write_record(journal, job + '.source-done', source)
    else:
        require(existing == source, 'MOVE completion differs from its original source')
    return 'MOVE_COMPLETED'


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


def publish_reviewed(files, journal, temporary, approval, source_proof=None):
    name = approval['destination']
    job = approval['job']
    staged = os.stat(temporary, dir_fd=files, follow_symlinks=False)
    require(safe_file(staged) and stat.S_IMODE(staged.st_mode) == 0o644 and staged.st_size == approval['size'],
            'reviewed stage identity differs')
    os.fsync(files)
    if source_proof is not None:
        write_record(journal, job + '.source', dict(approval, proof=source_proof))
    write_record(journal, job + '.claim', approval)
    write_record(journal, job + '.publication',
                 dict(schema=1, approval=approval, stage=temporary, device=staged.st_dev, inode=staged.st_ino))
    if approval['overwrite']:
        os.replace(temporary, name, src_dir_fd=files, dst_dir_fd=files)
    else:
        os.link(temporary, name, src_dir_fd=files, dst_dir_fd=files, follow_symlinks=False)
        os.unlink(temporary, dir_fd=files)
    os.fsync(files)
    write_record(journal, job + '.result', dict(approval, outcome='APPLIED'))
    resolve_source_receipt(journal, source_binding(journal, approval))


def same_reviewed_file(inode, original):
    return (stat.S_ISREG(inode.st_mode) and inode.st_uid == inode.st_gid == 0
            and stat.S_IMODE(inode.st_mode) == 0o644 and inode.st_size == original['approval']['size']
            and (inode.st_dev, inode.st_ino) == (original['device'], original['inode']))


def reconcile(job):
    with (descriptor(open_directory(JOURNAL)) as journal, operation_lock(journal),
          descriptor(open_directory(DESTINATIONS)) as files):
        approval = original_approval(job)
        prior = outcome(journal, approval)
        source = source_binding(journal, approval)
        receipt_missing = source is not None and not has_source_receipt(journal, source)
        if prior != 'UNKNOWN' and not (prior == 'ALREADY_APPLIED' and receipt_missing):
            return prior or 'NOT_DISPATCHED'
        original = read_record(journal, job + '.publication')
        if original is None:
            return 'UNKNOWN'
        require(set(original) == {'schema', 'approval', 'stage', 'device', 'inode'} and original['schema'] == 1
                and original['approval'] == approval and TEMPORARY.fullmatch(original['stage']),
                'original publication evidence differs')
        try:
            fd = os.open(approval['destination'], OPEN_FILE, dir_fd=files)
        except FileNotFoundError:
            return 'UNKNOWN'
        with os.fdopen(fd, 'rb') as stream:
            inode = os.fstat(stream.fileno())
            if not same_reviewed_file(inode, original) or not 1 <= inode.st_nlink <= 2:
                return 'UNKNOWN'
            if hashlib.file_digest(stream, 'sha256').hexdigest() != approval['sha256']:
                return 'UNKNOWN'
            if inode.st_nlink == 2:
                require(not approval['overwrite'], 'unexpected link to an overwritten target')
                stage = os.stat(original['stage'], dir_fd=files, follow_symlinks=False)
                require(same_reviewed_file(stage, original) and stage.st_nlink == 2, 'original stage link differs')
                os.unlink(original['stage'], dir_fd=files)
        os.fsync(files)
        if prior == 'UNKNOWN':
            write_record(journal, job + '.result', dict(approval, outcome='APPLIED'))
        resolve_source_receipt(journal, source)
        return 'RECOVERED'


def respond(connection, status):
    connection.sendall(status.encode() + b'\n')


def check_pending_destination(journal, approval):
    for name in os.listdir(journal):
        if not name.endswith('.source'):
            continue
        other = read_record(journal, name)
        if other.get('destination') == approval['destination']:
            original = original_approval(name.removesuffix('.source'))
            require(operation_outcome(journal, original) == 'ALREADY_APPLIED',
                    'protected destination is reserved by the original incomplete MOVE')


def process(connection, source):
    dispatch_claimed = False
    try:
        connection.settimeout(20)
        with descriptor(connection.getsockopt(socket.SOL_SOCKET, PEER_PIDFD)) as pidfd:
            main = only_main(connection, pidfd)
            line = source.readline(256)
            done = SOURCE_DONE.fullmatch(line)
            if done is not None:
                require(not source.read(1), 'unexpected MOVE acknowledgement payload')
                with descriptor(open_directory(JOURNAL)) as journal, operation_lock(journal):
                    require(read_record(journal, FENCE) is None, 'FileMove package maintenance is pending')
                    only_main(connection, pidfd, main)
                    respond(connection, record_source_done(journal, done[1].decode(), done[2].decode()))
                return
            move = MOVE_HEADER.fullmatch(line)
            if move is not None:
                job, overwrite, name, size, source_proof = move.groups()
                request = parse_header(b'PUBLISH1 %s MOVE %s %s %s\n' % (job, overwrite, name, size))
                source_proof = source_proof.decode()
            else:
                request = parse_header(line)
                require(request['operation'] == 'COPY', 'protected MOVE requires durable original source evidence')
                source_proof = None
            approval = approval_for(request)
            name = approval['destination']
            job = approval['job']
            with (descriptor(open_directory(JOURNAL)) as journal, operation_lock(journal),
                  descriptor(open_directory(DESTINATIONS)) as files):
                require(read_record(journal, FENCE) is None, 'FileMove package maintenance is pending')
                prior = operation_outcome(journal, approval)
                if prior:
                    respond(connection, 'UNKNOWN' if prior == 'DESTINATION_APPLIED_SOURCE_PENDING' else prior)
                    return
                check_pending_destination(journal, approval)
                check_destination(files, name, approval['overwrite'])
                temporary = '.filemove-' + secrets.token_hex(16)
                try:
                    respond(connection, 'READY')
                    receive_file(source, files, temporary, approval)
                    only_main(connection, pidfd, main)
                    check_destination(files, name, approval['overwrite'])
                    dispatch_claimed = True
                    publish_reviewed(files, journal, temporary, approval, source_proof)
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


@contextlib.contextmanager
def operation_lock(directory):
    with descriptor(os.open(LOCK, OPEN_FILE, dir_fd=directory)) as fd:
        metadata = os.fstat(fd)
        require(safe_file(metadata) and stat.S_IMODE(metadata.st_mode) == 0o600, 'untrusted FileMove lock')
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise Refused('protected FileMove is active') from None
        yield


def prepare():
    require(os.getuid() == os.geteuid() == 0, 'FileMove packaging requires local Root')
    policies = ((DESTINATIONS, 0o755), (APPROVALS, 0o700), (JOURNAL, 0o700), (SOURCE_RECEIPTS, 0o755),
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

    with descriptor(open_directory(JOURNAL)) as journal:
        try:
            lock = os.open(LOCK, os.O_CREAT | os.O_EXCL | os.O_WRONLY | os.O_NOFOLLOW, 0o600, dir_fd=journal)
        except FileExistsError:
            pass
        else:
            with descriptor(lock) as fd:
                os.fchmod(fd, 0o600)
                os.fsync(fd)
            os.fsync(journal)


def check_settled(directory):
    jobs = set()
    for filename in os.listdir(directory):
        job, separator, suffix = filename.partition('.')
        if separator and suffix in ('claim', 'publication', 'result', 'source', 'source-done'):
            jobs.add(job)
    for job in sorted(jobs):
        approval = original_approval(job)
        result = operation_outcome(directory, approval)
        require(result == 'ALREADY_APPLIED',
                f'original FileMove job {job} is {result or "UNKNOWN"}; keep the installed package and records')


def systemctl(*args, check=True):
    return subprocess.run(('/usr/bin/systemctl', '--system', '--no-ask-password', *args),
                          check=check, stdout=subprocess.PIPE, timeout=70,
                          env={'PATH': '/usr/bin:/bin', 'LC_ALL': 'C'}).stdout.decode('ascii').strip()


def socket_state():
    if not MANAGER.is_dir():
        return 'offline', 'inactive'
    enabled = systemctl('is-enabled', FILEMOVE_SOCKET, check=False)
    active = systemctl('show', '--property=ActiveState', '--value', FILEMOVE_SOCKET)
    require(enabled in ('enabled', 'disabled', 'masked', 'masked-runtime') and active in ('active', 'inactive', 'failed'),
            'FileMove socket state is unresolved')
    require(enabled not in ('masked', 'masked-runtime') or active != 'active', 'FileMove socket is both active and masked')
    return enabled, active


def runtime_mask_identity():
    with descriptor(open_directory(MANAGER)) as directory:
        link = os.stat(FILEMOVE_SOCKET, dir_fd=directory, follow_symlinks=False)
        require(stat.S_ISLNK(link.st_mode) and link.st_uid == link.st_gid == 0 and link.st_nlink == 1
                and os.readlink(FILEMOVE_SOCKET, dir_fd=directory) == '/dev/null',
                'preserve the original FileMove runtime mask')
        after = os.stat(FILEMOVE_SOCKET, dir_fd=directory, follow_symlinks=False)
        require((after.st_dev, after.st_ino, after.st_ctime_ns) == (link.st_dev, link.st_ino, link.st_ctime_ns),
                'FileMove runtime mask changed during inspection')
    return {'boot': Path('/proc/sys/kernel/random/boot_id').read_text().strip(),
            'device': link.st_dev, 'inode': link.st_ino, 'ctimeNs': link.st_ctime_ns}


def require_effective_runtime_mask():
    properties = systemctl('show', '--property=LoadState,FragmentPath', FILEMOVE_SOCKET)
    require(dict(line.split('=', 1) for line in properties.splitlines()) ==
            {'LoadState': 'masked', 'FragmentPath': str(MANAGER / FILEMOVE_SOCKET)},
            'the original FileMove runtime mask is not effective')


def read_fence(journal):
    value = read_record(journal, FENCE)
    if value is None:
        return None
    fields = {'schema', 'root', 'action', 'enabled', 'active'}
    require(type(value.get('schema')) is int and value.get('root') == root_identity()
            and value.get('action') in ('remove', 'upgrade', 'deconfigure')
            and value.get('active') in ('active', 'inactive', 'failed'), 'FileMove maintenance pairing differs')
    if value['schema'] == 2:
        require(set(value) == fields | {'runtimeMask'} and value['enabled'] == 'masked-runtime'
                and value['active'] != 'active' and value['runtimeMask'] == runtime_mask_identity(),
                'FileMove runtime mask no longer matches its original maintenance record')
    else:
        require(value['schema'] == 1 and set(value) == fields
                and value['enabled'] in ('enabled', 'disabled', 'masked', 'offline'),
                'FileMove maintenance pairing differs')
    return value


def unprepared_package():
    if os.path.lexists(JOURNAL / LOCK):
        return False
    if os.path.lexists(JOURNAL):
        with descriptor(open_directory(JOURNAL)) as journal:
            require(not os.listdir(journal), 'FileMove state exists without its installed maintenance lock')
    if MANAGER.is_dir():
        for unit in (FILEMOVE_SOCKET, FILEMOVE_SERVICE):
            active = systemctl('show', '--property=ActiveState', '--value', unit)
            job = systemctl('show', '--property=Job', '--value', unit)
            require(active in ('inactive', 'failed') and not job, 'unprepared FileMove service is not quiescent')
    return True


def begin_maintenance(action):
    require(action in ('remove', 'upgrade', 'deconfigure'), 'invalid FileMove maintenance action')
    if unprepared_package():
        return
    with descriptor(open_directory(JOURNAL)) as journal, operation_lock(journal):
        check_settled(journal)
        fence = read_fence(journal)
        if fence is None:
            enabled, active = socket_state()
            fence = dict(schema=1, root=root_identity(), action=action, enabled=enabled, active=active)
            if enabled == 'masked-runtime':
                require_effective_runtime_mask()
                fence.update(schema=2, runtimeMask=runtime_mask_identity())
            write_record(journal, FENCE, fence)
        else:
            require(fence['action'] == action or (fence['action'], action) == ('deconfigure', 'upgrade'),
                    'different original FileMove package action is pending')
    if MANAGER.is_dir():
        systemctl('stop', FILEMOVE_SOCKET, FILEMOVE_SERVICE)
        if action == 'remove' and fence['enabled'] != 'masked-runtime':
            systemctl('disable', FILEMOVE_SOCKET)


def finish_maintenance(initial=False, abort=False):
    if abort and unprepared_package():
        return
    with descriptor(open_directory(JOURNAL)) as journal, operation_lock(journal):
        fence = read_fence(journal)
        if fence is None and abort:
            return
        if MANAGER.is_dir():
            systemctl('daemon-reload')
            if fence is None:
                if initial and systemctl('is-enabled', FILEMOVE_SOCKET, check=False) == 'disabled':
                    systemctl('enable', '--now', FILEMOVE_SOCKET)
                elif systemctl('is-enabled', FILEMOVE_SOCKET, check=False) == 'enabled':
                    systemctl('start', FILEMOVE_SOCKET)
            else:
                desired = fence['enabled']
                actual, active = socket_state()
                if desired in ('enabled', 'disabled') and desired != actual:
                    require(actual in ('enabled', 'disabled'), 'preserve the original FileMove socket mask')
                    systemctl('enable' if desired == 'enabled' else 'disable', FILEMOVE_SOCKET)
                elif desired in ('masked', 'masked-runtime'):
                    require(actual == desired, 'original FileMove socket mask differs')
                    if desired == 'masked-runtime':
                        require_effective_runtime_mask()
                        require(fence['runtimeMask'] == runtime_mask_identity(), 'original FileMove runtime mask differs')
                if desired != 'offline' and fence['active'] == 'active':
                    systemctl('start', FILEMOVE_SOCKET)
                elif active == 'active':
                    systemctl('stop', FILEMOVE_SOCKET)
        if fence is not None:
            os.unlink(FENCE, dir_fd=journal)
            os.fsync(journal)


def owner_completion(job):
    user = pwd.getpwnam('kurad')
    with descriptor(open_directory(Path('/opt/eclipse'))) as base:
        locator = os.stat('kura', dir_fd=base, follow_symlinks=False)
        require(locator.st_uid == 0, 'installed Core path owner differs')
        if stat.S_ISLNK(locator.st_mode):
            resolved = Path(os.readlink('kura', dir_fd=base))
            require(resolved.parent == Path('/opt/eclipse'), 'installed Core path differs')
            leaf = resolved.name
        else:
            leaf = 'kura'
        with (descriptor(os.open(leaf, OPEN_DIR, dir_fd=base)) as home,
              descriptor(os.open('data', OPEN_DIR, dir_fd=home)) as data,
              descriptor(os.open('filemove-source', OPEN_DIR, dir_fd=data)) as sources):
            package = os.fstat(home)
            require(package.st_uid == 0 and not package.st_mode & 0o022, 'installed Core parent differs')
            state = os.fstat(sources)
            require(state.st_uid == user.pw_uid and stat.S_IMODE(state.st_mode) == 0o700,
                    'original MOVE source store owner differs')

            def owned_document(name, limit):
                with os.fdopen(os.open(job + name, OPEN_FILE, dir_fd=sources), 'rb') as stream:
                    inode = os.fstat(stream.fileno())
                    require(stat.S_ISREG(inode.st_mode) and inode.st_uid == user.pw_uid and inode.st_nlink == 1
                            and stat.S_IMODE(inode.st_mode) == 0o600, 'original MOVE source document owner differs')
                    raw = stream.read(limit + 1)
                    require(len(raw) <= limit, 'original MOVE source document exceeds its limit')
                    return raw

            proof = hashlib.sha256(owned_document('.intent', 8192)).hexdigest()
            expected = ('MOVE-SOURCE1\n' + job + '\n' + proof + '\n').encode('ascii')
            require(owned_document('.unlinking', 512) == expected and owned_document('.done', 512) == expected,
                    'original MOVE source has no durable completion')
            return proof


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
    elif action == 'status' and len(args) == 2:
        with descriptor(open_directory(JOURNAL)) as journal:
            approval = original_approval(job)
            print(operation_outcome(journal, approval) or 'NOT_DISPATCHED')
    elif action == 'reconcile' and len(args) == 2:
        print(reconcile(job))
    elif action == 'ack-source' and len(args) == 2:
        original_approval(job)
        with descriptor(open_directory(JOURNAL)) as journal, operation_lock(journal):
            print(record_source_done(journal, job, owner_completion(job)))
    elif action == 'quiesce' and len(args) == 2:
        begin_maintenance(job)
    elif action == 'configured' and len(args) == 2 and job in ('fresh', 'upgrade', 'abort'):
        finish_maintenance(initial=job == 'fresh', abort=job == 'abort')
    else:
        raise Refused('expected authorize JOB COPY|MOVE OVERWRITE NAME SIZE SHA256, status JOB, reconcile JOB, or ack-source JOB')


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
    except (OSError, Refused, ValueError, subprocess.SubprocessError) as error:
        print(f'FileMove: {error}', file=sys.stderr)
        sys.exit(1)
