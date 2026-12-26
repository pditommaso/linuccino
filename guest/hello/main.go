// A real Linux program for the guest: goroutines, a TCP server and client on loopback, files, hashing.
package main

import (
	"crypto/sha256"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"runtime"
	"time"
)

func fib(n int) int {
	if n < 2 {
		return n
	}
	return fib(n-1) + fib(n-2)
}

func main() {
	fmt.Printf("hello from %s/%s, pid %d\n", runtime.GOOS, runtime.GOARCH, os.Getpid())
	s := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { fmt.Fprint(w, "served over TCP") }))
	r, err := http.Get(s.URL)
	if err != nil {
		panic(err)
	}
	b, _ := io.ReadAll(r.Body)
	fmt.Println("http:", string(b))
	t := time.Now()
	n := fib(32)
	fmt.Printf("fib(32)=%d in %v\n", n, time.Since(t).Round(time.Millisecond))
	t = time.Now()
	h := sha256.Sum256(make([]byte, 16<<20))
	fmt.Printf("sha256(16 MiB)=%x in %v\n", h[:4], time.Since(t).Round(time.Millisecond))
}
