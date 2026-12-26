// Command init is the guest's first process for `linuccino run`: it mounts the image under an
// in-memory overlay, starts the image's program as docker would, and tells the host how it ended.
//
// /dev/wda is the image, /dev/wdb the disk to talk to the host (see Disks.java). Without a terminal the console
// carries framed output, and input with 0x04 as its end and 0x10 as the escape (see Console.java).
package main

import (
	"bufio"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
	"unsafe"
)

type spec struct {
	Args, Env        []string
	WorkingDir, User string
	Tty              bool
	Rows, Cols       uint16
	Hostname         string
	Network          bool
	Mounts           []volume
}

type volume struct {
	Target, File   string // File: the one file of the export, if it is not a directory
	ReadOnly, Fill bool
}

const root = "/run/image/root"
const blkFlsBuf = 0x1261

var status, tty *os.File

func main() {
	code, err := run()
	if err != nil {
		fmt.Fprintln(tty, "linuccino:", err) // before the program starts, the host shows this as it is
	}
	finish(code)
}

// finish hands the exit status to the host, which then drops the machine.
func finish(code int) {
	if tty != nil {
		ioctl(tty, 0x5409, 1) // TCSBRK 1: wait until the console has taken everything
	}
	tell(fmt.Sprint("exit ", code))
	syscall.Reboot(syscall.LINUX_REBOOT_CMD_POWER_OFF)
}

func tell(what string) {
	b := make([]byte, 512)
	copy(b, what)
	status.WriteAt(b, 0)
	status.Sync()
}

func run() (int, error) {
	const failed = 125
	var s spec
	if err := errors.Join(
		mount("devtmpfs", "/dev", "devtmpfs", 0, ""),
		mount("proc", "/proc", "proc", 0, "")); err != nil {
		return failed, err
	}
	var err error
	if status, err = os.OpenFile("/dev/wdb", os.O_RDWR, 0); err != nil {
		return failed, err
	}
	if tty, err = os.OpenFile("/dev/hvc0", os.O_RDWR|syscall.O_NOCTTY, 0); err != nil {
		return failed, err
	}
	tell("booted") // where the build takes its snapshot
	raw, err := readSpec()
	if err == nil {
		err = json.Unmarshal(raw, &s)
	}
	if err == nil {
		err = enterImage(s)
	}
	if err != nil {
		return failed, err
	}
	return start(s)
}

// readSpec is what to start, from the host. There is none until a machine that waits here is restored from its snapshot.
func readSpec() ([]byte, error) {
	const at = 4096
	var size [4]byte
	for {
		// What the kernel read when it booted is not what this host has.
		if image, err := os.Open("/dev/wda"); err == nil {
			ioctl(image, blkFlsBuf, 0)
			image.Close()
		}
		ioctl(status, blkFlsBuf, 0)
		if _, err := status.ReadAt(size[:], at); err != nil {
			return nil, err
		}
		if n := binary.LittleEndian.Uint32(size[:]); n > 0 {
			raw := make([]byte, n)
			_, err := status.ReadAt(raw, at+4)
			return raw, err
		}
		time.Sleep(time.Millisecond)
	}
}

func mount(source, target, kind string, flags uintptr, data string) error {
	if err := os.MkdirAll(target, 0o755); err != nil {
		return err
	}
	if err := syscall.Mount(source, target, kind, flags, data); err != nil {
		return fmt.Errorf("mount %s: %w", target, err)
	}
	return nil
}

// enterImage makes the image's root file system and changes into it.
func enterImage(s spec) error {
	const lower, changes = "/run/image/lower", "/run/image/changes"
	const hidden = syscall.MS_NOSUID | syscall.MS_NODEV
	if err := errors.Join(
		mount("/dev/wda", lower, "erofs", syscall.MS_RDONLY, ""),
		mount("tmpfs", changes, "tmpfs", 0, "mode=755,size=80%"),
		os.MkdirAll(changes+"/upper", 0o755), os.MkdirAll(changes+"/work", 0o755),
		mount("overlay", root, "overlay", 0, "lowerdir="+lower+",upperdir="+changes+"/upper,workdir="+changes+"/work"),
		syscall.Chroot(root), os.Chdir("/")); err != nil {
		return err
	}
	if err := errors.Join(
		mount("proc", "/proc", "proc", hidden|syscall.MS_NOEXEC, ""),
		mount("sysfs", "/sys", "sysfs", hidden|syscall.MS_NOEXEC, ""),
		mount("devtmpfs", "/dev", "devtmpfs", syscall.MS_NOSUID, ""),
		mount("devpts", "/dev/pts", "devpts", syscall.MS_NOSUID|syscall.MS_NOEXEC, "newinstance,ptmxmode=0666,mode=0620,gid=5"),
		mount("tmpfs", "/dev/shm", "tmpfs", hidden, "mode=1777")); err != nil {
		return err
	}
	for name, to := range map[string]string{"fd": "/proc/self/fd", "stdin": "fd/0", "stdout": "fd/1", "stderr": "fd/2"} {
		os.Symlink(to, "/dev/"+name)
	}
	if _, err := os.Stat("/tmp"); errors.Is(err, fs.ErrNotExist) {
		os.Mkdir("/tmp", 0o777)
		os.Chmod("/tmp", 0o777|fs.ModeSticky)
	}
	// As unkernel's own init has it.
	os.WriteFile("/proc/sys/kernel/randomize_va_space", []byte("0"), 0)
	os.MkdirAll("/etc", 0o755)
	os.WriteFile("/etc/hostname", []byte(s.Hostname+"\n"), 0o644)
	os.WriteFile("/etc/hosts", []byte("127.0.0.1 localhost "+s.Hostname+"\n::1 localhost\n"), 0o644)
	files := syscall.Rlimit{Cur: 1 << 20, Max: 1 << 20}
	return errors.Join(syscall.Sethostname([]byte(s.Hostname)), loopback(), syscall.Setrlimit(syscall.RLIMIT_NOFILE, &files), network(s), volumes(s.Mounts))
}

// network sets up the card as the host expects it (Net.java). Without a network it still leads to the host's files.
func network(s spec) error {
	if !s.Network && len(s.Mounts) == 0 {
		return nil
	}
	fd, err := syscall.Socket(syscall.AF_INET, syscall.SOCK_DGRAM, 0)
	if err != nil {
		return err
	}
	defer syscall.Close(fd)
	address := func(b []byte, a, b2, c, d byte) { copy(b, []byte{syscall.AF_INET, 0, 0, 0, a, b2, c, d}) }
	set := func(what uintptr, fill func([]byte)) error {
		var request [40]byte
		copy(request[:], "eth0")
		fill(request[16:])
		if _, _, e := syscall.Syscall(syscall.SYS_IOCTL, uintptr(fd), what, uintptr(unsafe.Pointer(&request))); e != 0 {
			return fmt.Errorf("network: %w", e)
		}
		return nil
	}
	if err := errors.Join(
		set(syscall.SIOCSIFADDR, func(b []byte) { address(b, 10, 0, 2, 15) }),
		set(syscall.SIOCSIFNETMASK, func(b []byte) { address(b, 255, 255, 255, 0) }),
		set(syscall.SIOCSIFMTU, func(b []byte) { binary.LittleEndian.PutUint32(b, 16000) }),
		set(syscall.SIOCSIFFLAGS, func(b []byte) { binary.LittleEndian.PutUint16(b, syscall.IFF_UP) })); err != nil || !s.Network {
		return err
	}
	var route [120]byte // struct rtentry: destination and mask 0, so the default
	address(route[8:], 0, 0, 0, 0)
	address(route[24:], 10, 0, 2, 2)
	address(route[40:], 0, 0, 0, 0)
	binary.LittleEndian.PutUint16(route[56:], syscall.RTF_UP|syscall.RTF_GATEWAY)
	if _, _, e := syscall.Syscall(syscall.SYS_IOCTL, uintptr(fd), syscall.SIOCADDRT, uintptr(unsafe.Pointer(&route))); e != 0 {
		return fmt.Errorf("network: route: %w", e)
	}
	os.Remove("/etc/resolv.conf") // it may be a link
	return os.WriteFile("/etc/resolv.conf", []byte("nameserver 10.0.2.3\n"), 0o644)
}

// volumes mounts the host's directories and files (P9.java), outer ones first.
func volumes(all []volume) error {
	order := make([]int, len(all))
	for i := range order {
		order[i] = i
	}
	slices.SortStableFunc(order, func(a, b int) int {
		return strings.Count(filepath.Clean(all[a].Target), "/") - strings.Count(filepath.Clean(all[b].Target), "/")
	})
	for _, i := range order {
		if err := bind(i, all[i]); err != nil {
			return fmt.Errorf("volume at %s: %w", all[i].Target, err)
		}
	}
	return nil
}

func bind(i int, v volume) error {
	const at = "/.linuccino-volume"
	var flags uintptr
	if v.ReadOnly {
		flags = syscall.MS_RDONLY
	}
	// Names and attributes are asked for again after a second, so that changes on the host show.
	if err := mount("10.0.2.2", at, "9p", flags, fmt.Sprintf(
		"trans=tcp,port=564,version=9p2000.L,aname=%d,msize=131072,access=client,cache=readahead,metatimeout=1000", i)); err != nil {
		return err
	}
	defer func() {
		syscall.Unmount(at, syscall.MNT_DETACH)
		os.Remove(at)
	}()
	source := at
	if v.File != "" {
		source = filepath.Join(at, v.File)
		if err := os.MkdirAll(filepath.Dir(v.Target), 0o755); err != nil {
			return err
		}
		f, err := os.OpenFile(v.Target, os.O_CREATE|os.O_RDONLY, 0o644)
		if err != nil {
			return err
		}
		f.Close()
	} else if err := os.MkdirAll(v.Target, 0o755); err != nil {
		return err
	}
	if v.Fill {
		if err := copyTree(v.Target, at); err != nil {
			return err
		}
	}
	return syscall.Mount(source, v.Target, "", syscall.MS_BIND, "")
}

func copyTree(from, to string) error {
	return filepath.WalkDir(from, func(path string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		info, err := d.Info()
		if err != nil {
			return err
		}
		target := filepath.Join(to, strings.TrimPrefix(path, from))
		owner := info.Sys().(*syscall.Stat_t)
		switch {
		case info.IsDir():
			if err := os.Mkdir(target, 0o755); err != nil && !errors.Is(err, fs.ErrExist) {
				return err
			}
		case info.Mode()&fs.ModeSymlink != 0:
			link, err := os.Readlink(path)
			if err != nil {
				return err
			}
			return os.Symlink(link, target)
		case info.Mode().IsRegular():
			in, err := os.Open(path)
			if err != nil {
				return err
			}
			defer in.Close()
			out, err := os.Create(target)
			if err != nil {
				return err
			}
			_, err = io.Copy(out, in)
			if err = errors.Join(err, out.Close()); err != nil {
				return err
			}
		default:
			return nil
		}
		return errors.Join(os.Lchown(target, int(owner.Uid), int(owner.Gid)), syscall.Chmod(target, owner.Mode&0o7777))
	})
}

func loopback() error {
	fd, err := syscall.Socket(syscall.AF_INET, syscall.SOCK_DGRAM, 0)
	if err != nil {
		return err
	}
	defer syscall.Close(fd)
	var request [40]byte
	copy(request[:], "lo")
	binary.LittleEndian.PutUint16(request[16:], syscall.IFF_UP)
	if _, _, e := syscall.Syscall(syscall.SYS_IOCTL, uintptr(fd), syscall.SIOCSIFFLAGS, uintptr(unsafe.Pointer(&request))); e != 0 {
		return fmt.Errorf("loopback: %w", e)
	}
	return nil
}

func start(s spec) (int, error) {
	user, home, err := lookupUser(s.User)
	if err != nil {
		return 125, err
	}
	env := s.Env
	set := func(name, value string) {
		if !slices.ContainsFunc(env, func(e string) bool { return strings.HasPrefix(e, name+"=") }) {
			env = append(env, name+"="+value)
		}
	}
	set("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
	set("HOME", home)
	set("HOSTNAME", s.Hostname)
	dir := filepath.Join("/", s.WorkingDir)
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return 125, err
	}
	if err := os.Chdir(dir); err != nil {
		return 125, err
	}
	path, code, err := find(s.Args[0], env)
	if err != nil {
		return code, err
	}
	cmd := &exec.Cmd{Path: path, Args: s.Args, Env: env, Dir: dir,
		SysProcAttr: &syscall.SysProcAttr{Setsid: true, Credential: user}}
	var output sync.WaitGroup
	if s.Tty {
		size := [4]uint16{s.Rows, s.Cols}
		syscall.Syscall(syscall.SYS_IOCTL, tty.Fd(), syscall.TIOCSWINSZ, uintptr(unsafe.Pointer(&size)))
		tty.Chown(int(user.Uid), 5)
		cmd.Stdin, cmd.Stdout, cmd.Stderr = tty, tty, tty
		cmd.SysProcAttr.Setctty = true
		tell("ready")
		err = cmd.Start()
	} else {
		err = startPiped(cmd, &output, user)
	}
	if err != nil {
		if errors.Is(err, fs.ErrNotExist) { // a script whose interpreter is missing
			return 127, err
		}
		return 126, err
	}
	// As the first process, also collect the processes others left behind.
	var ws syscall.WaitStatus
	for {
		pid, err := syscall.Wait4(-1, &ws, 0, nil)
		if err != nil && err != syscall.EINTR {
			return 125, err
		}
		if pid == cmd.Process.Pid && (ws.Exited() || ws.Signaled()) {
			break
		}
	}
	syscall.Kill(-1, syscall.SIGKILL) // the container ends with its program
	output.Wait()
	if ws.Signaled() {
		return 128 + int(ws.Signal()), nil
	}
	return ws.ExitStatus(), nil
}

// startPiped starts the program on pipes, carried over the console, which is 8 bit clean from here on.
func startPiped(cmd *exec.Cmd, output *sync.WaitGroup, user *syscall.Credential) error {
	var t syscall.Termios
	syscall.Syscall(syscall.SYS_IOCTL, tty.Fd(), syscall.TCGETS, uintptr(unsafe.Pointer(&t)))
	t.Iflag, t.Oflag, t.Lflag = 0, 0, 0
	t.Cc[syscall.VMIN], t.Cc[syscall.VTIME] = 1, 0
	syscall.Syscall(syscall.SYS_IOCTL, tty.Fd(), syscall.TCSETS, uintptr(unsafe.Pointer(&t)))
	tell("ready")
	in, stdin, err := os.Pipe()
	if err != nil {
		return err
	}
	in.Chown(int(user.Uid), int(user.Gid)) // so that the program may open /dev/stdin again
	cmd.Stdin = in
	var lock sync.Mutex
	var ends []*os.File
	for stream, to := range []*io.Writer{&cmd.Stdout, &cmd.Stderr} {
		r, w, err := os.Pipe()
		if err != nil {
			return err
		}
		w.Chown(int(user.Uid), int(user.Gid))
		*to = w
		ends = append(ends, w)
		output.Go(func() {
			frame := make([]byte, 5+32<<10)
			for {
				n, err := r.Read(frame[5:])
				if n > 0 {
					frame[0] = byte(stream + 1)
					binary.LittleEndian.PutUint32(frame[1:], uint32(n))
					lock.Lock()
					tty.Write(frame[:5+n])
					lock.Unlock()
				}
				if err != nil {
					return
				}
			}
		})
	}
	err = cmd.Start()
	if err != nil {
		text := "linuccino: " + err.Error() + "\n"
		ends[1].WriteString(text)
	}
	in.Close()
	for _, w := range ends {
		w.Close()
	}
	if err != nil {
		output.Wait()
		finish(map[bool]int{true: 127, false: 126}[errors.Is(err, fs.ErrNotExist)])
	}
	go feed(stdin)
	return nil
}

func feed(stdin *os.File) {
	defer stdin.Close()
	r, w := bufio.NewReaderSize(tty, 64<<10), bufio.NewWriterSize(stdin, 64<<10)
	for {
		if r.Buffered() == 0 {
			w.Flush()
		}
		b, err := r.ReadByte()
		if err != nil || b == 4 {
			w.Flush()
			return
		}
		if b == 16 {
			b, _ = r.ReadByte()
			b ^= 0x40
		}
		w.WriteByte(b)
	}
}

// find is the program's file, looked up in the environment's PATH, or the status docker gives.
func find(name string, env []string) (string, int, error) {
	if strings.Contains(name, "/") {
		return name, 0, nil
	}
	code, err := 127, fmt.Errorf("%s: not found in the image's PATH", name)
	for _, e := range env {
		dirs, ok := strings.CutPrefix(e, "PATH=")
		if !ok {
			continue
		}
		for _, dir := range filepath.SplitList(dirs) {
			info, statErr := os.Stat(filepath.Join(dir, name))
			switch {
			case statErr != nil || info.IsDir():
			case info.Mode()&0o111 != 0:
				return filepath.Join(dir, name), 0, nil
			default:
				code, err = 126, fmt.Errorf("%s: permission denied", name)
			}
		}
	}
	return "", code, err
}

// lookupUser reads "user[:group]", names or numbers, against the image's /etc/passwd and /etc/group.
func lookupUser(user string) (*syscall.Credential, string, error) {
	name, group, hasGroup := strings.Cut(user, ":")
	if name == "" {
		name = "0"
	}
	c, home, login := &syscall.Credential{}, "/", ""
	number, err := strconv.ParseUint(name, 10, 32)
	found := err == nil
	c.Uid = uint32(number)
	for _, f := range table("/etc/passwd", 6) {
		if f[0] == name || err == nil && f[2] == name {
			uid, _ := strconv.ParseUint(f[2], 10, 32)
			gid, _ := strconv.ParseUint(f[3], 10, 32)
			c.Uid, c.Gid, home, login, found = uint32(uid), uint32(gid), f[5], f[0], true
			break
		}
	}
	if !found {
		return nil, "", fmt.Errorf("no user %q in the image", name)
	}
	groups := table("/etc/group", 4)
	if hasGroup {
		gid, err := strconv.ParseUint(group, 10, 32)
		found := err == nil
		for _, f := range groups {
			if f[0] == group {
				gid, _ = strconv.ParseUint(f[2], 10, 32)
				found = true
			}
		}
		if !found {
			return nil, "", fmt.Errorf("no group %q in the image", group)
		}
		c.Gid = uint32(gid)
	} else if login != "" {
		for _, f := range groups {
			if gid, err := strconv.ParseUint(f[2], 10, 32); err == nil && slices.Contains(strings.Split(f[3], ","), login) {
				c.Groups = append(c.Groups, uint32(gid))
			}
		}
	}
	return c, home, nil
}

func table(file string, fields int) (rows [][]string) {
	b, _ := os.ReadFile(file)
	for line := range strings.Lines(string(b)) {
		if f := strings.Split(strings.TrimRight(line, "\r\n"), ":"); len(f) >= fields {
			rows = append(rows, f)
		}
	}
	return rows
}

func ioctl(f *os.File, request, arg uintptr) {
	syscall.Syscall(syscall.SYS_IOCTL, f.Fd(), request, arg)
}
