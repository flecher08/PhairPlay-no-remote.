#!/usr/bin/env python3
"""
nqptp-android-bridge.py — tiny zero-dependency LAN timing bridge for PhairPlay on Android TV.

Why this exists:
  On non-rooted Android TV devices, apps cannot bind privileged UDP ports 319/320 (PTPv2).
  Your Zorin OS PCs already run NQPTP with root access to ports 319/320 and expose the
  smoothed grandmaster clock offset via POSIX shared memory (`/dev/shm/nqptp`).

  Running this script on ONE of your Zorin PCs lets PhairPlay (Sharp TV) obtain the exact
  same NQPTP grandmaster timeline over unprivileged UDP port 3320 using a 4-timestamp
  round-trip probe (PHRQ -> PHRP), so different OS boot epochs don't matter.

Usage on Zorin OS:
  python3 tools/nqptp-android-bridge.py
  # Optional: listen on a specific interface or port:
  python3 tools/nqptp-android-bridge.py --port 3320 --shm /dev/shm/nqptp
"""

import argparse
import mmap
import os
import socket
import struct
import time

REQ_MAGIC = b"PHRQ"
RSP_MAGIC = b"PHRP"
# Matches nqptp-shm-structures.h (version 11)
NQPTP_SHM_VERSION = 11
# struct shm_structure { uint16_t version; [pad 6]; shm_structure_set main; shm_structure_set secondary; }
# shm_structure_set has 5 x uint64_t = 40 bytes.
SET_FMT = "<5Q"
SET_SIZE = struct.calcsize(SET_FMT)


def read_nqptp_shm(shm_path: str):
    """Reads (version, master_clock_id, local_to_master_offset) atomically from /dev/shm/nqptp."""
    with open(shm_path, "rb") as f:
        buf = mmap.mmap(f.fileno(), 0, access=mmap.ACCESS_READ)
        try:
            for _ in range(10):
                first = buf[:]
                second = buf[:]
                version = struct.unpack_from("<H", first, 0)[0]
                if version != NQPTP_SHM_VERSION:
                    return version, 0, 0
                main_set = first[8 : 8 + SET_SIZE]
                sec_set = second[8 + SET_SIZE : 8 + 2 * SET_SIZE]
                if main_set == sec_set:
                    master_id, _local_time, offset, _change_off, _start = struct.unpack(SET_FMT, main_set)
                    return version, master_id, offset
            return NQPTP_SHM_VERSION, 0, 0
        finally:
            buf.close()


def main():
    parser = argparse.ArgumentParser(description="NQPTP UDP timing bridge for PhairPlay (Android TV)")
    parser.add_argument("--port", type=int, default=3320, help="Unprivileged UDP port to listen on (default: 3320)")
    parser.add_argument("--shm", default="/dev/shm/nqptp", help="Path to NQPTP shared memory (default: /dev/shm/nqptp)")
    parser.add_argument("--bind", default="0.0.0.0", help="Bind address (default: 0.0.0.0)")
    args = parser.parse_args()

    if not os.path.exists(args.shm):
        print(f"Warning: {args.shm} not found yet. Make sure nqptp is running.")

    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.bind((args.bind, args.port))
    print(f"NQPTP Android bridge listening on {args.bind}:{args.port} (shm={args.shm})")

    while True:
        data, addr = sock.recvfrom(256)
        if len(data) < 20 or data[:4] != REQ_MAGIC:
            continue
        seq, client_send_ns = struct.unpack_from(">Iq", data, 4)
        try:
            version, master_id, offset = read_nqptp_shm(args.shm)
        except OSError:
            continue
        if version != NQPTP_SHM_VERSION or master_id == 0:
            continue
        # NQPTP uses CLOCK_MONOTONIC_RAW on Linux.
        mono_raw_ns = time.clock_gettime_ns(time.CLOCK_MONOTONIC_RAW)
        gm_now_ns = (mono_raw_ns + offset) & 0x7FFFFFFFFFFFFFFF
        reply = struct.pack(">4sIqQQ", RSP_MAGIC, seq, client_send_ns, master_id, gm_now_ns)
        sock.sendto(reply, addr)


if __name__ == "__main__":
    main()
