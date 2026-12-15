#!/usr/bin/env python3
import struct, sys

def decode(data, out_size=None):
    N = 4096
    F = 18
    THRESHOLD = 2
    text_buf = bytearray(N + F - 1)
    text_buf[:N - F] = b' ' * (N - F)
    r = N - F
    out = bytearray()
    i = 0
    n = len(data)
    flags = 0
    while True:
        if out_size is not None and len(out) >= out_size:
            break
        flags >>= 1
        if (flags & 0x100) == 0:
            if i >= n: break
            c = data[i]; i += 1
            flags = c | 0xFF00
        if flags & 1:
            if i >= n: break
            c = data[i]; i += 1
            out.append(c)
            text_buf[r] = c
            r = (r + 1) & (N - 1)
        else:
            if i + 2 > n: break
            a = data[i]; b = data[i+1]; i += 2
            off = a | ((b & 0xF0) << 4)
            length = (b & 0x0F) + THRESHOLD + 1  # k=0..j inclusive -> j+1
            for k in range(length):
                c = text_buf[(off + k) & (N - 1)]
                out.append(c)
                text_buf[r] = c
                r = (r + 1) & (N - 1)
                if out_size is not None and len(out) >= out_size:
                    break
    return bytes(out), i

def main():
    inp, outpath = sys.argv[1], sys.argv[2]
    raw = open(inp, 'rb').read()
    magic = raw.find(b'complzss')
    hdr = magic + 8
    adler, usize, csize = struct.unpack('>III', raw[hdr:hdr+12])
    stream = raw[len(raw)-csize:]
    out, used = decode(stream, usize)
    print(f"magic@{magic:#x} adler={adler:#x} usize={usize} csize={csize} decoded={len(out)} used={used}/{len(stream)} head={out[:48].hex()}")
    open(outpath, 'wb').write(out)
    if len(out) >= 32:
        h = struct.unpack('<8I', out[:32])
        print('macho header:', [hex(x) for x in h])
    return 0

if __name__ == '__main__':
    sys.exit(main())
