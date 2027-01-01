//go:build linux

package main

import (
	"testing"
	"golang.org/x/sys/unix"
)

func TestOpenVPNPacketBuffersAB(t *testing.T) {
	pair, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_DGRAM|unix.SOCK_CLOEXEC, 0)
	if err != nil { t.Fatal(err) }
	defer unix.Close(pair[0])
	defer unix.Close(pair[1])
	for _, fd := range pair {
		if err := unix.SetsockoptInt(fd, unix.SOL_SOCKET, unix.SO_SNDBUF, 4096); err != nil { t.Fatal(err) }
	}
	stock := configurePacketBuffers(pair, false)
	if stock.tuned || stock.before != stock.after || stock.setErrors != 0 {
		t.Fatalf("baseline mutated sockets: %+v", stock)
	}
	tuned := configurePacketBuffers(pair, true)
	if !tuned.tuned || tuned.setErrors != 0 || tuned.after[0] <= tuned.before[0] || tuned.after[2] <= tuned.before[2] {
		t.Fatalf("tuning did not enlarge both sends: %+v", tuned)
	}
	if tuned.before[1] != tuned.after[1] || tuned.before[3] != tuned.after[3] {
		t.Fatalf("receive buffers unexpectedly changed: %+v", tuned)
	}
}
