"""Network and volumes of `linuccino run`, against servers of this script. Needs no internet, except for the images.
JOBS: how many machines at once (6); LIMIT: seconds for each (60)."""
import errno, hashlib, os, random, shutil, socket, subprocess, sys, tempfile, threading, time

GUEST = r'''
import hashlib, os, socket, sys, threading, mmap, sqlite3, errno, time
def err(f, *a):
    try: f(*a); return 'ok'
    except OSError as e: return errno.errorcode.get(e.errno, str(e))
def get(host, port, want, up=b''):
    s = socket.create_connection((host, port), 20)
    s.sendall(b'%d %d\n' % (want, len(up)))
    t = threading.Thread(target=lambda: (s.sendall(up), s.shutdown(1))); t.start()
    h, n = hashlib.sha256(), 0
    while b := s.recv(1 << 16): h.update(b); n += len(b)
    t.join(); s.close()
    return n, h.hexdigest()
def net(host, port):
    up = os.urandom(1000) * 8000
    n, h = get(host, port, 20_000_000)
    print('down', n, h)
    n, h = get(host, port, 0, up) # the server answers an upload with its hash
    print('up', h == hashlib.sha256(hashlib.sha256(up).hexdigest().encode()).hexdigest())
    out = []
    ts = [threading.Thread(target=lambda i=i: out.append(get(host, port, 1000 * i + 1)[0] == 1000 * i + 1)) for i in range(100)]
    [t.start() for t in ts]; [t.join() for t in ts]
    print('100 at once', len(out), all(out))
    s = socket.create_connection((host, port)); s.sendall(b'20000000 0\n'); s.shutdown(1); time.sleep(1.5) # a slow reader
    n = 0
    while b := s.recv(1 << 16): n += len(b)
    print('slow reader', n)
    print('closed port', err(socket.create_connection, (host, 1), 5))
    print("host's loopback", err(socket.create_connection, ('10.0.2.2', port), 5))
    u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); u.settimeout(5)
    u.sendto(b'x' * 1400, (host, port)); print('udp', len(u.recvfrom(9999)[0]))
def files(d):
    os.chdir(d); p = print
    open('a', 'w').write('one'); open('a', 'a').write('two'); p(open('a').read())
    p('excl', err(os.open, 'a', os.O_CREAT | os.O_EXCL)); p('missing', err(open, 'zz')); p('dir', err(open, '.', 'w'))
    os.mkdir('s'); os.makedirs('s/t/u'); p('rmdir', err(os.rmdir, 's')); p('unlink dir', err(os.unlink, 's') in ('EISDIR', 'EPERM'))
    os.chmod('a', 0o640); p(oct(os.stat('a').st_mode)); os.chown('a', 999, 998); p(os.stat('a')[4:6]); os.chown('a', 0, 0); p(os.stat('a')[4:6])
    os.utime('a', (1e9, 1.5e9)); p(os.stat('a').st_atime, os.stat('a').st_mtime)
    os.symlink('/etc/hostname', 'l'); p(os.readlink('l'), open('l').read()); os.symlink('nowhere', 'dl'); p(os.path.exists('dl'), os.path.lexists('dl'))
    os.link('a', 'h'); p(os.stat('a').st_nlink, os.path.samefile('a', 'h'))
    f = open('gone', 'w+'); f.write('still'); f.flush(); os.unlink('gone'); f.seek(0); p(f.read(), os.fstat(f.fileno()).st_size, os.path.exists('gone')); f.close()
    f = open('s/t/old', 'w'); f.write('1'); f.flush(); os.rename('s', 'r'); f.write('2'); f.close(); p(open('r/t/old').read())
    open('b', 'w').write('b'); os.rename('b', 'a'); p(open('a').read(), open('h').read()); p('rename over dir', err(os.rename, 'a', 'r'))
    b = os.urandom(1 << 20) * 5; open('big', 'wb').write(b); p('big', open('big', 'rb').read() == b)
    os.truncate('big', 10); p(os.path.getsize('big')); os.truncate('big', 5000); p(open('big', 'rb').read()[10:] == bytes(4990))
    with open('big', 'rb') as f: m = mmap.mmap(f.fileno(), 0, prot=mmap.PROT_READ); p('mmap', m[:10] == b[:10]); m.close()
    with open('sparse', 'wb') as f: f.seek(100000); f.write(b'x')
    p(os.path.getsize('sparse'), os.pread(os.open('sparse', os.O_RDONLY), 3, 99999))
    os.mkdir('many'); [open('many/%d' % i, 'w').close() for i in range(1500)]; p(len(os.listdir('many')), len(set(os.listdir('many'))))
    p('name', err(open, 'x' * 300, 'w')); open('\u00e9 \n"', 'w').close(); p(sorted(n for n in os.listdir('.') if n[0] > 'z'))
    c = sqlite3.connect('db'); c.execute('create table t(x)'); c.executemany('insert into t values(?)', ((i,) for i in range(2000))); c.commit()
    p(sqlite3.connect('db').execute('select sum(x) from t').fetchone())
    if os.fork() == 0:
        os.setgid(1234); os.setuid(1234); p('other user', err(open, 'n', 'w'), end=' '); os.umask(0); os._exit(0 if not sys.stdout.flush() else 1)
    os.wait(); p(); os.chmod('.', 0o777)
    if os.fork() == 0: os.setgid(1234); os.setuid(1234); open('n', 'w').close(); os._exit(0)
    os.wait(); p(os.stat('n')[4:6]); os.chmod('.', 0o755)
globals()[sys.argv[1]](*(int(a) if a.isdigit() else a for a in sys.argv[2:]))
'''

failed = 0
def check(name, ok, detail=''):
    global failed
    failed += not ok
    print(('ok   ' if ok else 'FAIL ') + name + ('' if ok else ': ' + str(detail)), flush=True)

def run(*args, options=()):
    with JOBS:
        vm = subprocess.Popen(['./linuccino', *options, 'run', *args], stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        try: out, err = vm.communicate(timeout=LIMIT)
        except subprocess.TimeoutExpired:
            vm.kill()
            out, err = vm.communicate()
            err += b'timed out'
    return vm.returncode, out.decode(), err.decode()

def serve(c):
    try:
        f = c.makefile('rb'); want, up = map(int, f.readline().split())
        h = hashlib.sha256()
        while up > 0: b = f.read(min(up, 1 << 16)); h.update(b); up -= len(b)
        c.sendall(DATA[:want] if want else h.hexdigest().encode())
        assert f.read() == b'' # the guest's half-close
    finally: c.close()

DATA = random.Random(1).randbytes(20_000_000)
def lan():
    u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); u.connect(('192.0.2.1', 9)); return u.getsockname()[0]

def network():
    host = lan()
    s = socket.create_server((host, 0), backlog=200); port = s.getsockname()[1]
    u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); u.bind((host, port))
    lo = socket.create_server(('127.0.0.1', port)) # what the guest must not reach
    def accept():
        while True: threading.Thread(target=serve, args=(s.accept()[0],), daemon=True).start()
    def udp():
        while True: b, a = u.recvfrom(9999); u.sendto(b, a)
    for f in accept, udp: threading.Thread(target=f, daemon=True).start()
    rc, out, e = run(PY, 'python', '-u', '-c', GUEST, 'net', host, str(port))
    try: socket.create_connection((host, 1), 5); closed = 'ok'
    except OSError as x: closed = errno.errorcode.get(x.errno, str(x)) # a firewall may drop it instead
    want = ['down 20000000 ' + hashlib.sha256(DATA).hexdigest(), 'up True', '100 at once 100 True', 'slow reader 20000000',
            'closed port ' + closed, "host's loopback ECONNREFUSED", 'udp 1400']
    check('network', out.splitlines() == want, out + e)
    def mode(option):
        got = run('-v', tmp + '/ro:/d:ro', 'alpine', 'sh', '-c', f'cat /d/f; echo 1000 0 | nc -w 9 {host} {port} | wc -c', options=[option])
        check('host' + option[1:], got[:2] == (0, 'text\n1000\n'), got)
    ts = [threading.Thread(target=mode, args=(o,)) for o in ('--no-jit', '--wasm-jit', '--platform-threads', '--no-snapshot')]
    [t.start() for t in ts]; [t.join() for t in ts]
    rc, out, e = run('--network', 'none', '-v', tmp + '/ro:/d', 'alpine', 'sh', '-c', f'cat /d/f; nc -w 3 {host} {port} </dev/null; echo $?; ip route | grep -c default')
    check('network-none', out == 'text\n1\n0\n', out + e)

def published():
    p = socket.create_server(('127.0.0.1', 0)); port = p.getsockname()[1]; p.close()
    JOBS.acquire()
    vm = subprocess.Popen(['./linuccino', 'run', '-p', f'{port}:8000', '-v', tmp + '/big:/srv:ro', 'alpine', 'nc', '-lk', '-p', '8000', '-e', 'cat', '/srv/data'],
                          stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, stdin=subprocess.DEVNULL)
    got = b''
    end = time.time() + LIMIT
    while time.time() < end:
        try:
            c, got = socket.create_connection(('127.0.0.1', port), 20), b''
            while b := c.recv(1 << 16): got += b
            if got: break
        except OSError: pass
        time.sleep(0.3)
    vm.kill(); err = vm.communicate()[1]
    JOBS.release()
    check('published-port', got == DATA, (len(got), err))

def volumes():
    # The same operations on the image's own file system and on a directory of the host.
    os.mkdir(tmp + '/w')
    out = run('-v', tmp + '/w:/w', PY, 'sh', '-c', 'mkdir /o; python -u -c "$1" files /o > /o.txt 2>&1; python -u -c "$1" files /w > /w.txt 2>&1; diff /o.txt /w.txt && tail -1 /w.txt', 'sh', GUEST)
    check('volume-files', out[:2] == (0, '(1234, 1234)\n'), out)
    check('volume-on-host', os.path.getsize(tmp + '/w/big') == 5000 and os.readlink(tmp + '/w/l') == '/etc/hostname' and len(os.listdir(tmp + '/w/many')) == 1500)

def limits():
    # A link of the host's directory leads into the guest, not out of the directory; read-only; one file.
    os.mkdir(tmp + '/x'); os.symlink(tmp + '/ro', tmp + '/x/out'); os.symlink('../ro/f', tmp + '/x/up')
    rc, out, e = run('-v', tmp + '/x:/x', '-v', tmp + '/ro:/r:ro', '-v', tmp + '/one:/etc/one', 'alpine', 'sh', '-c',
        'cat /x/out/f /x/up /x/../ro/f 2>/dev/null || echo no; touch /r/n 2>/dev/null || echo ro; cat /r/f; echo more >> /etc/one; cat /etc/one; ls /r; ln /x/up /x/hard 2>/dev/null || echo no link')
    check('volume-limits', out == 'no\nro\ntext\ntext\nmore\nf\ng\nno link\n' and not os.path.lexists(tmp + '/x/hard'), out + e)
    check('volume-one-file', open(tmp + '/one').read() == 'text\nmore\n')
    check('volume-missing', run('-v', tmp + '/none:/x', 'alpine', 'true')[0] == 125)
    # No setuid file of the host; 1 MiB for all volumes, which a file that shrinks gives back; a time limit.
    os.mkdir(tmp + '/q')
    rc, out, e = run('-v', tmp + '/q:/q', 'alpine', 'sh', '-c', 'dd if=/dev/zero of=/q/b bs=64k count=12 2>/dev/null; chmod 6755 /q/b; stat -c %a /q/b;'
        ' dd if=/dev/zero of=/q/big bs=64k count=64 2>/dev/null || echo full; : > /q/b; dd if=/dev/zero of=/q/big bs=64k count=8 2>/dev/null && echo fits',
        options=['--volume-quota', '1'])
    check('volume-quota', out == '755\nfull\nfits\n' and os.stat(tmp + '/q/b').st_mode & 0o7000 == 0 and os.path.getsize(tmp + '/q/big') == 512 << 10, out + e)
    check('timeout', run('alpine', 'sleep', '60', options=['--timeout', '2'])[0] == 124)

def named():
    name = 'test-%d' % os.getpid()
    try:
        a = run('-v', name + ':/etc/apk', 'alpine', 'sh', '-c', 'ls /etc/apk | grep -c repositories; echo kept > /etc/apk/new; chown nobody /etc/apk/new')
        b = run('-v', name + ':/v', 'alpine', 'sh', '-c', 'cat /v/new; stat -c %U /v/new')
        check('volume-named', a[1] == '1\n' and b[1] == 'kept\nnobody\n', (a, b))
    finally: shutil.rmtree('volumes/' + name, ignore_errors=True)

def crashed(e):
    check(e.thread.name, False, repr(e.exc_value))
threading.excepthook = crashed # or the test would pass
os.chdir(os.path.dirname(os.path.abspath(__file__)) + '/..')
LIMIT = int(os.environ.get('LIMIT', 60)) # seconds for one machine
JOBS = threading.Semaphore(int(os.environ.get('JOBS', 6)))
PY = 'python:3.13-alpine'
tmp = os.path.realpath(tempfile.mkdtemp())
try:
    for d in 'ro', 'big': os.mkdir(tmp + '/' + d)
    open(tmp + '/ro/f', 'w').write('text\n'); open(tmp + '/ro/g', 'w').close(); open(tmp + '/one', 'w').write('text\n'); open(tmp + '/big/data', 'wb').write(DATA)
    ts = [threading.Thread(target=f) for f in (network, published, volumes, limits, named)]
    [t.start() for t in ts]; [t.join() for t in ts]
finally: shutil.rmtree(tmp, ignore_errors=True)
sys.exit(failed > 0)
